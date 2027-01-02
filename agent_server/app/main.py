from __future__ import annotations

import asyncio
import logging
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse, RedirectResponse
from fastapi.staticfiles import StaticFiles

from app.api.v1 import (
    app_groups,
    auth_unihub,
    blueprints,
    bounties,
    devices,
    login_verification,
    mcp,
    schedules,
    services,
    skills,
    store,
    superbots_xhs,
    tasks,
    tenants,
    voice_live,
    wallet,
    wechat_cs_device_assignment,
    wechat_cs_superbots,
    ws_device,
)
from app.api.v1.superbots_cutover import router as cutover_router
from app.bootstrap import bootstrap_demo_if_empty
from app.callbacks.webhook import WebhookDispatcher
from app.config import settings
from app.db.session import DatabaseManager
from app.gateway.ws_hub import DeviceWsHub
from app.handlers.registry import HandlerRegistry
from app.scheduler.backend import create_lease_backend
from app.scheduler.cron import CronScheduler
from app.scheduler.dispatcher import TaskDispatcher
from app.scheduler.wechat_cs_patrol import WeChatCsAutoPatrolScheduler
from app.services.digest_email import DigestEmailService
from app.services.monitor import start_monitor
from app.services.feature_counts import start_feature_counts
from app.services.unihub_client import UniHubClient

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)


