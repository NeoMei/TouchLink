from __future__ import annotations

import logging
from datetime import timedelta

from sqlalchemy import func, select

from app.config import settings
from app.core.security import hash_secret
from app.db.models import AppGroup, AppSkill, Device, ScheduledJob, Tenant, utcnow
from app.db.session import DatabaseManager

logger = logging.getLogger("agent_server.bootstrap")

DEMO_TENANT_API_KEY = "tk_demo_local_dev_key"
DEMO_DEVICE_ID = "touchlink-demo-01"
DEMO_DEVICE_TOKEN = "devtok_demo_local_dev_token"
DEMO_ESP_DEVICE_ID = "touchlink-esp-01"
DEMO_ESP_DEVICE_TOKEN = "devtok_esp_local_dev_token"


async def bootstrap_demo_if_empty(db: DatabaseManager) -> None:
    """Seeds an out-of-the-box multi-AppGroup setup (WeChat + Douyin patrol + Clean-OS ESP32) on boot."""
    async with db.session_factory() as session:
        # Ensure standalone ESP32 direct-WS device exists even on upgraded dev DBs
        esp_dev = await session.get(Device, DEMO_ESP_DEVICE_ID)
        if esp_dev is None:
            session.add(
                Device(
                    id=DEMO_ESP_DEVICE_ID,
                    tenant_id=None,
                    pool_name="clean_hw",
                    token_hash=hash_secret(DEMO_ESP_DEVICE_TOKEN),
                    status="offline",
                )
            )
            await session.commit()

        # Always ensure global default AppSkill tips exist even on upgraded dev DBs
        default_skill_specs = [
            (
                "*",
                "优先跳过弹窗与广告",
                "遇到 win=dialog 弹窗、开屏广告或升级提示时，优先点击「跳过」「关闭」「暂不」「以后再说」或右上角叉号，不要强行操作底层控件。",
                10,
            ),
            (
                "com.tencent.mm",
                "微信双开、输入栏状态与发送消息技巧",
                "1) ColorOS/MIUI 弹出双开选择框时选主微信；2) 微信隐藏无障碍树(node_count=0)，点击与输入使用 executor=auto（stealth 模式下自动走 ESP32 物理 HID）；3) 聊天页底部若显示「按住 说话」且左下角是键盘图标，点一次左下角键盘图标(约x=62,y=948)切为文字模式；4) 若底部已是白色方框（灰字占位「可按住 转文字」，左下角是声波图标），则**已经处于文字输入模式**（蓝牙硬件键盘连着时软键盘默认不弹出，属正常现象！），直接调用 set_text(x=420,y=948,text=...,clear_first=false,submit=false) 聚焦并粘贴文字，随后点击右下角绿色「发送」按钮即可。",
                10,
            ),
            (
                "com.ss.android.ugc.aweme",
                "抖音全屏视频流点击降级",
                "抖音首页全屏视频层可能拦截无障碍点击，若底部 Tab 点击无变化直接切 executor=esp32 物理点击。",
                9,
            ),
            (
                "*",
                "主流 App 防风控拟人操作规范",
                "操作小红书/微信/抖音/淘宝/美团等主流 App 时保持人类浏览习惯：不要对同一区域高频狂点或反复冷启，先看清页面再操作；在 stealth 模式下端侧会自动通过 ESP32 物理 HID 与弧线滑动规避软件注入特征。",
                10,
            ),
        ]
        existing_skill_titles = set(
            (await session.execute(select(AppSkill.title).where(AppSkill.tenant_id.is_(None)))).scalars().all()
        )
        added_skills = False
        for pkg, title, tip, prio in default_skill_specs:
            if title not in existing_skill_titles:
                session.add(
                    AppSkill(
                        tenant_id=None,
                        app_package=pkg,
                        title=title,
                        tip_content=tip,
                        priority=prio,
                    )
                )
                added_skills = True
        if added_skills:
            await session.commit()

        cnt = await session.execute(select(func.count(Tenant.id)))
        if (cnt.scalar() or 0) > 0:
            # Idempotently ensure existing personal_default tenant gets the new general_agent AppGroup
            def_ten = (
                await session.execute(select(Tenant).where(Tenant.code == "personal_default"))
            ).scalar_one_or_none()
            if def_ten is not None:
                has_gen = (
                    await session.execute(
                        select(AppGroup).where(AppGroup.tenant_id == def_ten.id, AppGroup.code == "general_agent")
                    )
                ).scalar_one_or_none()
                if has_gen is None:
                    session.add(
                        AppGroup(
                            tenant_id=def_ten.id,
                            code="general_agent",
                            name="通用自主手机操作 Agent",
                            target_packages=[],
                            required_capabilities=["intent", "a11y"],
                            policy_json={
                                "preferred_capabilities": ["esp32_touch"],
                                "executor_priority": ["intent", "a11y", "esp32"],
                                "auto_fallback_to_esp32": True,
                                "verify_ui_change_ms": 360,
                                "settle_wait_ms": 950,
                                "observe_mode": "som_hybrid",
                                "humanize": "stealth",
                                "max_nodes": 130,
                                "cleanup_on_finish": {"go_home": False, "clear_clipboard": True, "release_ble": True},
                            },
                            handler_type="agentic_mobile",
                            handler_config_json={},
                            default_max_steps=25,
                        )
                    )
                    await session.commit()
                    logger.info("Upgraded existing tenant 'personal_default' with AppGroup 'general_agent'")
            return

        tenant = Tenant(
            code="personal_default",
            name="默认个人租户",
            api_key_hash=hash_secret(DEMO_TENANT_API_KEY),
            webhook_secret="whsec_demo_local_secret",
            default_email_to=settings.default_email_to,
            max_concurrency=3,
        )
        session.add(tenant)
        await session.flush()

        # AppGroup 1: WeChat new message check (L1 Intent + L2 A11y + L3 ESP32 fallback)
        wechat_group = AppGroup(
            tenant_id=tenant.id,
            code="wechat_msg_check",
            name="微信新消息巡检",
            target_packages=["com.tencent.mm"],
            required_capabilities=["intent", "a11y"],
            policy_json={
                "preferred_capabilities": ["esp32_touch"],
                "executor_priority": ["intent", "a11y", "esp32"],
                "auto_fallback_to_esp32": True,
                "verify_ui_change_ms": 380,
                "observe_mode": "ui_tree_first",
                "max_nodes": 140,
                "cleanup_on_finish": {"go_home": True, "clear_clipboard": True, "release_ble": True},
            },
            handler_type="wechat_msg_check",
            handler_config_json={
                "only_unread": True,
                "open_unread_chats": True,
                "max_open_chats": 5,
            },
            default_max_steps=24,
        )

        # AppGroup 2: Douyin new message check (L1 Intent + L2 A11y + automatic ESP32 fallback on video feed)
        douyin_group = AppGroup(
            tenant_id=tenant.id,
            code="douyin_msg_check",
            name="抖音新消息巡检",
            target_packages=["com.ss.android.ugc.aweme"],
            required_capabilities=["intent", "a11y"],
            policy_json={
                "preferred_capabilities": ["esp32_touch"],
                "executor_priority": ["intent", "a11y", "esp32"],
                "auto_fallback_to_esp32": True,
                "verify_ui_change_ms": 420,
                "observe_mode": "ui_tree_first",
                "max_nodes": 140,
                "cleanup_on_finish": {"go_home": True, "clear_clipboard": True, "release_ble": True},
            },
            handler_type="douyin_msg_check",
            handler_config_json={
                "only_unread": True,
                "open_unread_chats": True,
                "max_open_chats": 5,
            },
            default_max_steps=24,
        )

        # AppGroup 3: Example strict Clean-OS hardware-only pool group
        clean_hw_group = AppGroup(
            tenant_id=tenant.id,
            code="strict_hw_only",
            name="强风控纯净硬件池示例",
            target_packages=[],
            required_capabilities=["clean_os", "esp32_touch"],
            policy_json={
                "executor_priority": ["esp32"],
                "observe_mode": "vision_only",
                "humanize": "stealth",
                "cleanup_on_finish": {"go_home": True, "clear_clipboard": True, "release_ble": True},
            },
            handler_type="hybrid_vision",
            handler_config_json={},
            default_max_steps=15,
        )

        # AppGroup 4: General-purpose autonomous SOTA mobile agent group (L1+L2+SoM+L3 ESP32)
        general_agent_group = AppGroup(
            tenant_id=tenant.id,
            code="general_agent",
            name="通用自主手机操作 Agent",
            target_packages=[],
            required_capabilities=["intent", "a11y"],
            policy_json={
                "preferred_capabilities": ["esp32_touch"],
                "executor_priority": ["intent", "a11y", "esp32"],
                "auto_fallback_to_esp32": True,
                "verify_ui_change_ms": 360,
                "settle_wait_ms": 950,
                "observe_mode": "som_hybrid",
                "max_nodes": 130,
                "cleanup_on_finish": {"go_home": False, "clear_clipboard": True, "release_ble": True},
            },
            handler_type="agentic_mobile",
            handler_config_json={},
            default_max_steps=25,
        )

        # Default provisioned Android device (shared pool)
        demo_device = Device(
            id=DEMO_DEVICE_ID,
            tenant_id=None,
            pool_name="standard",
            token_hash=hash_secret(DEMO_DEVICE_TOKEN),
            status="offline",
        )

        # Periodic patrol job: check WeChat + Douyin every 10 minutes
        patrol_job = ScheduledJob(
            tenant_id=tenant.id,
            name="微信与抖音每10分钟新消息巡检",
            app_group_codes=["wechat_msg_check", "douyin_msg_check"],
            interval_seconds=600,
            email_to=settings.default_email_to,
            email_subject_prefix="[TouchLink 灵指 · 微信/抖音新消息]",
            use_llm_summary=True,
            enabled=True,
            next_run_at=utcnow() + timedelta(seconds=600),
        )

        session.add_all([wechat_group, douyin_group, clean_hw_group, general_agent_group, demo_device, patrol_job])
        await session.commit()

        logger.info("=" * 68)
        logger.info("Bootstrapped default multi-tenant demo configuration:")
        logger.info("  Tenant Code      : %s", tenant.code)
        logger.info("  Tenant X-API-Key : %s", DEMO_TENANT_API_KEY)
        logger.info("  Device ID        : %s (Android App)", DEMO_DEVICE_ID)
        logger.info("  Device Token     : %s", DEMO_DEVICE_TOKEN)
        logger.info("  ESP32 Direct ID  : %s (Standalone Wi-Fi)", DEMO_ESP_DEVICE_ID)
        logger.info("  ESP32 Direct Tok : %s", DEMO_ESP_DEVICE_TOKEN)
        logger.info("  Scheduled Job    : %s (every 600s -> %s)", patrol_job.name, patrol_job.email_to)
        logger.info("=" * 68)
