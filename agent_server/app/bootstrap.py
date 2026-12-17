from __future__ import annotations

import logging
from datetime import timedelta

from sqlalchemy import func, select

from app.config import settings
from app.core.security import hash_secret
from app.db.models import (
    AppGroup,
    AppSkill,
    Device,
    ScheduledJob,
    TaskBlueprint,
    TaskBounty,
    Tenant,
    User,
    utcnow,
)
from app.db.session import DatabaseManager
from app.services.wallet_ledger import credit_available, ensure_wallet, freeze_bounty_escrow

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

                has_video_archive = (
                    await session.execute(
                        select(AppGroup).where(
                            AppGroup.tenant_id == def_ten.id,
                            AppGroup.code == "wechat_video_archive",
                        )
                    )
                ).scalar_one_or_none()
                if has_video_archive is None:
                    session.add(
                        AppGroup(
                            tenant_id=def_ten.id,
                            code="wechat_video_archive",
                            name="微信视频号 → 元宝分析 → AgentWiki 自动归档",
                            target_packages=["com.tencent.mm"],
                            required_capabilities=["intent", "a11y"],
                            policy_json={
                                "preferred_capabilities": ["esp32_touch"],
                                "executor_priority": ["esp32", "intent", "a11y"],
                                "auto_fallback_to_esp32": True,
                                "verify_ui_change_ms": 420,
                                "settle_wait_ms": 1100,
                                "observe_mode": "vision_only",
                                "humanize": "stealth",
                                "cleanup_on_finish": {
                                    "go_home": True,
                                    "clear_clipboard": True,
                                    "release_ble": True,
                                },
                            },
                            handler_type="wechat_video_archive",
                            handler_config_json={
                                "source_chat_query": "wjcszs",
                                "max_videos_per_run": 3,
                                "tags": ["视频号", "元宝"],
                            },
                            default_max_steps=45,
                        )
                    )
                    await session.commit()
                    logger.info("Upgraded existing tenant 'personal_default' with AppGroup 'wechat_video_archive'")
                await _ensure_platform_blueprints_and_samples(session, def_ten.id)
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

        # AppGroup 5: WeChat Channels -> Yuanbao -> AgentWiki cloud archive (stealth hardware-first)
        video_archive_group = AppGroup(
            tenant_id=tenant.id,
            code="wechat_video_archive",
            name="微信视频号 → 元宝分析 → AgentWiki 自动归档",
            target_packages=["com.tencent.mm"],
            required_capabilities=["intent", "a11y"],
            policy_json={
                "preferred_capabilities": ["esp32_touch"],
                "executor_priority": ["esp32", "intent", "a11y"],
                "auto_fallback_to_esp32": True,
                "verify_ui_change_ms": 420,
                "settle_wait_ms": 1100,
                "observe_mode": "vision_only",
                "humanize": "stealth",
                "cleanup_on_finish": {"go_home": True, "clear_clipboard": True, "release_ble": True},
            },
            handler_type="wechat_video_archive",
            handler_config_json={
                "source_chat_query": "wjcszs",
                "max_videos_per_run": 3,
                "tags": ["视频号", "元宝"],
            },
            default_max_steps=45,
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

        session.add_all(
            [wechat_group, douyin_group, clean_hw_group, general_agent_group, video_archive_group, demo_device, patrol_job]
        )
        await session.commit()
        await _ensure_platform_blueprints_and_samples(session, tenant.id)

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


async def _ensure_platform_blueprints_and_samples(session, tenant_id: str) -> None:
    """Idempotently seeds demo_admin, built-in TaskBlueprints (incl. wechat_video_archive), and starter bounties."""
    admin_user = (await session.execute(select(User).where(User.username == "demo_admin"))).scalar_one_or_none()
    if admin_user is None:
        admin_user = User(
            username="demo_admin",
            display_name="灵指管理员 (Demo)",
            email="admin@touchlink.local",
            role="admin",
            tenant_id=tenant_id,
        )
        session.add(admin_user)
        await session.flush()
    await ensure_wallet(session, admin_user.id)
    await credit_available(
        session,
        user_id=admin_user.id,
        amount_cents=50000,  # ¥500.00 dev initial balance
        idempotency_key="bootstrap:demo_admin_seed_wallet",
        entry_type="dev_topup",
        ref_type="bootstrap",
        ref_id="seed",
        memo="初始化演示管理员余额（接入 UniHub 后由真实充值同步）",
    )

    builtin_blueprints = [
        {
            "code": "wechat_video_archive",
            "name": "微信视频号 → 元宝分析 → AgentWiki 自动归档",
            "description": "拟人巡检微信「文件传输助手」中的视频号卡片，单条转发给元宝生成深度分析，提取封面、原视频链接与分析正文并云端归档至 AgentWiki。",
            "category": "wechat_knowledge",
            "source_type": "builtin_handler",
            "app_group_code": "wechat_video_archive",
            "target_packages": ["com.tencent.mm"],
            "required_capabilities": ["intent", "a11y"],
            "policy_json": {"preferred_capabilities": ["esp32_touch"], "humanize": "stealth"},
            "input_schema_json": {
                "source_chat_query": {"type": "string", "title": "源会话拼音检索", "default": "wjcszs"},
                "max_videos_per_run": {"type": "integer", "title": "单次归档上限", "default": 3, "min": 1, "max": 10},
                "space_id": {"type": "string", "title": "AgentWiki Space ID", "default": settings.agentwiki_default_space_id},
            },
            "output_schema_json": {
                "archived_count": {"type": "integer", "title": "成功归档条数"},
                "items": {"type": "array", "title": "视频归档明细（标题/作者/原链接/AgentWiki ID）"},
            },
            "visibility": "private",
        },
        {
            "code": "wechat_msg_check",
            "name": "微信未读新消息巡检",
            "description": "自动进入微信检查未读红点与会话内容，跨轮次指纹去重并触发邮件汇总。",
            "category": "social_patrol",
            "source_type": "builtin_handler",
            "app_group_code": "wechat_msg_check",
            "target_packages": ["com.tencent.mm"],
            "required_capabilities": ["intent", "a11y"],
            "policy_json": {"preferred_capabilities": ["esp32_touch"], "humanize": "natural"},
            "input_schema_json": {"only_unread": {"type": "boolean", "title": "仅巡检未读", "default": True}},
            "output_schema_json": {"new_message_count": {"type": "integer", "title": "新消息条数"}},
            "visibility": "private",
        },
        {
            "code": "douyin_msg_check",
            "name": "抖音未读私信与互动巡检",
            "description": "自动拉起抖音进入消息页（全屏视频层自动降级 ESP32 硬件点击），提取未读互动并去重汇报。",
            "category": "social_patrol",
            "source_type": "builtin_handler",
            "app_group_code": "douyin_msg_check",
            "target_packages": ["com.ss.android.ugc.aweme"],
            "required_capabilities": ["intent", "a11y"],
            "policy_json": {"preferred_capabilities": ["esp32_touch"], "humanize": "natural"},
            "input_schema_json": {"only_unread": {"type": "boolean", "title": "仅巡检未读", "default": True}},
            "output_schema_json": {"new_message_count": {"type": "integer", "title": "新消息条数"}},
            "visibility": "private",
        },
        {
            "code": "general_agent",
            "name": "通用自主跨 App 探索任务 (Agentic)",
            "description": "输入任意自然语言任务目标，由云端认知大脑结合 SoM 视觉与 L1/L2/L3 混合执行自主规划完成。",
            "category": "general",
            "source_type": "agentic_prompt",
            "app_group_code": "general_agent",
            "target_packages": [],
            "required_capabilities": ["intent", "a11y"],
            "policy_json": {"preferred_capabilities": ["esp32_touch"], "humanize": "stealth"},
            "input_schema_json": {"goal": {"type": "string", "title": "自然语言任务目标", "default": ""}},
            "output_schema_json": {"summary": {"type": "string", "title": "任务完成总结"}},
            "visibility": "public",
        },
        {
            "code": "public_info_verify_dsl",
            "name": "公开页面信息核验与截图采集 (DSL 模板)",
            "description": "标准声明式 Workflow DSL 示例：打开指定公开页面或系统设置核验状态，提取文本与现场截图并自动验真。",
            "category": "research",
            "source_type": "uploaded_dsl",
            "app_group_code": "workflow_dsl_runner",
            "target_packages": [],
            "required_capabilities": ["intent", "a11y"],
            "policy_json": {"preferred_capabilities": ["esp32_touch"], "humanize": "natural"},
            "dsl_json": {
                "dsl_version": "1.0",
                "meta": {"name": "公开页面信息核验", "humanize": "natural", "default_executor": "auto", "fallback": "esp32"},
                "steps": [
                    {"id": "s1", "name": "唤醒屏幕", "op": "wake_screen", "wait_after_ms": [300, 500]},
                    {"id": "s2", "name": "提取当前页面文本与证据截图", "op": "extract_text", "save_to": "ctx.page_texts"},
                ],
            },
            "input_schema_json": {"target_note": {"type": "string", "title": "核验说明", "default": "核验设备运行状态"}},
            "output_schema_json": {"extracted": {"type": "object", "title": "采集结果"}},
            "verification_policy_json": {"mode": "auto", "require_evidence_screenshot": False},
            "visibility": "public",
            "royalty_bps": 500,
        },
    ]

    bp_by_code: dict[str, TaskBlueprint] = {}
    for spec in builtin_blueprints:
        existing = (
            await session.execute(select(TaskBlueprint).where(TaskBlueprint.code == spec["code"]))
        ).scalar_one_or_none()
        if existing is None:
            existing = TaskBlueprint(
                tenant_id=tenant_id,
                creator_user_id=admin_user.id,
                **spec,
            )
            session.add(existing)
            await session.flush()
        bp_by_code[spec["code"]] = existing

    # Seed starter visible tasks/bounties only if none exist yet
    bnt_cnt = int((await session.execute(select(func.count(TaskBounty.id)))).scalar() or 0)
    if bnt_cnt == 0:
        now = utcnow()
        video_bp = bp_by_code["wechat_video_archive"]
        private_video_bounty = TaskBounty(
            blueprint_id=video_bp.id,
            blueprint_version=video_bp.version,
            tenant_id=tenant_id,
            publisher_user_id=admin_user.id,
            title="微信视频号内容自动提取与归档（私有任务）",
            description="从微信「文件传输助手」获取最新视频号卡片，单条拟人转发元宝提取摘要与原链接并自动归档至 AgentWiki。",
            category="wechat_knowledge",
            visibility="private",
            dispatch_mode="pull_marketplace",
            input_payload={
                "source_chat_query": "wjcszs",
                "max_videos_per_run": 3,
                "space_id": settings.agentwiki_default_space_id,
            },
            required_capabilities=["intent", "a11y"],
            required_packages=["com.tencent.mm"],
            quota_total=100,
            reward_cents=0,
            hw_bonus_cents=0,
            verify_mode="auto",
            status="published",
            published_at=now,
        )

        pub_bp = bp_by_code["public_info_verify_dsl"]
        escrow_unit = 300 + 15 + 15  # base 300 + 5% fee + 5% royalty
        escrow_total = escrow_unit * 10
        sample_public_bounty = TaskBounty(
            blueprint_id=pub_bp.id,
            blueprint_version=pub_bp.version,
            tenant_id=tenant_id,
            publisher_user_id=admin_user.id,
            title="【官方悬赏】公开页面真机信息采集与核验",
            description="使用 TouchLink 真机节点打开目标公开页面完成信息核验并回传结构化结果与证据截图，系统自动验真秒结奖励金。",
            category="research",
            visibility="public",
            dispatch_mode="pull_marketplace",
            input_payload={"target_note": "完成公开页面内容采集与截屏核验"},
            required_capabilities=["intent", "a11y"],
            required_packages=[],
            quota_total=10,
            reward_cents=300,
            hw_bonus_cents=0,
            fee_cents_per_unit=15,
            royalty_cents_per_unit=15,
            escrow_total_cents=escrow_total,
            escrow_remaining_cents=escrow_total,
            verify_mode="auto",
            status="published",
            published_at=now,
        )
        session.add_all([private_video_bounty, sample_public_bounty])
        await session.flush()
        await freeze_bounty_escrow(
            session,
            publisher_user_id=admin_user.id,
            bounty_id=sample_public_bounty.id,
            amount_cents=escrow_total,
            memo="初始化官方公开悬赏托管资金",
        )
    await session.commit()


async def bootstrap_production_catalog(db: DatabaseManager) -> None:
    """Idempotently seeds built-in AppSkills, AppGroups, and TaskBlueprints for production without weak demo keys."""
    import secrets

    await db.init_db()
    async with db.session_factory() as session:
        # 1. Global AppSkills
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
                "1) ColorOS/MIUI 弹出双开选择框时选主微信；2) 微信隐藏无障碍树(node_count=0)，点击与输入使用 executor=auto（stealth 模式下自动走 ESP32 物理 HID）；3) 聊天页底部若显示「按住 说话」且左下角是键盘图标，点一次左下角键盘图标(约x=62,y=948)切为文字模式；4) 若底部已是白色方框，直接调用 set_text 聚焦并粘贴文字，随后点击右下角绿色「发送」按钮即可。",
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
                "操作小红书/微信/抖音/淘宝/美团等主流 App 时保持人类浏览习惯：不要对同一区域高频狂点或反复冷启，在 stealth 模式下端侧会自动通过 ESP32 物理 HID 与弧线滑动规避软件注入特征。",
                10,
            ),
        ]
        existing_skill_titles = set(
            (await session.execute(select(AppSkill.title).where(AppSkill.tenant_id.is_(None)))).scalars().all()
        )
        for pkg, title, tip, prio in default_skill_specs:
            if title not in existing_skill_titles:
                session.add(AppSkill(tenant_id=None, app_package=pkg, title=title, tip_content=tip, priority=prio))

        # 2. Official Tenant (strong random API key hash, never hardcoded dev secret)
        tenant = (await session.execute(select(Tenant).order_by(Tenant.created_at.asc()).limit(1))).scalar_one_or_none()
        if tenant is None:
            tenant = Tenant(
                code="touchlink_official",
                name="灵指官方平台 (TouchLink)",
                api_key_hash=hash_secret(f"tk_prod_{secrets.token_urlsafe(32)}"),
                webhook_secret=f"whsec_{secrets.token_urlsafe(24)}",
                status="active",
            )
            session.add(tenant)
            await session.flush()

        # 3. Core AppGroups
        group_specs = [
            ("wechat_video_archive", "微信视频号提取与 AgentWiki 归档", ["com.tencent.mm"], {"preferred_capabilities": ["esp32_touch"], "humanize": "stealth"}),
            ("wechat_msg_check", "微信未读新消息巡检", ["com.tencent.mm"], {"preferred_capabilities": ["esp32_touch"], "humanize": "natural"}),
            ("douyin_msg_check", "抖音未读私信与互动巡检", ["com.ss.android.ugc.aweme"], {"preferred_capabilities": ["esp32_touch"], "humanize": "natural"}),
            ("general_agent", "通用自主手机操作 Agent", [], {"preferred_capabilities": ["esp32_touch"], "humanize": "stealth"}),
            ("workflow_dsl_runner", "通用声明式任务蓝图执行器", [], {"preferred_capabilities": ["esp32_touch"], "humanize": "natural"}),
        ]
        for code, name, pkgs, policy in group_specs:
            exists = (
                await session.execute(select(AppGroup).where(AppGroup.tenant_id == tenant.id, AppGroup.code == code))
            ).scalar_one_or_none()
            if exists is None:
                session.add(
                    AppGroup(
                        tenant_id=tenant.id,
                        code=code,
                        name=name,
                        target_packages=pkgs,
                        required_capabilities=["intent", "a11y"],
                        policy_json=policy,
                    )
                )

        # 4. Official System User (no demo password/login)
        sys_user = (await session.execute(select(User).where(User.username == "touchlink_official"))).scalar_one_or_none()
        if sys_user is None:
            sys_user = User(
                username="touchlink_official",
                display_name="灵指官方",
                email="quukk2026@agent.qq.com",
                role="admin",
                tenant_id=tenant.id,
            )
            session.add(sys_user)
            await session.flush()
        await ensure_wallet(session, sys_user.id)

        # 5. Built-in TaskBlueprints
        builtin_blueprints = [
            {
                "code": "wechat_video_archive",
                "name": "微信视频号 → 元宝分析 → AgentWiki 自动归档",
                "description": "拟人巡检微信「文件传输助手」中的视频号卡片，单条转发给元宝生成深度分析，提取封面、原视频链接与分析正文并云端归档至 AgentWiki。",
                "category": "wechat_knowledge",
                "source_type": "builtin_handler",
                "app_group_code": "wechat_video_archive",
                "target_packages": ["com.tencent.mm"],
                "required_capabilities": ["intent", "a11y"],
                "policy_json": {"preferred_capabilities": ["esp32_touch"], "humanize": "stealth"},
                "input_schema_json": {
                    "source_chat_query": {"type": "string", "title": "源会话拼音检索", "default": "wjcszs"},
                    "max_videos_per_run": {"type": "integer", "title": "单次归档上限", "default": 3, "min": 1, "max": 10},
                    "space_id": {"type": "string", "title": "AgentWiki Space ID", "default": settings.agentwiki_default_space_id},
                },
                "output_schema_json": {
                    "archived_count": {"type": "integer", "title": "成功归档条数"},
                    "items": {"type": "array", "title": "视频归档明细（标题/作者/原链接/AgentWiki ID）"},
                },
                "visibility": "public",
            },
            {
                "code": "wechat_msg_check",
                "name": "微信未读新消息巡检",
                "description": "自动进入微信检查未读红点与会话内容，跨轮次指纹去重并触发邮件汇总。",
                "category": "social_patrol",
                "source_type": "builtin_handler",
                "app_group_code": "wechat_msg_check",
                "target_packages": ["com.tencent.mm"],
                "required_capabilities": ["intent", "a11y"],
                "policy_json": {"preferred_capabilities": ["esp32_touch"], "humanize": "natural"},
                "input_schema_json": {"only_unread": {"type": "boolean", "title": "仅巡检未读", "default": True}},
                "output_schema_json": {"new_message_count": {"type": "integer", "title": "新消息条数"}},
                "visibility": "public",
            },
            {
                "code": "douyin_msg_check",
                "name": "抖音未读私信与互动巡检",
                "description": "自动拉起抖音进入消息页（全屏视频层自动降级 ESP32 硬件点击），提取未读互动并去重汇报。",
                "category": "social_patrol",
                "source_type": "builtin_handler",
                "app_group_code": "douyin_msg_check",
                "target_packages": ["com.ss.android.ugc.aweme"],
                "required_capabilities": ["intent", "a11y"],
                "policy_json": {"preferred_capabilities": ["esp32_touch"], "humanize": "natural"},
                "input_schema_json": {"only_unread": {"type": "boolean", "title": "仅巡检未读", "default": True}},
                "output_schema_json": {"new_message_count": {"type": "integer", "title": "新消息条数"}},
                "visibility": "public",
            },
            {
                "code": "general_agent",
                "name": "通用自主跨 App 探索任务 (Agentic)",
                "description": "输入任意自然语言任务目标，由云端认知大脑结合 SoM 视觉与 L1/L2/L3 混合执行自主规划完成。",
                "category": "general",
                "source_type": "agentic_prompt",
                "app_group_code": "general_agent",
                "target_packages": [],
                "required_capabilities": ["intent", "a11y"],
                "policy_json": {"preferred_capabilities": ["esp32_touch"], "humanize": "stealth"},
                "input_schema_json": {"goal": {"type": "string", "title": "自然语言任务目标", "default": ""}},
                "output_schema_json": {"summary": {"type": "string", "title": "任务完成总结"}},
                "visibility": "public",
            },
            {
                "code": "public_info_verify_dsl",
                "name": "公开页面信息核验与截图采集 (DSL 模板)",
                "description": "标准声明式 Workflow DSL 示例：打开指定公开页面或系统设置核验状态，提取文本与现场截图并自动验真。",
                "category": "research",
                "source_type": "uploaded_dsl",
                "app_group_code": "workflow_dsl_runner",
                "target_packages": [],
                "required_capabilities": ["intent", "a11y"],
                "policy_json": {"preferred_capabilities": ["esp32_touch"], "humanize": "natural"},
                "dsl_json": {
                    "dsl_version": "1.0",
                    "meta": {"name": "公开页面信息核验", "humanize": "natural", "default_executor": "auto", "fallback": "esp32"},
                    "steps": [
                        {"id": "s1", "name": "唤醒屏幕", "op": "wake_screen", "wait_after_ms": [300, 500]},
                        {"id": "s2", "name": "提取当前页面文本与证据截图", "op": "extract_text", "save_to": "ctx.page_texts"},
                    ],
                },
                "input_schema_json": {"target_note": {"type": "string", "title": "核验说明", "default": "核验设备运行状态"}},
                "output_schema_json": {"extracted": {"type": "object", "title": "采集结果"}},
                "verification_policy_json": {"mode": "auto", "require_evidence_screenshot": False},
                "visibility": "public",
                "royalty_bps": 500,
            },
        ]
        for spec in builtin_blueprints:
            existing = (
                await session.execute(select(TaskBlueprint).where(TaskBlueprint.code == spec["code"]))
            ).scalar_one_or_none()
            if existing is None:
                session.add(TaskBlueprint(tenant_id=tenant.id, creator_user_id=sys_user.id, **spec))
        await session.commit()
    logger.info("Production built-in TouchLink catalog seeded cleanly.")


if __name__ == "__main__":
    import asyncio
    import sys

    if "--prod-catalog" in sys.argv:
        async def _run() -> None:
            db = DatabaseManager(settings.database_url)
            try:
                await bootstrap_production_catalog(db)
            finally:
                await db.close()

        asyncio.run(_run())
