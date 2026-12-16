from __future__ import annotations

import uuid
from datetime import datetime, timezone
from typing import Any

from sqlalchemy import (
    Boolean,
    DateTime,
    ForeignKey,
    Integer,
    JSON,
    String,
    Text,
    UniqueConstraint,
)
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column


def utcnow() -> datetime:
    return datetime.now(timezone.utc)


def new_id(prefix: str = "") -> str:
    raw = uuid.uuid4().hex
    return f"{prefix}_{raw[:16]}" if prefix else raw


class Base(DeclarativeBase):
    pass


class Tenant(Base):
    __tablename__ = "tenants"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("ten"))
    code: Mapped[str] = mapped_column(String(64), unique=True, index=True)
    name: Mapped[str] = mapped_column(String(128))
    api_key_hash: Mapped[str] = mapped_column(String(128), unique=True, index=True)
    webhook_secret: Mapped[str] = mapped_column(String(128))
    default_callback_url: Mapped[str] = mapped_column(String(512), default="")
    default_email_to: Mapped[str] = mapped_column(String(256), default="")
    max_concurrency: Mapped[int] = mapped_column(Integer, default=3)
    status: Mapped[str] = mapped_column(String(24), default="active")
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class AppGroup(Base):
    __tablename__ = "app_groups"
    __table_args__ = (UniqueConstraint("tenant_id", "code", name="uq_tenant_appgroup_code"),)

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("grp"))
    tenant_id: Mapped[str] = mapped_column(String(36), ForeignKey("tenants.id"), index=True)
    code: Mapped[str] = mapped_column(String(64), index=True)
    name: Mapped[str] = mapped_column(String(128))
    target_packages: Mapped[list[str]] = mapped_column(JSON, default=list)
    required_capabilities: Mapped[list[str]] = mapped_column(JSON, default=lambda: ["intent", "a11y"])
    policy_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    handler_type: Mapped[str] = mapped_column(String(64), default="rule_fsm")
    handler_config_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    default_max_steps: Mapped[int] = mapped_column(Integer, default=12)
    step_timeout_ms: Mapped[int] = mapped_column(Integer, default=30000)
    enabled: Mapped[bool] = mapped_column(Boolean, default=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class Device(Base):
    __tablename__ = "devices"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    tenant_id: Mapped[str | None] = mapped_column(String(36), ForeignKey("tenants.id"), nullable=True, index=True)
    pool_name: Mapped[str] = mapped_column(String(64), default="standard", index=True)
    token_hash: Mapped[str] = mapped_column(String(128), index=True)
    model_name: Mapped[str] = mapped_column(String(128), default="")
    android_api: Mapped[int] = mapped_column(Integer, default=0)
    screen_w: Mapped[int] = mapped_column(Integer, default=1080)
    screen_h: Mapped[int] = mapped_column(Integer, default=2400)
    capabilities: Mapped[list[str]] = mapped_column(JSON, default=list)
    installed_packages: Mapped[list[str]] = mapped_column(JSON, default=list)
    supported_app_groups: Mapped[list[str]] = mapped_column(JSON, default=list)
    status: Mapped[str] = mapped_column(String(24), default="offline", index=True)
    foreground_pkg: Mapped[str] = mapped_column(String(128), default="")
    phone_battery: Mapped[int] = mapped_column(Integer, default=-1)
    esp32_battery: Mapped[int] = mapped_column(Integer, default=-1)
    esp32_ready: Mapped[bool] = mapped_column(Boolean, default=False)
    esp32_touch_ready: Mapped[bool] = mapped_column(Boolean, default=False)
    last_heartbeat_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class DigestBatch(Base):
    __tablename__ = "digest_batches"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("dig"))
    tenant_id: Mapped[str] = mapped_column(String(36), ForeignKey("tenants.id"), index=True)
    scheduled_job_id: Mapped[str | None] = mapped_column(String(36), nullable=True, index=True)
    status: Mapped[str] = mapped_column(String(32), default="running")  # running|emailed|no_new_messages|failed
    app_group_codes: Mapped[list[str]] = mapped_column(JSON, default=list)
    email_to: Mapped[str] = mapped_column(String(256), default="")
    email_subject_prefix: Mapped[str] = mapped_column(String(128), default="[手机消息巡检]")
    use_llm_summary: Mapped[bool] = mapped_column(Boolean, default=True)
    new_message_count: Mapped[int] = mapped_column(Integer, default=0)
    summary_text: Mapped[str] = mapped_column(Text, default="")
    email_subject: Mapped[str] = mapped_column(String(256), default="")
    email_delivery_status: Mapped[str] = mapped_column(String(64), default="pending")
    outbox_path: Mapped[str] = mapped_column(String(512), default="")
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    finished_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)


