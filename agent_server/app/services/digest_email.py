from __future__ import annotations

import html
import json
import logging
from datetime import datetime, timezone
from email.message import EmailMessage
from pathlib import Path
from typing import Any

import aiosmtplib
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.security import message_fingerprint
from app.db.models import DigestBatch, ObservedMessage, Task, utcnow
from app.handlers.llm_client import ModelClient

logger = logging.getLogger("agent_server.digest")


class DigestEmailService:
    """
    Handles cross-run new-message deduplication, AI/template summarization,
    and SMTP / dry-run outbox email delivery.
    """

    def __init__(self, llm_client: ModelClient | None = None) -> None:
        self.llm = llm_client or ModelClient()

    async def record_and_filter_new_messages(
        self,
        session: AsyncSession,
        tenant_id: str,
        app_group_code: str,
        platform: str,
        raw_messages: list[dict[str, Any]],
        digest_batch_id: str | None = None,
    ) -> list[ObservedMessage]:
        """Persists only genuinely unseen messages and returns the newly added list."""
        newly_seen: list[ObservedMessage] = []
        seen_in_call: set[str] = set()

        for m in raw_messages:
            conv = str(m.get("conversation") or m.get("sender") or "未知会话").strip()
            content = str(m.get("content") or "").strip()
            time_label = str(m.get("msg_time_label") or "").strip()
            if not content:
                continue

            fp = message_fingerprint(platform, conv, content, time_label)
            if fp in seen_in_call:
                continue
            seen_in_call.add(fp)

            existing = await session.execute(
                select(ObservedMessage.id).where(
                    ObservedMessage.tenant_id == tenant_id,
                    ObservedMessage.app_group_code == app_group_code,
                    ObservedMessage.fingerprint == fp,
                )
            )
            if existing.scalar_one_or_none() is not None:
                continue

            row = ObservedMessage(
                tenant_id=tenant_id,
                app_group_code=app_group_code,
                platform=platform,
                conversation=conv,
                sender=str(m.get("sender") or conv).strip(),
                content=content,
                unread_count=int(m.get("unread_count") or 1),
                msg_time_label=time_label,
                fingerprint=fp,
                reported_in_digest_id=digest_batch_id,
            )
            session.add(row)
            newly_seen.append(row)

        if newly_seen:
            await session.flush()
        return newly_seen

    async def finalize_digest_batch_if_ready(
        self,
        session: AsyncSession,
        digest_batch_id: str,
    ) -> DigestBatch | None:
        """
        Checks whether all tasks in a scheduled patrol batch have finished.
        If ready and there are new messages, builds a summary and sends ONE consolidated email.
        """
        batch = await session.get(DigestBatch, digest_batch_id)
        if batch is None or batch.status != "running":
            return batch

        tasks_res = await session.execute(select(Task).where(Task.digest_batch_id == digest_batch_id))
        tasks = list(tasks_res.scalars().all())
        if not tasks:
            return batch

        terminal = {"succeeded", "failed", "cancelled", "human_intervention"}
        if any(t.status not in terminal for t in tasks):
            return batch

        msgs_res = await session.execute(
            select(ObservedMessage)
            .where(ObservedMessage.reported_in_digest_id == digest_batch_id)
            .order_by(ObservedMessage.platform.asc(), ObservedMessage.first_seen_at.asc())
        )
        new_messages = list(msgs_res.scalars().all())
        batch.new_message_count = len(new_messages)

        if not new_messages:
            batch.status = "no_new_messages"
            batch.email_delivery_status = "skipped_no_new"
            batch.summary_text = "本次巡检微信与抖音均无新消息。"
            batch.finished_at = utcnow()
            await session.commit()
            return batch

        summary_text = await self._build_summary(new_messages, use_llm=batch.use_llm_summary)
        now_str = datetime.now(timezone.utc).astimezone().strftime("%Y-%m-%d %H:%M")
        platforms = sorted({m.platform for m in new_messages})
        plat_cn = " / ".join({"wechat": "微信", "douyin": "抖音"}.get(p, p) for p in platforms)
        subject = f"{batch.email_subject_prefix} {plat_cn} 发现 {len(new_messages)} 条新消息 ({now_str})"

        plain_body, html_body = self._render_email(subject, summary_text, new_messages, now_str)
        delivery_status, outbox_path = await self._deliver_email(
            to_email=batch.email_to,
            subject=subject,
            plain_body=plain_body,
            html_body=html_body,
            batch_id=batch.id,
        )

        batch.summary_text = summary_text
        batch.email_subject = subject
        batch.email_delivery_status = delivery_status
        batch.outbox_path = outbox_path
        batch.status = "emailed" if delivery_status in ("sent", "dry_run_saved") else "failed"
        batch.finished_at = utcnow()
        await session.commit()
        return batch

    async def _build_summary(self, messages: list[ObservedMessage], use_llm: bool) -> str:
        if use_llm and self.llm.is_configured:
            items = [
                {
                    "platform": "微信" if m.platform == "wechat" else ("抖音" if m.platform == "douyin" else m.platform),
                    "conversation": m.conversation,
                    "content": m.content,
                    "unread_count": m.unread_count,
                    "time": m.msg_time_label,
                }
                for m in messages
            ]
            sys_prompt = (
                "你是用户的个人消息助理。请把手机刚刚巡检收集到的微信和抖音新消息整理成简洁清晰的中文要点汇总，"
                "按重要/待回复优先排序，先给出 2~3 句总体提要，再分平台列出关键联系人与消息内容。不要编造未出现的信息。"
            )
            user_prompt = f"新消息 JSON：\n{json.dumps(items, ensure_ascii=False, indent=2)}"
            try:
                return (await self.llm.complete_text(sys_prompt, user_prompt)).strip()
            except Exception as exc:
                logger.warning("LLM digest summary failed, falling back to template: %s", exc)

        # Deterministic clean template fallback
        by_platform: dict[str, list[ObservedMessage]] = {}
        for m in messages:
            by_platform.setdefault(m.platform, []).append(m)

        lines: list[str] = [f"共检测到 {len(messages)} 条新消息："]
        for plat, items in by_platform.items():
            label = {"wechat": "微信", "douyin": "抖音"}.get(plat, plat)
            lines.append(f"\n【{label}】({len(items)} 条)")
            for m in items:
                time_part = f" [{m.msg_time_label}]" if m.msg_time_label else ""
                unread_part = f" ({m.unread_count}条未读)" if m.unread_count > 1 else ""
                lines.append(f"- {m.conversation}{unread_part}{time_part}：{m.content}")
        return "\n".join(lines)

    @staticmethod
    def _render_email(
        subject: str,
        summary_text: str,
        messages: list[ObservedMessage],
        now_str: str,
    ) -> tuple[str, str]:
        plain_body = f"{subject}\n巡检时间：{now_str}\n\n{summary_text}\n"

        rows_html: list[str] = []
        for m in messages:
            plat_badge = "微信" if m.platform == "wechat" else ("抖音" if m.platform == "douyin" else m.platform)
            badge_bg = "#07C160" if m.platform == "wechat" else ("#111827" if m.platform == "douyin" else "#3B82F6")
            rows_html.append(
                f"""
                <tr>
                  <td style="padding:10px;border-bottom:1px solid #e5e7eb;">
                    <span style="display:inline-block;padding:2px 8px;border-radius:999px;background:{badge_bg};color:#fff;font-size:12px;">{html.escape(plat_badge)}</span>
                  </td>
                  <td style="padding:10px;border-bottom:1px solid #e5e7eb;font-weight:600;">{html.escape(m.conversation)}</td>
                  <td style="padding:10px;border-bottom:1px solid #e5e7eb;">{html.escape(m.content)}</td>
                  <td style="padding:10px;border-bottom:1px solid #e5e7eb;color:#6b7280;font-size:12px;">{html.escape(m.msg_time_label or "-")}</td>
                </tr>
                """
            )

        summary_html = html.escape(summary_text).replace("\n", "<br>")
        html_body = f"""<!DOCTYPE html>
<html lang="zh-CN">
<head><meta charset="utf-8"><title>{html.escape(subject)}</title></head>
<body style="font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;background:#f8fafc;padding:24px;color:#0f172a;">
  <div style="max-width:680px;margin:0 auto;background:#ffffff;border-radius:12px;padding:24px;box-shadow:0 2px 10px rgba(0,0,0,0.06);">
    <h2 style="margin:0 0 8px 0;color:#0f172a;">{html.escape(subject)}</h2>
    <p style="margin:0 0 16px 0;color:#64748b;font-size:13px;">巡检时间：{html.escape(now_str)}</p>
    <div style="background:#f1f5f9;border-left:4px solid #2563eb;padding:12px 16px;border-radius:6px;margin-bottom:20px;line-height:1.6;">
      {summary_html}
    </div>
    <table style="width:100%;border-collapse:collapse;font-size:14px;">
      <thead>
        <tr style="background:#f8fafc;text-align:left;color:#475569;">
          <th style="padding:10px;border-bottom:2px solid #e2e8f0;">平台</th>
          <th style="padding:10px;border-bottom:2px solid #e2e8f0;">会话/联系人</th>
          <th style="padding:10px;border-bottom:2px solid #e2e8f0;">新消息内容</th>
          <th style="padding:10px;border-bottom:2px solid #e2e8f0;">时间</th>
        </tr>
      </thead>
      <tbody>
        {''.join(rows_html)}
      </tbody>
    </table>
  </div>
</body>
</html>"""
        return plain_body, html_body

    async def _deliver_email(
        self,
        to_email: str,
        subject: str,
        plain_body: str,
        html_body: str,
        batch_id: str,
    ) -> tuple[str, str]:
        outbox = Path(settings.outbox_dir)
        outbox.mkdir(parents=True, exist_ok=True)
        html_file = outbox / f"digest_{batch_id}.html"
        meta_file = outbox / f"digest_{batch_id}.json"

        # Always save local outbox preview in dev / dry-run mode
        if settings.email_dry_run or not settings.smtp_host.strip() or not to_email.strip():
            html_file.write_text(html_body, encoding="utf-8")
            meta_file.write_text(
                json.dumps(
                    {
                        "to": to_email,
                        "subject": subject,
                        "plain_body": plain_body,
                        "saved_at": datetime.now(timezone.utc).isoformat(),
                    },
                    ensure_ascii=False,
                    indent=2,
                ),
                encoding="utf-8",
            )
            logger.info("Digest email saved in dry-run outbox: %s", html_file)
            return "dry_run_saved", str(html_file.resolve())

        msg = EmailMessage()
        msg["From"] = settings.smtp_from_email or settings.smtp_username
        msg["To"] = to_email
        msg["Subject"] = subject
        msg.set_content(plain_body)
        msg.add_alternative(html_body, subtype="html")

        try:
            await aiosmtplib.send(
                msg,
                hostname=settings.smtp_host,
                port=settings.smtp_port,
                username=settings.smtp_username or None,
                password=settings.smtp_password or None,
                use_tls=settings.smtp_use_tls,
                start_tls=settings.smtp_starttls,
                timeout=20.0,
            )
            logger.info("Digest email sent via SMTP to %s", to_email)
            return "sent", ""
        except Exception as exc:
            logger.error("SMTP send failed: %s", exc)
            html_file.write_text(html_body, encoding="utf-8")
            return f"smtp_error:{exc}", str(html_file.resolve())
