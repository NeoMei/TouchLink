from __future__ import annotations

import logging
from contextlib import asynccontextmanager

from fastapi import FastAPI

from app.api.v1 import app_groups, devices, mcp, schedules, skills, tasks, tenants, ws_device
from app.bootstrap import bootstrap_demo_if_empty
from app.callbacks.webhook import WebhookDispatcher
from app.config import settings
from app.db.session import DatabaseManager
from app.gateway.ws_hub import DeviceWsHub
from app.handlers.registry import HandlerRegistry
from app.scheduler.backend import create_lease_backend
from app.scheduler.cron import CronScheduler
from app.scheduler.dispatcher import TaskDispatcher
from app.services.digest_email import DigestEmailService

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

    do_bootstrap = settings.bootstrap_demo_data if bootstrap_demo is None else bootstrap_demo

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        await db_mgr.init_db()
        if do_bootstrap:
            await bootstrap_demo_if_empty(db_mgr)
        if start_background_loops:
            dispatcher.start()
            cron.start()
        try:
            yield
        finally:
            await cron.stop()
            await dispatcher.stop()
            await lease_backend.close()
            await db_mgr.close()

    app = FastAPI(
        title="TouchLink Server · 灵指中枢",
        version="0.3.0",
        description="TouchLink（灵指）多租户混合执行手机 Agent 控制面（L1 Intent + L2 Accessibility + L3 ESP32 BLE HID）",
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

    app.include_router(tenants.router)
    app.include_router(app_groups.router)
    app.include_router(devices.router)
    app.include_router(tasks.router)
    app.include_router(schedules.router)
    app.include_router(skills.router)
    app.include_router(mcp.router)
    app.include_router(ws_device.router)

    @app.get("/health")
    async def health():
        return {
            "status": "ok",
            "online_devices": len(ws_hub.connected_device_ids()),
        }

    return app


app = create_app()