class Task(Base):
    __tablename__ = "tasks"
    __table_args__ = (UniqueConstraint("tenant_id", "external_ref_id", name="uq_tenant_task_extref"),)

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("tsk"))
    tenant_id: Mapped[str] = mapped_column(String(36), ForeignKey("tenants.id"), index=True)
    app_group_id: Mapped[str] = mapped_column(String(36), ForeignKey("app_groups.id"), index=True)
    digest_batch_id: Mapped[str | None] = mapped_column(String(36), ForeignKey("digest_batches.id"), nullable=True, index=True)
    external_ref_id: Mapped[str | None] = mapped_column(String(128), nullable=True)
    assigned_device_id: Mapped[str | None] = mapped_column(String(64), ForeignKey("devices.id"), nullable=True, index=True)
    priority: Mapped[int] = mapped_column(Integer, default=5, index=True)
    status: Mapped[str] = mapped_column(String(32), default="queued", index=True)
    input_payload: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    context_state: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    output_result: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    callback_url: Mapped[str] = mapped_column(String(512), default="")
    step_count: Mapped[int] = mapped_column(Integer, default=0)
    max_steps: Mapped[int] = mapped_column(Integer, default=12)
    error_code: Mapped[str] = mapped_column(String(64), default="")
    error_message: Mapped[str] = mapped_column(Text, default="")
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    started_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    finished_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)


class TaskStep(Base):
    __tablename__ = "task_steps"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("stp"))
    task_id: Mapped[str] = mapped_column(String(36), ForeignKey("tasks.id"), index=True)
    step_no: Mapped[int] = mapped_column(Integer)
    rpc_method: Mapped[str] = mapped_column(String(64))
    request_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    executor_requested: Mapped[str] = mapped_column(String(32), default="auto")
    executor_actual: Mapped[str] = mapped_column(String(32), default="")
    fallback_reason: Mapped[str] = mapped_column(String(64), default="")
    status: Mapped[str] = mapped_column(String(24), default="ok")
    latency_ms: Mapped[int] = mapped_column(Integer, default=0)
    observation_summary: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    screenshot_ref: Mapped[str] = mapped_column(String(256), default="")
    analysis_decision: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class ScheduledJob(Base):
    __tablename__ = "scheduled_jobs"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("job"))
    tenant_id: Mapped[str] = mapped_column(String(36), ForeignKey("tenants.id"), index=True)
    name: Mapped[str] = mapped_column(String(128))
    app_group_codes: Mapped[list[str]] = mapped_column(JSON, default=lambda: ["wechat_msg_check", "douyin_msg_check"])
    interval_seconds: Mapped[int] = mapped_column(Integer, default=600)
    email_to: Mapped[str] = mapped_column(String(256), default="")
    email_subject_prefix: Mapped[str] = mapped_column(String(128), default="[微信/抖音新消息]")
    use_llm_summary: Mapped[bool] = mapped_column(Boolean, default=True)
    input_payload: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    enabled: Mapped[bool] = mapped_column(Boolean, default=True, index=True)
    last_run_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    next_run_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True, index=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class ObservedMessage(Base):
    __tablename__ = "observed_messages"
    __table_args__ = (
        UniqueConstraint("tenant_id", "app_group_code", "fingerprint", name="uq_tenant_msg_fingerprint"),
    )

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("msg"))
    tenant_id: Mapped[str] = mapped_column(String(36), ForeignKey("tenants.id"), index=True)
    app_group_code: Mapped[str] = mapped_column(String(64), index=True)
    platform: Mapped[str] = mapped_column(String(32))  # wechat | douyin | other
    conversation: Mapped[str] = mapped_column(String(256))
    sender: Mapped[str] = mapped_column(String(256), default="")
    content: Mapped[str] = mapped_column(Text)
    unread_count: Mapped[int] = mapped_column(Integer, default=1)
    msg_time_label: Mapped[str] = mapped_column(String(64), default="")
    fingerprint: Mapped[str] = mapped_column(String(64), index=True)
    first_seen_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    reported_in_digest_id: Mapped[str | None] = mapped_column(String(36), nullable=True, index=True)


class AppSkill(Base):
    """Reusable per-App or global operational tips & pitfalls injected into AgenticMobileHandler."""

    __tablename__ = "app_skills"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("skl"))
    tenant_id: Mapped[str | None] = mapped_column(String(36), ForeignKey("tenants.id"), nullable=True, index=True)
    app_package: Mapped[str] = mapped_column(String(128), default="*", index=True)  # "*" = global tip
    title: Mapped[str] = mapped_column(String(128))
    tip_content: Mapped[str] = mapped_column(Text)
    priority: Mapped[int] = mapped_column(Integer, default=5)
    enabled: Mapped[bool] = mapped_column(Boolean, default=True, index=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
