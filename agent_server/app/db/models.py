from __future__ import annotations

import uuid
from datetime import datetime, timezone
from typing import Any

from sqlalchemy import (
    BigInteger,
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


class PendingPhone(Base):
    """Short-lived installation receipt. Not a Device; never eligible for WS, jobs or leases."""
    __tablename__ = "pending_phones"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    expires_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), index=True)


class Device(Base):
    __tablename__ = "devices"

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    tenant_id: Mapped[str | None] = mapped_column(String(36), ForeignKey("tenants.id"), nullable=True, index=True)
    pool_name: Mapped[str] = mapped_column(String(64), default="standard", index=True)
    device_type: Mapped[str] = mapped_column(String(24), default="", index=True)  # phone | esp32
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
    owner_user_id: Mapped[str | None] = mapped_column(String(36), nullable=True, index=True)
    trust_tier: Mapped[str] = mapped_column(String(32), default="standard")  # standard | hardware_verified
    auto_accept_bounties: Mapped[bool] = mapped_column(Boolean, default=False)
    last_heartbeat_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


def infer_device_type(
    device_type: str = "",
    *,
    model_name: str = "",
    android_api: int = 0,
    capabilities: list[str] | None = None,
    pool_name: str = "",
    device_id: str = "",
) -> str:
    raw = (device_type or "").strip().lower()
    if raw in ("esp32", "esp", "hardware", "standalone_hw"):
        return "esp32"
    if raw in ("phone", "android", "mobile"):
        return "phone"

    caps = set(capabilities or [])
    if "standalone_hw" in caps:
        return "esp32"
    if android_api > 0 or "a11y" in caps or "screencap" in caps:
        return "phone"
    model_l = (model_name or "").lower()
    id_l = (device_id or "").lower()
    if "esp32" in model_l or "esp32" in id_l or "esp-" in id_l or "esp_" in id_l:
        return "esp32"
    if pool_name == "clean_hw" and android_api == 0:
        return "esp32"
    return "phone"


def resolve_device_type(device: Device) -> str:
    return infer_device_type(
        getattr(device, "device_type", "") or "",
        model_name=device.model_name or "",
        android_api=int(device.android_api or 0),
        capabilities=device.capabilities or [],
        pool_name=device.pool_name or "",
        device_id=device.id or "",
    )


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
    bounty_id: Mapped[str | None] = mapped_column(String(36), nullable=True, index=True)
    blueprint_id: Mapped[str | None] = mapped_column(String(36), nullable=True, index=True)
    worker_user_id: Mapped[str | None] = mapped_column(String(36), nullable=True, index=True)
    claim_expires_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    attestation_hash: Mapped[str] = mapped_column(String(128), default="")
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


