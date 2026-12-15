from __future__ import annotations

import logging
from datetime import timedelta

from sqlalchemy import func, select

from app.config import settings
from app.core.security import hash_secret
from app.db.models import AppGroup, Device, ScheduledJob, Tenant, utcnow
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

        cnt = await session.execute(select(func.count(Tenant.id)))
        if (cnt.scalar() or 0) > 0:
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
                "open_unread_chats": False,
                "max_open_chats": 3,
            },
            default_max_steps=10,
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
                "open_unread_chats": False,
                "max_open_chats": 3,
            },
            default_max_steps=10,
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
                "cleanup_on_finish": {"go_home": True, "clear_clipboard": True, "release_ble": True},
            },
            handler_type="hybrid_vision",
            handler_config_json={},
            default_max_steps=15,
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

        session.add_all([wechat_group, douyin_group, clean_hw_group, demo_device, patrol_job])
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