def create_app(
    database_url: str | None = None,
    redis_url: str | None = None,
    bootstrap_demo: bool | None = None,
    start_background_loops: bool = True,
) -> FastAPI:
    task_host = None
    if settings.superbots_task_enabled:
        # Import the proactive tables before init_db, only for opted-in hosts.
        from app.services.task_host import TaskHost
        task_host = TaskHost(settings, database_url or settings.database_url)
    db_mgr = DatabaseManager(database_url or settings.database_url)
    ws_hub = DeviceWsHub()
    lease_backend = create_lease_backend(redis_url if redis_url is not None else settings.redis_url)
    handlers = HandlerRegistry()
    webhooks = WebhookDispatcher()
    digest_service = DigestEmailService()
    dispatcher = TaskDispatcher(
        db=db_mgr,
        ws_hub=ws_hub,
        lease_backend=lease_backend,
        handlers=handlers,
        webhooks=webhooks,
        digest_service=digest_service,
    )
    cron = CronScheduler(db=db_mgr)
    wechat_cs_patrol = WeChatCsAutoPatrolScheduler(db=db_mgr, ws_hub=ws_hub, dispatcher=dispatcher)

    # Bind handler's DB & webhook dispatcher to the app instance (critical for isolated test DBs)
    cs_handler = handlers._handlers.get("wechat_cs_agent")
    if cs_handler is not None:
        cs_handler._db_override = db_mgr
        cs_handler._webhooks = webhooks

    do_bootstrap = settings.bootstrap_demo_data if bootstrap_demo is None else bootstrap_demo

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        settings.validate_runtime_config()
        await db_mgr.init_db()
        if task_host:
            try:
                await task_host.start()
            except BaseException:
                await db_mgr.close()
                raise
        if do_bootstrap:
            await bootstrap_demo_if_empty(db_mgr)
        await dispatcher.reconcile_orphaned_tasks()
        if start_background_loops:
            dispatcher.start()
            cron.start()
            wechat_cs_patrol.start()
        monitor = start_monitor(ws_hub, settings) if start_background_loops else None
        features = start_feature_counts(ws_hub, settings) if monitor else None
        try:
            yield
        finally:
            if features:
                ws_hub.on_feature = None
                ws_hub.on_usage = None
                features.cancel()
                await asyncio.gather(features, return_exceptions=True)
            if monitor:
                monitor.cancel()
                await asyncio.gather(monitor, return_exceptions=True)
            await wechat_cs_patrol.stop()
            await cron.stop()
            await dispatcher.stop()
            await webhooks.close()
            # Close shared LLM client pools if present on handlers
            for h in getattr(handlers, "_handlers", {}).values():
                llm = getattr(h, "llm", None)
                if llm is not None and hasattr(llm, "close"):
                    try:
                        await llm.close()
                    except Exception:
                        pass
            await lease_backend.close()
            await db_mgr.close()

    app = FastAPI(
        title="TouchLink Server · 灵指中枢",
        version="0.6.21",
        description="TouchLink（灵指）多租户混合执行手机 Agent 控制面（L1 Intent + L2 Accessibility + L3 ESP32 BLE HID）",
        docs_url=None if settings.is_prod else "/docs",
        redoc_url=None if settings.is_prod else "/redoc",
        openapi_url=None if settings.is_prod else "/openapi.json",
        lifespan=lifespan,
    )

    app.state.db = db_mgr
    app.state.ws_hub = ws_hub
    app.state.lease = lease_backend
    app.state.handlers = handlers
    app.state.webhooks = webhooks
    app.state.digest = digest_service
    app.state.dispatcher = dispatcher
    app.state.cron = cron
    app.state.wechat_cs_patrol = wechat_cs_patrol
    app.state.unihub = UniHubClient()

    if not settings.is_prod:
        app.add_middleware(
            CORSMiddleware,
            allow_origins=["*"],
            allow_credentials=True,
            allow_methods=["*"],
            allow_headers=["*"],
        )

    app.include_router(auth_unihub.router)
    app.include_router(wallet.router)
    app.include_router(store.router)
    app.include_router(superbots_xhs.router)
    app.include_router(services.router)
    app.include_router(wechat_cs_superbots.router)
    app.include_router(login_verification.router)
    app.include_router(cutover_router)
    if task_host:
        task_host.mount(app, db_mgr, ws_hub)
    app.include_router(wechat_cs_device_assignment.router)
    app.include_router(blueprints.router)
    app.include_router(bounties.router)
    app.include_router(tenants.router)
    app.include_router(app_groups.router)
    app.include_router(devices.router)
    app.include_router(tasks.router)
    app.include_router(schedules.router)
    app.include_router(skills.router)
    app.include_router(voice_live.router)
    app.include_router(mcp.router)
    app.include_router(ws_device.router)

    @app.get("/health")
    @app.get("/healthz")
    async def health():
        return {
            "status": "ok",
            "env": settings.app_env,
            "online_devices": len(ws_hub.connected_device_ids()),
            "active_tasks": len(dispatcher._running_jobs),
        }

    @app.get("/readyz")
    async def readyz():
        # Verify DB connectivity with a lightweight query
        from sqlalchemy import text

        async with db_mgr.session_factory() as session:
            await session.execute(text("SELECT 1"))
        return {"ready": True, "online_devices": len(ws_hub.connected_device_ids())}

    @app.get("/metrics")
    async def metrics():
        brain = handlers._handlers.get("agentic_mobile")
        llm_stats = brain.llm.metrics_snapshot() if brain and hasattr(brain, "llm") and hasattr(brain.llm, "metrics_snapshot") else {}
        return {
            "ws": ws_hub.metrics_snapshot(),
            "dispatcher": dispatcher.metrics_snapshot(),
            "llm": llm_stats,
        }

    # Mount built TouchLink Web Console SPA at /console if present
    console_dir = Path(settings.console_dist_dir)
    if not console_dir.is_absolute():
        console_dir = (Path(__file__).resolve().parent.parent / settings.console_dist_dir).resolve()
    assets_dir = console_dir / "assets"
    if assets_dir.is_dir():
        app.mount("/console/assets", StaticFiles(directory=str(assets_dir)), name="console-assets")

    # Serve SEO Product Homepage at / if site/ exists (Nginx serves it statically in prod)
    site_dir = Path(settings.site_dist_dir)
    if not site_dir.is_absolute():
        site_dir = (Path(__file__).resolve().parent.parent / settings.site_dist_dir).resolve()
    brand_dir = site_dir / "brand"
    if brand_dir.is_dir():
        app.mount("/brand", StaticFiles(directory=str(brand_dir), html=True), name="site-brand")

    @app.get("/", include_in_schema=False)
    async def root_homepage():
        site_index = site_dir / "index.html"
        if site_index.is_file():
            return FileResponse(site_index)
        if (console_dir / "index.html").is_file():
            return RedirectResponse(url="/console", status_code=302)
        return {"service": "TouchLink Server", "docs": "/docs", "console": "/console"}

    @app.get("/en", include_in_schema=False)
    async def en_redirect():
        return RedirectResponse(url="/en/", status_code=301)

    @app.get("/en/", include_in_schema=False)
    async def en_homepage():
        en_index = site_dir / "en" / "index.html"
        if en_index.is_file():
            return FileResponse(en_index)
        return RedirectResponse(url="/", status_code=302)

    @app.get("/en/brand", include_in_schema=False)
    async def en_brand_redirect():
        return RedirectResponse(url="/en/brand/", status_code=301)

    @app.get("/en/brand/", include_in_schema=False)
    async def en_brand_page():
        en_brand_index = site_dir / "en" / "brand" / "index.html"
        if en_brand_index.is_file():
            return FileResponse(en_brand_index)
        return JSONResponse(status_code=404, content={"detail": "English brand page not found."})

    @app.get("/setup", include_in_schema=False)
    @app.get("/setup/", include_in_schema=False)
    async def setup_page():
        setup_index = site_dir / "setup" / "index.html"
        if setup_index.is_file():
            return FileResponse(setup_index)
        return RedirectResponse(url="/", status_code=302)

    @app.get("/hardware", include_in_schema=False)
    @app.get("/hardware/", include_in_schema=False)
    async def hardware_page():
        hw_index = site_dir / "hardware" / "index.html"
        if hw_index.is_file():
            return FileResponse(hw_index)
        return RedirectResponse(url="/", status_code=302)

    def _resolve_android_release_info() -> dict:
        import json as _json

        downloads_dir = site_dir / "downloads"
        apk_name = Path(settings.android_apk_filename).name or "touchlink-latest.apk"
        apk_path = downloads_dir / apk_name
        meta_path = downloads_dir / "latest.json"
        meta: dict = {}
        if meta_path.is_file():
            try:
                parsed = _json.loads(meta_path.read_text(encoding="utf-8"))
                if isinstance(parsed, dict):
                    meta = parsed
            except Exception:
                meta = {}

        external_url = settings.android_apk_download_url.strip()
        local_exists = apk_path.is_file()
        size_bytes = apk_path.stat().st_size if local_exists else int(meta.get("size_bytes") or 0)
        version = str(meta.get("version") or settings.android_app_version or "0.5.0")
        version_code = int(meta.get("version_code") or 0)
        min_version_code = int(meta.get("min_version_code") or 0)
        release_notes = str(meta.get("release_notes") or "").strip()
        return {
            "platform": "android",
            "package_id": "com.touchlink.android",
            "version": version,
            "version_code": version_code,
            "min_version_code": min_version_code,
            "release_notes": release_notes,
            "filename": apk_name,
            "download_url": external_url or f"/downloads/{apk_name}",
            "direct_download_path": "/download/android",
            "store_url": settings.android_apk_store_url.strip(),
            "available": bool(external_url or local_exists),
            "size_bytes": size_bytes,
            "sha256": str(meta.get("sha256") or ""),
            "updated_at": str(meta.get("updated_at") or ""),
        }

    @app.get("/api/v1/public/app-release", include_in_schema=False)
    async def public_app_release():
        return JSONResponse(
            content=_resolve_android_release_info(),
            headers={"Cache-Control": "no-cache"},
        )

    @app.get("/downloads/latest.json", include_in_schema=False)
    async def downloads_latest_json():
        return JSONResponse(
            content=_resolve_android_release_info(),
            headers={"Cache-Control": "no-cache"},
        )

    @app.get("/download/android", include_in_schema=False)
    @app.get("/download/android/", include_in_schema=False)
    @app.get("/downloads/{apk_file}", include_in_schema=False)
    async def download_android_apk(apk_file: str = ""):
        apk_name = Path(settings.android_apk_filename).name or "touchlink-latest.apk"
        if apk_file and apk_file != apk_name:
            return JSONResponse(status_code=404, content={"detail": "Requested file not found."})
        external_url = settings.android_apk_download_url.strip()
        if external_url:
            return RedirectResponse(url=external_url, status_code=302)
        apk_path = (site_dir / "downloads" / apk_name).resolve()
        downloads_root = (site_dir / "downloads").resolve()
        if str(apk_path).startswith(str(downloads_root)) and apk_path.is_file():
            return FileResponse(
                apk_path,
                media_type="application/vnd.android.package-archive",
                filename=apk_name,
                headers={"Cache-Control": "no-cache"},
            )
        return JSONResponse(
            status_code=404,
            content={"detail": f"Android APK ({apk_name}) not published yet."},
        )

    @app.get("/.well-known/assetlinks.json", include_in_schema=False)
    async def android_assetlinks():
        static_file = site_dir / ".well-known" / "assetlinks.json"
        if static_file.is_file():
            return FileResponse(static_file, media_type="application/json")
        fingerprints = [
            fp.strip().upper()
            for fp in settings.android_app_sha256_cert_fingerprints.split(",")
            if fp.strip()
        ]
        if not fingerprints:
            return JSONResponse(status_code=404, content={"detail": "App Links not configured."})
        return JSONResponse(
            content=[
                {
                    "relation": ["delegate_permission/common.handle_all_urls"],
                    "target": {
                        "namespace": "android_app",
                        "package_name": "com.touchlink.android",
                        "sha256_cert_fingerprints": fingerprints,
                    },
                }
            ]
        )

    @app.get("/.well-known/llms.txt", include_in_schema=False)
    async def wellknown_llms():
        return RedirectResponse(url="/llms.txt", status_code=301)

    @app.get("/.well-known/agent-manifest.json", include_in_schema=False)
    async def wellknown_agent_manifest():
        return RedirectResponse(url="/agent-manifest.json", status_code=301)

    _site_media_types = {
        "llms.txt": "text/markdown; charset=utf-8",
        "llms-full.txt": "text/markdown; charset=utf-8",
        "agent-manifest.json": "application/json; charset=utf-8",
    }
    for _static_name in (
        "site.css",
        "robots.txt",
        "sitemap.xml",
        "llms.txt",
        "llms-full.txt",
        "agent-manifest.json",
        "favicon.svg",
    ):
        def _make_site_file_handler(filename: str):
            async def _serve_site_file():
                target = site_dir / filename
                if target.is_file():
                    return FileResponse(target, media_type=_site_media_types.get(filename))
                return JSONResponse(status_code=404, content={"detail": "Not found."})
            return _serve_site_file
        app.add_api_route(f"/{_static_name}", _make_site_file_handler(_static_name), methods=["GET"], include_in_schema=False)

    @app.get("/console", include_in_schema=False)
    @app.get("/console/{subpath:path}", include_in_schema=False)
    async def serve_console_spa(subpath: str = ""):
        index_html = console_dir / "index.html"
        if not index_html.is_file():
            return {"detail": "Web console not built yet. Run `cd web_console && npm install && npm run build`."}
        if subpath:
            candidate = (console_dir / subpath).resolve()
            if str(candidate).startswith(str(console_dir)) and candidate.is_file():
                return FileResponse(candidate)
        return FileResponse(index_html)

    return app


app = create_app()