class User(Base):
    """Unified TouchLink user mapped to UniHub identity (or local dev demo account)."""

    __tablename__ = "users"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("usr"))
    unihub_user_id: Mapped[str | None] = mapped_column(String(128), unique=True, nullable=True, index=True)
    unihub_account_id: Mapped[str] = mapped_column(String(128), default="")
    unihub_access_tier: Mapped[str] = mapped_column(String(32), default="paid")  # paid | free
    username: Mapped[str] = mapped_column(String(64), unique=True, index=True)
    display_name: Mapped[str] = mapped_column(String(128), default="")
    email: Mapped[str] = mapped_column(String(256), default="")
    phone: Mapped[str] = mapped_column(String(64), default="")
    role: Mapped[str] = mapped_column(String(24), default="user")  # user | tenant_ops | admin
    tenant_id: Mapped[str | None] = mapped_column(String(36), ForeignKey("tenants.id"), nullable=True, index=True)
    reputation_score: Mapped[int] = mapped_column(Integer, default=100)
    status: Mapped[str] = mapped_column(String(24), default="active")
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class Wallet(Base):
    """Per-user escrow & reward wallet backed by UniHub recharge sync and double-entry ledger."""

    __tablename__ = "wallets"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("wlt"))
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), unique=True, index=True)
    currency: Mapped[str] = mapped_column(String(8), default="CNY")
    available_cents: Mapped[int] = mapped_column(Integer, default=0)
    frozen_escrow_cents: Mapped[int] = mapped_column(Integer, default=0)
    pending_claim_cents: Mapped[int] = mapped_column(Integer, default=0)
    total_earned_cents: Mapped[int] = mapped_column(Integer, default=0)
    total_spent_cents: Mapped[int] = mapped_column(Integer, default=0)
    token_credits: Mapped[int] = mapped_column(Integer, default=0)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class LedgerEntry(Base):
    """Immutable idempotent ledger record for all wallet balance transitions."""

    __tablename__ = "ledger_entries"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("ldg"))
    idempotency_key: Mapped[str] = mapped_column(String(160), unique=True, index=True)
    wallet_id: Mapped[str] = mapped_column(String(36), ForeignKey("wallets.id"), index=True)
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    entry_type: Mapped[str] = mapped_column(String(32), index=True)
    # unihub_sync | dev_topup | escrow_freeze | escrow_refund | reward_grant | reward_claim | royalty_earn | platform_fee | withdraw
    amount_cents: Mapped[int] = mapped_column(Integer)
    balance_bucket: Mapped[str] = mapped_column(String(32), default="available")
    # available | frozen_escrow | pending_claim
    ref_type: Mapped[str] = mapped_column(String(32), default="")
    ref_id: Mapped[str] = mapped_column(String(128), default="", index=True)
    memo: Mapped[str] = mapped_column(Text, default="")
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class TaskBlueprint(Base):
    """Reusable task recipe: built-in handler, App-recorded DSL, uploaded JSON DSL, or agentic prompt."""

    __tablename__ = "task_blueprints"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("bp"))
    tenant_id: Mapped[str | None] = mapped_column(String(36), ForeignKey("tenants.id"), nullable=True, index=True)
    creator_user_id: Mapped[str | None] = mapped_column(String(36), ForeignKey("users.id"), nullable=True, index=True)
    code: Mapped[str] = mapped_column(String(96), unique=True, index=True)
    name: Mapped[str] = mapped_column(String(160))
    description: Mapped[str] = mapped_column(Text, default="")
    category: Mapped[str] = mapped_column(String(48), default="general", index=True)
    version: Mapped[int] = mapped_column(Integer, default=1)
    source_type: Mapped[str] = mapped_column(String(32), default="uploaded_dsl", index=True)
    # builtin_handler | recorded_dsl | uploaded_dsl | agentic_prompt
    app_group_code: Mapped[str] = mapped_column(String(64), default="")
    target_packages: Mapped[list[str]] = mapped_column(JSON, default=list)
    required_capabilities: Mapped[list[str]] = mapped_column(JSON, default=lambda: ["intent", "a11y"])
    policy_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    dsl_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    input_schema_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    output_schema_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    verification_policy_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    visibility: Mapped[str] = mapped_column(String(24), default="private", index=True)  # private | tenant | public
    royalty_bps: Mapped[int] = mapped_column(Integer, default=0)  # Creator share in bps (500 = 5%)
    review_status: Mapped[str] = mapped_column(String(24), default="approved", index=True)
    run_count: Mapped[int] = mapped_column(Integer, default=0)
    success_count: Mapped[int] = mapped_column(Integer, default=0)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class StoreOrder(Base):
    """TouchLink-native storefront order (bounty fund, AI token pack, or ESP32-S3 hardware) backed by UniHub payment."""

    __tablename__ = "store_orders"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("ord"))
    order_no: Mapped[str] = mapped_column(String(48), unique=True, index=True)
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    category: Mapped[str] = mapped_column(String(24), index=True)  # bounty_fund | ai_token | hardware
    sku_id: Mapped[str] = mapped_column(String(64), index=True)
    title: Mapped[str] = mapped_column(String(160))
    quantity: Mapped[int] = mapped_column(Integer, default=1)
    unit_price_cents: Mapped[int] = mapped_column(Integer)
    total_cents: Mapped[int] = mapped_column(Integer)
    provider: Mapped[str] = mapped_column(String(24), default="wechat")  # wechat | alipay
    unihub_topup_id: Mapped[str] = mapped_column(String(128), default="", index=True)
    code_url: Mapped[str] = mapped_column(Text, default="")
    status: Mapped[str] = mapped_column(String(24), default="pending_pay", index=True)
    # pending_pay | paid | cancelled | expired
    fulfillment_status: Mapped[str] = mapped_column(String(32), default="pending")
    # pending | credited | preparing_shipment | shipped
    grant_tokens: Mapped[int] = mapped_column(Integer, default=0)
    grant_bounty_cents: Mapped[int] = mapped_column(Integer, default=0)
    shipping_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    meta_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    paid_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class TaskBounty(Base):
    """Published task order / crowdsourced bounty listing bound to a TaskBlueprint."""

    __tablename__ = "task_bounties"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("bnt"))
    blueprint_id: Mapped[str] = mapped_column(String(36), ForeignKey("task_blueprints.id"), index=True)
    blueprint_version: Mapped[int] = mapped_column(Integer, default=1)
    tenant_id: Mapped[str | None] = mapped_column(String(36), ForeignKey("tenants.id"), nullable=True, index=True)
    publisher_user_id: Mapped[str | None] = mapped_column(String(36), ForeignKey("users.id"), nullable=True, index=True)
    title: Mapped[str] = mapped_column(String(200))
    description: Mapped[str] = mapped_column(Text, default="")
    category: Mapped[str] = mapped_column(String(48), default="general", index=True)
    visibility: Mapped[str] = mapped_column(String(24), default="private", index=True)  # private | tenant | public
    dispatch_mode: Mapped[str] = mapped_column(String(32), default="pull_marketplace")  # push_managed | pull_marketplace
    input_payload: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    required_capabilities: Mapped[list[str]] = mapped_column(JSON, default=lambda: ["intent", "a11y"])
    required_packages: Mapped[list[str]] = mapped_column(JSON, default=list)
    min_reputation: Mapped[int] = mapped_column(Integer, default=0)
    quota_total: Mapped[int] = mapped_column(Integer, default=1)
    quota_claimed: Mapped[int] = mapped_column(Integer, default=0)
    quota_completed: Mapped[int] = mapped_column(Integer, default=0)
    reward_cents: Mapped[int] = mapped_column(Integer, default=0)
    hw_bonus_cents: Mapped[int] = mapped_column(Integer, default=0)
    fee_cents_per_unit: Mapped[int] = mapped_column(Integer, default=0)
    royalty_cents_per_unit: Mapped[int] = mapped_column(Integer, default=0)
    escrow_total_cents: Mapped[int] = mapped_column(Integer, default=0)
    escrow_remaining_cents: Mapped[int] = mapped_column(Integer, default=0)
    claim_ttl_seconds: Mapped[int] = mapped_column(Integer, default=900)
    verify_mode: Mapped[str] = mapped_column(String(24), default="auto")  # auto | vlm_assisted | manual
    auto_approve_hours: Mapped[int] = mapped_column(Integer, default=24)
    status: Mapped[str] = mapped_column(String(24), default="published", index=True)
    # draft | pending_review | published | paused | completed | expired | cancelled
    expires_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    published_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)


