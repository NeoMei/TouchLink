from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    app_env: str = "dev"  # dev | staging | prod
    admin_api_key: str = "dev-admin-key"

    database_url: str = "sqlite+aiosqlite:///./agent_server.db"
    redis_url: str = ""

    heartbeat_timeout_sec: int = 45
    heartbeat_db_flush_sec: float = 60.0
    ws_handshake_timeout_sec: float = 10.0
    ws_send_timeout_sec: float = 10.0
    ws_max_frame_bytes: int = 8 * 1024 * 1024
    disconnect_grace_sec: float = 20.0

    rpc_timeout_sec: int = 35
    lease_ttl_sec: int = 60
    scheduler_poll_sec: float = 1.0
    cron_poll_sec: float = 5.0
    superbots_login_verification: bool = False
    superbots_owner_confirmation: bool = False
    wechat_cs_patrol_tick_sec: float = 5.0
    wechat_cs_disable_esp32_pinyin: bool = False  # Route verified WeChat sends directly via controlled_a11y_ime
    wechat_cs_sticky_operator_relay: bool = False  # Route verified manager bare-text replies when holding exactly 1 active takeover
    superbots_owner_events: bool = False
    superbots_cutover_enabled: bool = False
    superbots_cutover_secret: str = ""
    superbots_cutover_auto_subscriptions: list[str] = []
    superbots_dispatch_enabled: bool = False
    superbots_dispatch_secret: str = ""
    superbots_handoff_enabled: bool = False
    superbots_handoff_notices: bool = False
    superbots_manager_replies: bool = False
    superbots_task_enabled: bool = False
    superbots_task_secret: str = ""
    superbots_task_issuer_secret: str = ""
    superbots_task_sources_file: str = ""
    superbots_task_submit_actions: list[str] = []
    public_base_url: str = ""  # Optional public origin override (e.g. https://touchlink.quukk.com)

    allow_private_webhooks: bool | None = None  # defaults: True in dev, False in prod

    llm_provider: str = "openai_compat"  # openai_compat | gemini
    llm_base_url: str = "https://api.deepseek.com"
    llm_api_key: str = ""
    llm_model: str = "deepseek-flash"  # DeepSeek-V4.1-Flash (1214), multimodal text+vision
    vlm_model: str = "deepseek-flash"
    # Optional role-based routing (falls back to vlm_model / llm_model when empty).
    # Benchmarked optimal lineup on UniHub/LLMRouter:
    #   fast     = deepseek-flash (thinking disabled, ~1.2-1.9s, ~¥0.55/100 steps)
    #   planner  = doubao-seed-2-2-turbo-261215 (reasoning_effort=none, 8/8, ~2.3s serial, 1.0px)
    #   grounder = doubao-seed-2-2-turbo-261215 (or gui-plus-2026-02-26 for pure-coord grounding)
    #   fallback = qwen4-max,deepseek-flash,doubao-seed-2-1-lite-260915
    llm_fast_model: str = ""
    llm_planner_model: str = ""
    llm_grounder_model: str = ""
    llm_fallback_models: str = ""  # Comma-separated fallback IDs on 403/404 model_not_allowed
    llm_fast_disable_thinking: bool = True  # Disable thinking on fast-tier calls (deepseek-flash / glm-5.*-flash)
    llm_model_denial_ttl_sec: float = 300.0
    llm_reasoning_effort: str = "low"  # low | high | max | none | "" (empty = provider default)
    llm_max_tokens: int = 2048  # Avoid gateway 256-token default truncation on Ark/Doubao models
    llm_timeout_sec: float = 40.0
    llm_max_retries: int = 3
    llm_max_concurrency: int = 8

    # Optional Live Voice WebRTC signaling proxy (keeps Live/OpenAI API keys off ESP32 firmware)
    voice_live_base_url: str = "https://api.openai.com"
    voice_live_api_key: str = ""
    voice_live_model: str = "gpt-live-1.2"
    voice_live_responses_model: str = "gpt-6-luna"
    voice_live_service_tier: str = "priority"
    voice_live_timeout_sec: float = 15.0

    smtp_host: str = ""
    smtp_port: int = 465
    smtp_use_tls: bool = True
    smtp_starttls: bool = False
    smtp_username: str = ""
    smtp_password: str = ""
    smtp_from_email: str = ""
    email_dry_run: bool = True
    outbox_dir: str = "./outbox"

    bootstrap_demo_data: bool = True
    default_email_to: str = "you@example.com"

    # AgentWiki cloud knowledge capture sink (decoupled from local Obsidian filesystem)
    agentwiki_api_url: str = "https://agentwiki.quukk.com/api"
    agentwiki_api_key: str = ""
    agentwiki_default_space_id: str = ""

    monitor_app_secret: str = ""
    monitor_installation_salt: str = ""
    monitor_feature_write_key: str = ""
    monitor_app_usage: bool = False

    # UniHub unified user identity & recharge integration
    unihub_origin: str = ""  # e.g. https://unihub.example.com or http://127.0.0.1:14000
    unihub_app_id: str = ""  # Registered TouchLink App UUID in UniHub
    unihub_client_secret: str = ""  # Server-side only secret for /api/apps/login/exchange
    unihub_web_callback_url: str = "http://127.0.0.1:8000/api/v1/auth/unihub/callback"
    unihub_billing_return_url: str = "http://127.0.0.1:8000/console/wallet"
    unihub_bounty_sku_prefix: str = "touchlink_bounty"

    # Session JWT & platform storage (when jwt_secret is empty, derives cleanly from admin_api_key)
    jwt_secret: str = ""
    jwt_expire_hours: int = 72
    platform_fee_bps: int = 500  # 5% platform fee on paid public bounties
    evidence_dir: str = "./data/evidence"
    console_dist_dir: str = "../web_console/dist"
    site_dist_dir: str = "../site"

    # Official Android APK hosting (defaults to latest APK inside site/downloads/touchlink-latest.apk)
    android_apk_filename: str = "touchlink-latest.apk"
    android_apk_download_url: str = ""  # Optional external CDN/OSS URL override
    android_apk_store_url: str = ""  # Optional WeChat-friendly store URL (e.g. 应用宝)
    android_app_version: str = "0.6.21"
    android_app_sha256_cert_fingerprints: str = ""  # Comma-separated SHA-256 fingerprints for Android App Links

    @property
    def unihub_enabled(self) -> bool:
        return bool(self.unihub_origin.strip() and self.unihub_app_id.strip())

    @property
    def effective_jwt_secret(self) -> str:
        if self.jwt_secret.strip():
            return self.jwt_secret.strip()
        import hashlib

        return hashlib.sha256(f"touchlink-jwt:{self.admin_api_key}".encode("utf-8")).hexdigest()

    @property
    def is_prod(self) -> bool:
        return self.app_env.strip().lower() == "prod"

    @property
    def effective_allow_private_webhooks(self) -> bool:
        if self.allow_private_webhooks is not None:
            return self.allow_private_webhooks
        return not self.is_prod

    def validate_runtime_config(self) -> None:
        """Fail fast on insecure defaults when APP_ENV=prod."""
        if not self.is_prod:
            return
        if (self.unihub_origin.strip().rstrip("/").lower() == "https://unihub.quukk.com"
                and self.unihub_app_id.strip() != "d68c0fb2-2465-4d8d-bb69-8db65d921602"):
            raise RuntimeError("TouchLink requires its own registered UNIHUB_APP_ID")
        if not self.admin_api_key or self.admin_api_key == "dev-admin-key" or len(self.admin_api_key) < 16:
            raise RuntimeError("APP_ENV=prod requires a strong ADMIN_API_KEY (>= 16 chars, not dev-admin-key)")
        if self.bootstrap_demo_data:
            raise RuntimeError("APP_ENV=prod must set BOOTSTRAP_DEMO_DATA=false")
        if self.jwt_secret.strip() and len(self.jwt_secret.strip()) < 16:
            raise RuntimeError("APP_ENV=prod custom JWT_SECRET must be >= 16 chars")


settings = Settings()
