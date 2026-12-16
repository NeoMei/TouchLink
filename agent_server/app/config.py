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

    allow_private_webhooks: bool | None = None  # defaults: True in dev, False in prod

    llm_provider: str = "openai_compat"  # openai_compat | gemini
    llm_base_url: str = "https://api.deepseek.com"
    llm_api_key: str = ""
    llm_model: str = "deepseek-flash"  # DeepSeek-V4.1-Flash (1214), multimodal text+vision
    vlm_model: str = "deepseek-flash"
    llm_reasoning_effort: str = "low"  # low | high | max | "" (empty = provider default)
    llm_timeout_sec: float = 40.0
    llm_max_retries: int = 3
    llm_max_concurrency: int = 8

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
        if not self.admin_api_key or self.admin_api_key == "dev-admin-key" or len(self.admin_api_key) < 16:
            raise RuntimeError("APP_ENV=prod requires a strong ADMIN_API_KEY (>= 16 chars, not dev-admin-key)")
        if self.bootstrap_demo_data:
            raise RuntimeError("APP_ENV=prod must set BOOTSTRAP_DEMO_DATA=false")


settings = Settings()