class TaskSubmission(Base):
    """Structured task feedback, attestation evidence, review decision & reward status."""

    __tablename__ = "task_submissions"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("sub"))
    task_id: Mapped[str] = mapped_column(String(36), ForeignKey("tasks.id"), unique=True, index=True)
    bounty_id: Mapped[str] = mapped_column(String(36), ForeignKey("task_bounties.id"), index=True)
    worker_user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    result_payload: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    worker_note: Mapped[str] = mapped_column(Text, default="")
    evidence_summary_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    auto_verify_score: Mapped[int] = mapped_column(Integer, default=0)
    auto_verify_detail: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    review_status: Mapped[str] = mapped_column(String(24), default="pending", index=True)
    # pending | approved | rejected | disputed
    reviewer_user_id: Mapped[str | None] = mapped_column(String(36), ForeignKey("users.id"), nullable=True)
    review_comment: Mapped[str] = mapped_column(Text, default="")
    reviewed_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    reward_status: Mapped[str] = mapped_column(String(24), default="unearned", index=True)
    # unearned | claimable | claimed
    reward_amount_cents: Mapped[int] = mapped_column(Integer, default=0)
    reward_claimed_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    submitted_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class ServiceSubscription(Base):
    """Official TouchLink managed service subscription (e.g., WeChat Customer Service MCP + Managed Agent)."""

    __tablename__ = "service_subscriptions"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("svc"))
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    tenant_id: Mapped[str] = mapped_column(String(36), default="", index=True)
    service_code: Mapped[str] = mapped_column(String(48), default="wechat_cs", index=True)
    account_label: Mapped[str] = mapped_column(String(128), default="")
    channel_type: Mapped[str] = mapped_column(String(32), default="device_wechat")
    # device_wechat | wecom_kf (reserved boundary, not active)
    channel_config_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    plan_id: Mapped[str] = mapped_column(String(64), default="trial")
    # trial | tl_svc_wechat_cs_mcp | tl_svc_wechat_cs_managed | tl_svc_wechat_cs_pro_year
    mode: Mapped[str] = mapped_column(String(24), default="hybrid")
    # official_agent | external_mcp | hybrid
    status: Mapped[str] = mapped_column(String(24), default="active", index=True)
    # active | paused | expired
    expires_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)

    # Bound Android+ESP32 node & WeChat customer service account (reported by App or Console)
    bound_device_id: Mapped[str] = mapped_column(String(64), default="")
    wechat_account_name: Mapped[str] = mapped_column(String(128), default="")
    wechat_id: Mapped[str] = mapped_column(String(128), default="")
    wechat_clone_slot: Mapped[str] = mapped_column(String(24), default="primary")  # primary | clone
    binding_version: Mapped[int] = mapped_column(Integer, default=1)

    # Dedicated MCP server token for external Agent integration (/mcp/wechat-cs)
    mcp_token_hash: Mapped[str] = mapped_column(String(128), default="", index=True)
    mcp_token_prefix: Mapped[str] = mapped_column(String(32), default="")

    # Single-agent exclusive slot binding & runtime telemetry (1 subscription = max 1 active external Agent)
    active_agent_session_id: Mapped[str] = mapped_column(String(64), default="")
    active_agent_name: Mapped[str] = mapped_column(String(128), default="")
    active_agent_version: Mapped[str] = mapped_column(String(64), default="")
    active_agent_fingerprint: Mapped[str] = mapped_column(String(256), default="")
    active_agent_ip: Mapped[str] = mapped_column(String(64), default="")
    active_agent_connected_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    active_agent_last_seen_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    active_agent_last_method: Mapped[str] = mapped_column(String(64), default="")
    active_agent_last_tool: Mapped[str] = mapped_column(String(64), default="")
    active_agent_last_status: Mapped[str] = mapped_column(String(24), default="idle")
    active_agent_last_error: Mapped[str] = mapped_column(Text, default="")
    active_agent_call_count: Mapped[int] = mapped_column(Integer, default=0)

    # Persistent cursor & notification / reconnect tracking
    event_seq: Mapped[int] = mapped_column(Integer, default=0)
    consumer_cursor_seq: Mapped[int] = mapped_column(Integer, default=0)
    reconcile_generation: Mapped[str] = mapped_column(String(32), default="")

    def require_unread_reconcile(self) -> None:
        from sqlalchemy.orm.attributes import flag_modified

        self.reconcile_generation = uuid.uuid4().hex
        self.needs_unread_reconcile = True
        # Persist True even when this transaction read True before a concurrent clean.
        flag_modified(self, "needs_unread_reconcile")

    needs_unread_reconcile: Mapped[bool] = mapped_column(Boolean, default=False)
    last_notification_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    last_device_disconnect_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    last_device_reconnect_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    external_reply_only: Mapped[bool] = mapped_column(Boolean, default=False)

    # Official Managed Agent configuration
    agent_persona: Mapped[str] = mapped_column(
        Text,
        default="你是专业、友善、简洁的微信官方客服助理。优先按话术规则准确回答客户关于产品功能、价格、发货与售后问题；遇到退款、投诉或超出权限的问题礼貌引导转人工，绝不编造承诺。",
    )
    greeting_text: Mapped[str] = mapped_column(
        Text,
        default="您好！我是微信智能客服助理，请问有什么可以帮您？",
    )
    escalation_keywords: Mapped[list[str]] = mapped_column(
        JSON,
        default=lambda: ["投诉", "退款", "人工", "律师", "假货", "开发票"],
    )
    poll_interval_sec: Mapped[int] = mapped_column(Integer, default=30)
    auto_reply_enabled: Mapped[bool] = mapped_column(Boolean, default=False)
    working_hours_json: Mapped[dict[str, Any]] = mapped_column(
        JSON,
        default=lambda: {"enabled": False, "start": "09:00", "end": "21:00", "off_hours_reply": "您好，当前为非工作时间，我们已记录您的问题，工作时间第一时间为您处理。"},
    )
    group_cs_json: Mapped[dict[str, Any]] = mapped_column(
        JSON,
        default=lambda: {"enabled": False, "whitelist_groups": [], "reply_on_mention_only": True, "bot_mention_names": []},
    )
    escalation_notify_webhook: Mapped[str] = mapped_column(String(512), default="")
    escalation_notify_email: Mapped[str] = mapped_column(String(256), default="")
    last_patrol_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    recent_agent_events_json: Mapped[list[dict[str, Any]]] = mapped_column(JSON, default=list)
    stats_json: Mapped[dict[str, Any]] = mapped_column(
        JSON,
        default=lambda: {"replies_sent": 0, "rules_matched": 0, "escalations": 0, "mcp_calls": 0},
    )
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class WeChatCsCustomer(Base):
    """Per-customer state for WeChat CS: human takeover muting, tags, and duplicate-reply protection."""

    __tablename__ = "wechat_cs_customers"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("csc"))
    subscription_id: Mapped[str] = mapped_column(String(36), ForeignKey("service_subscriptions.id"), index=True)
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    customer_name: Mapped[str] = mapped_column(String(128), index=True)
    customer_key: Mapped[str] = mapped_column(String(128), default="", index=True)
    stable_contact_id: Mapped[str] = mapped_column(String(128), default="", index=True)
    stable_contact_verified: Mapped[bool] = mapped_column(Boolean, default=False)
    stable_contact_binding_version: Mapped[int] = mapped_column(Integer, default=0)
    is_group: Mapped[bool] = mapped_column(Boolean, default=False)
    tags_json: Mapped[list[str]] = mapped_column(JSON, default=list)
    human_takeover: Mapped[bool] = mapped_column(Boolean, default=False, index=True)
    takeover_reason: Mapped[str] = mapped_column(Text, default="")
    takeover_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    takeover_version: Mapped[int] = mapped_column(Integer, default=0)
    assigned_owner: Mapped[str] = mapped_column(String(128), default="")
    last_inbound_seq: Mapped[int] = mapped_column(Integer, default=0)
    last_inbound_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    last_incoming_hash: Mapped[str] = mapped_column(String(64), default="")
    last_incoming_text: Mapped[str] = mapped_column(Text, default="")
    last_reply_text: Mapped[str] = mapped_column(Text, default="")
    last_message_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    message_count: Mapped[int] = mapped_column(Integer, default=0)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class ServiceScriptRule(Base):
    """User-configured customer reply scripts and reusable action rules for an official service subscription."""

    __tablename__ = "service_script_rules"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("rule"))
    subscription_id: Mapped[str] = mapped_column(String(36), ForeignKey("service_subscriptions.id"), index=True)
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    rule_type: Mapped[str] = mapped_column(String(24), default="faq_script", index=True)
    # faq_script | action_rule | quick_reply
    name: Mapped[str] = mapped_column(String(160))
    trigger_keywords: Mapped[list[str]] = mapped_column(JSON, default=list)
    match_mode: Mapped[str] = mapped_column(String(24), default="any_keyword")
    # any_keyword | all_keywords | intent_llm
    reply_template: Mapped[str] = mapped_column(Text, default="")
    action_type: Mapped[str] = mapped_column(String(32), default="reply_text")
    # reply_text | forward_to_group | escalate_human | run_blueprint | tag_customer
    action_params_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    priority: Mapped[int] = mapped_column(Integer, default=10)
    enabled: Mapped[bool] = mapped_column(Boolean, default=True, index=True)
    hit_count: Mapped[int] = mapped_column(Integer, default=0)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class WeChatCsEventLog(Base):
    """Audit log of customer service receptions, rule hits, escalations, and external MCP tool calls."""

    __tablename__ = "wechat_cs_event_logs"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("cslog"))
    subscription_id: Mapped[str] = mapped_column(String(36), ForeignKey("service_subscriptions.id"), index=True)
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    device_id: Mapped[str] = mapped_column(String(64), default="")
    actor: Mapped[str] = mapped_column(String(24), default="official_agent")  # official_agent | external_mcp | simulator | human_operator | system
    customer_name: Mapped[str] = mapped_column(String(128), default="")
    incoming_text: Mapped[str] = mapped_column(Text, default="")
    reply_text: Mapped[str] = mapped_column(Text, default="")
    matched_rule_name: Mapped[str] = mapped_column(String(160), default="")
    action_taken: Mapped[str] = mapped_column(String(64), default="reply_text")
    action_detail: Mapped[str] = mapped_column(Text, default="")
    msg_type: Mapped[str] = mapped_column(String(24), default="text")
    is_group: Mapped[bool] = mapped_column(Boolean, default=False)
    status: Mapped[str] = mapped_column(String(32), default="replied")
    # replied | ui_displayed | accepted | escalated | mcp_executed | failed | send_unknown | skipped_takeover | skipped_duplicate | cancelled_stale | takeover_enabled | takeover_released | device_offline | device_online
    client_request_id: Mapped[str] = mapped_column(String(128), default="", index=True)
    outbound_id: Mapped[str] = mapped_column(String(36), default="", index=True)
    binding_version: Mapped[int] = mapped_column(Integer, default=1)
    redacted: Mapped[bool] = mapped_column(Boolean, default=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow, index=True)


