from __future__ import annotations

from datetime import datetime

from sqlalchemy import Boolean, DateTime, ForeignKey, Integer, String
from sqlalchemy.orm import Mapped, mapped_column

from app.db.models import Base, new_id, utcnow


class WeChatCsManagedDeviceAssignment(Base):
    __tablename__ = "wechat_cs_managed_device_assignments"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=lambda: new_id("wda"))
    subscription_id: Mapped[str] = mapped_column(
        String(36),
        ForeignKey("service_subscriptions.id"),
        unique=True,
        index=True,
    )
    user_id: Mapped[str] = mapped_column(String(36), ForeignKey("users.id"), index=True)
    grant_id: Mapped[str] = mapped_column(String(36), default="", index=True)
    device_id: Mapped[str] = mapped_column(String(64), default="", index=True)
    active_device_id: Mapped[str | None] = mapped_column(String(64), unique=True, nullable=True)
    binding_version: Mapped[int] = mapped_column(Integer, default=1)
    wechat_clone_slot: Mapped[str] = mapped_column(String(24), default="primary")
    wechat_id: Mapped[str] = mapped_column(String(128), default="")
    wechat_account_name: Mapped[str] = mapped_column(String(128), default="")
    enabled: Mapped[bool] = mapped_column(Boolean, default=False, index=True)
    confirmed_primary_only: Mapped[bool] = mapped_column(Boolean, default=False)
    disabled_reason: Mapped[str] = mapped_column(String(64), default="")
    enabled_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    disabled_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), default=utcnow)
