from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    app_env: str = "dev"
    admin_api_key: str = "dev-admin-key"

    database_url: str = "sqlite+aiosqlite:///./agent_server.db"
    redis_url: str = ""

    heartbeat_timeout_sec: int = 45
    rpc_timeout_sec: int = 35
    lease_ttl_sec: int = 60
    scheduler_poll_sec: float = 1.0
    cron_poll_sec: float = 5.0

    llm_provider: str = "openai_compat"  # openai_compat | gemini
    llm_base_url: str = "https://open.bigmodel.cn/api/coding/paas/v4"
    llm_api_key: str = ""
    llm_model: str = "glm-5.3-flash"
    vlm_model: str = ""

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


settings = Settings()