class WeChatCsInboundEvent(Base):
    """Per-account persistent inbound & channel event stream with monotonic cursor and deduplication."""

    __tablename__ = "wechat_cs_inbound_events"
    __table_args__ = (
        UniqueConstraint("subscription_id", "seq", name="uq_wechat_cs_event_sub_seq"),
    )

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("wcev"))
    subscription_id: Mapped[str] = mapped_column(String(36), ForeignKey("service_subscriptions.id"), index=True)
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    tenant_id: Mapped[str] = mapped_column(String(36), default="", index=True)
    seq: Mapped[int] = mapped_column(Integer, index=True)
    event_type: Mapped[str] = mapped_column(String(40), index=True)
    # inbound_message | notification_hint | unread_detected | resync_required | device_offline | device_online | takeover_changed | binding_changed | outbound_status | escalation
    channel_type: Mapped[str] = mapped_column(String(32), default="device_wechat")
    device_id: Mapped[str] = mapped_column(String(64), default="")
    wechat_clone_slot: Mapped[str] = mapped_column(String(24), default="primary")
    binding_version: Mapped[int] = mapped_column(Integer, default=1)
    customer_id: Mapped[str] = mapped_column(String(36), default="")
    customer_name: Mapped[str] = mapped_column(String(128), default="", index=True)
    is_group: Mapped[bool] = mapped_column(Boolean, default=False)
    source_msg_id: Mapped[str] = mapped_column(String(128), default="")
    dedupe_key: Mapped[str] = mapped_column(String(160), default="", index=True)
    direction: Mapped[str] = mapped_column(String(16), default="inbound")  # inbound | outbound | system
    msg_type: Mapped[str] = mapped_column(String(24), default="text")
    content_text: Mapped[str] = mapped_column(Text, default="")
    raw_summary: Mapped[str] = mapped_column(Text, default="")
    needs_read_confirm: Mapped[bool] = mapped_column(Boolean, default=False)
    reconcile_warning: Mapped[str] = mapped_column(Text, default="")
    meta_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    occurred_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow, index=True)


class WeChatCsOutboundMessage(Base):
    """Idempotent outbound reply tracker with pre-send validation and post-send UI display verification."""

    __tablename__ = "wechat_cs_outbound_messages"
    __table_args__ = (
        UniqueConstraint("subscription_id", "client_request_id", name="uq_wechat_cs_outbound_idem"),
    )

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("wcout"))
    subscription_id: Mapped[str] = mapped_column(String(36), ForeignKey("service_subscriptions.id"), index=True)
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    client_request_id: Mapped[str] = mapped_column(String(128), index=True)
    customer_id: Mapped[str] = mapped_column(String(36), default="")
    customer_name: Mapped[str] = mapped_column(String(128), index=True)
    channel_type: Mapped[str] = mapped_column(String(32), default="device_wechat")
    device_id: Mapped[str] = mapped_column(String(64), default="")
    wechat_clone_slot: Mapped[str] = mapped_column(String(24), default="primary")
    expected_binding_version: Mapped[int] = mapped_column(Integer, default=1)
    expected_takeover_version: Mapped[int] = mapped_column(Integer, default=0)
    expected_last_inbound_seq: Mapped[int | None] = mapped_column(Integer, nullable=True)
    reply_text: Mapped[str] = mapped_column(Text, default="")
    matched_rule_name: Mapped[str] = mapped_column(String(160), default="")
    actor: Mapped[str] = mapped_column(String(32), default="external_agent")
    status: Mapped[str] = mapped_column(String(32), default="queued", index=True)
    # queued | accepted | ui_displayed | failed | unknown | cancelled_takeover | cancelled_stale
    delivery_confidence: Mapped[str] = mapped_column(String(32), default="pending")
    # pending | accepted_only | ui_verified | failed | unknown
    error_code: Mapped[str] = mapped_column(String(64), default="")
    error_detail: Mapped[str] = mapped_column(Text, default="")
    verification_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow, index=True)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    completed_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)


class DispatchReceipt(Base):
    """Immutable SB/v14 mapping and evidence. Never store the command payload or channel token."""

    __tablename__ = "wechat_dispatch_receipts"
    __table_args__ = (
        UniqueConstraint("operation_id", "part", name="uq_dispatch_operation_part"),
        UniqueConstraint("subscription_id", "send_id", name="uq_dispatch_legacy_send"),
    )

    id: Mapped[str] = mapped_column(String(64), primary_key=True)
    operation_id: Mapped[str] = mapped_column(String(36))
    part: Mapped[int] = mapped_column(Integer)
    subscription_id: Mapped[str] = mapped_column(String(36), index=True)
    grant_id: Mapped[str] = mapped_column(String(36), index=True)
    outbound_id: Mapped[str] = mapped_column(String(36), ForeignKey("wechat_cs_outbound_messages.id"), unique=True)
    send_id: Mapped[str] = mapped_column(String(128))
    challenge_hash: Mapped[str] = mapped_column(String(64), unique=True)
    execution_epoch: Mapped[int] = mapped_column(BigInteger)
    hold_until: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    batch_hash: Mapped[str] = mapped_column(String(64))
    context_hash: Mapped[str] = mapped_column(String(64))
    device_hash: Mapped[str] = mapped_column(String(64))
    proof: Mapped[dict[str, Any]] = mapped_column(JSON)
    native_ref: Mapped[str | None] = mapped_column(String(128), nullable=True, unique=True)
    conflict: Mapped[bool] = mapped_column(Boolean, default=False)
    conflicting_proof: Mapped[dict[str, Any] | None] = mapped_column(JSON, nullable=True)


class WeChatCsRelaySession(Base):
    """Per-round unique short-code handle (e.g. `037`) binding an operator relay command to one customer."""

    __tablename__ = "wechat_cs_relay_sessions"
    __table_args__ = (
        UniqueConstraint("subscription_id", "round_seq", name="uq_wechat_cs_relay_sub_round"),
        UniqueConstraint("subscription_id", "handle_code", name="uq_wechat_cs_relay_sub_handle"),
    )

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("rlh"))
    subscription_id: Mapped[str] = mapped_column(String(36), ForeignKey("service_subscriptions.id"), index=True)
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    round_seq: Mapped[int] = mapped_column(Integer, index=True)
    handle_code: Mapped[str] = mapped_column(String(16), index=True)
    client_request_id: Mapped[str] = mapped_column(String(128), default="", index=True)
    customer_id: Mapped[str] = mapped_column(String(36), index=True)
    customer_name: Mapped[str] = mapped_column(String(128), index=True)
    operator_id: Mapped[str] = mapped_column(String(64), default="")
    binding_version: Mapped[int] = mapped_column(Integer, default=1)
    relay_binding_version: Mapped[int] = mapped_column(Integer, default=1)
    takeover_version: Mapped[int] = mapped_column(Integer, default=0)
    status: Mapped[str] = mapped_column(String(24), default="pending_takeover", index=True)
    # pending_takeover | active_takeover | released | invalidated_binding | expired
    identity_confidence: Mapped[str] = mapped_column(String(32), default="unverified")
    # verified_device | simulated | unverified
    expires_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    closed_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)


class WeChatCsOperatorCommand(Base):
    """Isolated audit and idempotency log for internal operator private-chat commands."""

    __tablename__ = "wechat_cs_operator_commands"
    __table_args__ = (
        UniqueConstraint("subscription_id", "dedupe_key", name="uq_wechat_cs_opcmd_dedupe"),
    )

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("opcmd"))
    subscription_id: Mapped[str] = mapped_column(String(36), ForeignKey("service_subscriptions.id"), index=True)
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    source_msg_id: Mapped[str] = mapped_column(String(128), default="")
    dedupe_key: Mapped[str] = mapped_column(String(160), index=True)
    sender_display_name: Mapped[str] = mapped_column(String(128), default="")
    sender_wechat_id: Mapped[str] = mapped_column(String(128), default="")
    device_id: Mapped[str] = mapped_column(String(64), default="")
    clone_slot: Mapped[str] = mapped_column(String(24), default="")
    identity_confidence: Mapped[str] = mapped_column(String(32), default="unverified")
    raw_command_text: Mapped[str] = mapped_column(Text, default="")
    command_kind: Mapped[str] = mapped_column(String(32), default="unknown_command", index=True)
    # takeover | history | reply | release | quote_blocked | bare_text_blocked | unknown_command | loop_suppressed | unauthorized | disabled
    handle_code: Mapped[str] = mapped_column(String(16), default="", index=True)
    customer_id: Mapped[str] = mapped_column(String(36), default="")
    customer_name: Mapped[str] = mapped_column(String(128), default="")
    binding_version: Mapped[int] = mapped_column(Integer, default=1)
    relay_binding_version: Mapped[int] = mapped_column(Integer, default=1)
    takeover_version: Mapped[int] = mapped_column(Integer, default=0)
    outbound_id: Mapped[str] = mapped_column(String(36), default="")
    status: Mapped[str] = mapped_column(String(32), default="rejected", index=True)
    # executed | blocked | rejected | deduplicated | stale | loop_suppressed | ui_displayed | failed | send_unknown | disabled
    error_code: Mapped[str] = mapped_column(String(64), default="")
    response_text: Mapped[str] = mapped_column(Text, default="")
    meta_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow, index=True)


class WeChatCsOperatorMessage(Base):
    """Isolated internal operator private-chat message log used for relay receipts and loop suppression."""

    __tablename__ = "wechat_cs_operator_messages"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("opmsg"))
    subscription_id: Mapped[str] = mapped_column(String(36), ForeignKey("service_subscriptions.id"), index=True)
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    direction: Mapped[str] = mapped_column(String(16), default="outbound", index=True)  # inbound | outbound
    operator_id: Mapped[str] = mapped_column(String(64), default="")
    handle_code: Mapped[str] = mapped_column(String(16), default="", index=True)
    source_msg_id: Mapped[str] = mapped_column(String(128), default="", index=True)
    message_digest: Mapped[str] = mapped_column(String(64), default="", index=True)
    content_text: Mapped[str] = mapped_column(Text, default="")
    delivery_status: Mapped[str] = mapped_column(String(32), default="recorded")
    # recorded | ui_displayed | failed | unknown | queued_local_pilot
    meta_json: Mapped[dict[str, Any]] = mapped_column(JSON, default=dict)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow, index=True)


class WeChatCsOperatorPairing(Base):
    """Time-limited, single-use operator pairing record backed by device-side contact verification."""

    __tablename__ = "wechat_cs_operator_pairings"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("opair"))
    subscription_id: Mapped[str] = mapped_column(String(36), ForeignKey("service_subscriptions.id"), index=True)
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    code_hash: Mapped[str] = mapped_column(String(128), index=True)
    pairing_code_masked: Mapped[str] = mapped_column(String(32), default="")
    binding_version: Mapped[int] = mapped_column(Integer, default=1)
    relay_binding_version: Mapped[int] = mapped_column(Integer, default=1)
    expected_operator_display_name: Mapped[str] = mapped_column(String(128), default="")
    expected_operator_wechat_id: Mapped[str] = mapped_column(String(128), default="")
    status: Mapped[str] = mapped_column(String(32), default="pending", index=True)
    # pending | device_verified | blocked_unverified | confirmed | expired | invalidated
    observed_sender_name: Mapped[str] = mapped_column(String(128), default="")
    observed_sender_wechat_id: Mapped[str] = mapped_column(String(128), default="")
    observed_stable_contact_key: Mapped[str] = mapped_column(String(160), default="")
    observed_device_id: Mapped[str] = mapped_column(String(64), default="")
    observed_clone_slot: Mapped[str] = mapped_column(String(24), default="")
    observed_identity_confidence: Mapped[str] = mapped_column(String(32), default="unverified")
    verification_gap: Mapped[str] = mapped_column(Text, default="")
    test_notice_id: Mapped[str] = mapped_column(String(36), default="")
    test_notice_status: Mapped[str] = mapped_column(String(32), default="none")
    expires_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    verified_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    confirmed_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow, index=True)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class WeChatCsDeviceAuthorization(Base):
    __tablename__ = "wechat_cs_device_authorizations"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("wcd"))
    device_code_hash: Mapped[str] = mapped_column(String(128), unique=True, index=True)
    user_code: Mapped[str] = mapped_column(String(16), unique=True, index=True)
    status: Mapped[str] = mapped_column(String(24), default="pending", index=True)
    user_id: Mapped[str | None] = mapped_column(String(36), ForeignKey("users.id"), nullable=True, index=True)
    subscription_id: Mapped[str | None] = mapped_column(String(36), ForeignKey("service_subscriptions.id"), nullable=True, index=True)
    approved_binding_version: Mapped[int] = mapped_column(Integer, default=0)
    approved_device_id: Mapped[str] = mapped_column(String(64), default="")
    approved_wechat_account_name: Mapped[str] = mapped_column(String(128), default="")
    approved_wechat_id: Mapped[str] = mapped_column(String(128), default="")
    approved_wechat_clone_slot: Mapped[str] = mapped_column(String(24), default="primary")
    client_ip: Mapped[str] = mapped_column(String(64), default="")
    expires_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), index=True)
    approved_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    denied_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    claimed_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


class WeChatCsChannelGrant(Base):
    __tablename__ = "wechat_cs_channel_grants"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("wcg"))
    subscription_id: Mapped[str] = mapped_column(String(36), ForeignKey("service_subscriptions.id"), index=True)
    active_subscription_id: Mapped[str | None] = mapped_column(String(36), unique=True, nullable=True)
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    authorization_id: Mapped[str] = mapped_column(String(36), ForeignKey("wechat_cs_device_authorizations.id"), unique=True, index=True)
    provider: Mapped[str] = mapped_column(String(32), default="superbots")
    token_hash: Mapped[str] = mapped_column(String(128), unique=True, index=True)
    token_prefix: Mapped[str] = mapped_column(String(32), default="")
    binding_version: Mapped[int] = mapped_column(Integer, default=1)
    bound_device_id: Mapped[str] = mapped_column(String(64), default="")
    wechat_account_name: Mapped[str] = mapped_column(String(128), default="")
    wechat_id: Mapped[str] = mapped_column(String(128), default="")
    wechat_clone_slot: Mapped[str] = mapped_column(String(24), default="primary")
    revoke_reason: Mapped[str] = mapped_column(String(64), default="")
    last_used_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    revoked_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True, index=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)


from app.db.wechat_cs_assignment_models import WeChatCsManagedDeviceAssignment


class LoginInventory(Base):
    """One authorized candidate per grant. No account names or raw identifiers."""

    __tablename__ = "superbots_login_inventory"

    grant_id: Mapped[str] = mapped_column(String(36), primary_key=True)
    revision: Mapped[int] = mapped_column(Integer, default=1)
    fingerprint: Mapped[str] = mapped_column(String(64))
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow, onupdate=utcnow)


class LoginVerification(Base):
    """A short-lived device check. Binding and proof consumption belong to SuperBots."""

    __tablename__ = "superbots_login_verifications"

    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    grant_id: Mapped[str] = mapped_column(String(36), index=True)
    active_device_id: Mapped[str | None] = mapped_column(String(64), unique=True)
    session_id: Mapped[str] = mapped_column(String(32))
    request_hash: Mapped[str] = mapped_column(String(64))
    start_key: Mapped[str] = mapped_column(String(64), unique=True)
    cancel_key: Mapped[str | None] = mapped_column(String(64), unique=True)
    inventory_rev: Mapped[int] = mapped_column(Integer)
    seq: Mapped[int] = mapped_column(Integer, default=0)
    state: Mapped[str] = mapped_column(String(24), default="created")
    reason: Mapped[str] = mapped_column(String(40), default="")
    expires_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), index=True)
