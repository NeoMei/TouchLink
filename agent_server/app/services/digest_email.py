from __future__ import annotations

import html
import json
import logging
import re
from datetime import datetime, timezone
from email.message import EmailMessage
from pathlib import Path
from typing import Any

import aiosmtplib
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import settings
from app.core.security import message_fingerprint
from app.db.models import AppGroup, DigestBatch, ObservedMessage, Task, TaskStep, utcnow
from app.handlers.llm_client import ModelClient, extract_json_object, llm_role_scope

logger = logging.getLogger("agent_server.digest")


_EXECUTOR_LABELS: dict[str, tuple[str, str, str]] = {
    "intent": ("L1 Intent 系统直达", "#DBEAFE", "#1D4ED8"),
    "a11y": ("L2 无障碍操作 (A11y)", "#DCFCE7", "#15803D"),
    "esp32": ("L3 ESP32-S3 物理触控", "#FFEDD5", "#C2410C"),
}

_FALLBACK_REASONS_CN: dict[str, str] = {
    "a11y_no_ui_change": "无障碍点击未引起界面变化，自动降级至 ESP32 物理触控",
    "a11y_click_failed": "无障碍点击失败，自动降级至 ESP32 物理触控",
    "esp32_only_package": "命中强风控包名策略，强制使用 ESP32 物理触控",
    "password_field": "命中密码安全输入框，强制使用 ESP32 物理输入",
}


def _strip_markdown(text: str) -> str:
    """Removes raw Markdown bold/italic/heading markers so HTML/plain emails stay clean."""
    s = re.sub(r"\*\*(.*?)\*\*", r"\1", text)
    s = re.sub(r"__(.*?)__", r"\1", s)
    s = re.sub(r"(?<!\*)\*([^\*\n]+)\*(?!\*)", r"\1", s)
    s = re.sub(r"^#{1,6}\s+", "", s, flags=re.MULTILINE)
    return s.strip()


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

        execution_audit = await self._collect_execution_audit(session, tasks)

        summary_text, headline, highlights = await self._build_summary(new_messages, use_llm=batch.use_llm_summary)
        now_str = datetime.now(timezone.utc).astimezone().strftime("%Y-%m-%d %H:%M")
        platforms = sorted({m.platform for m in new_messages})
        plat_cn = " / ".join({"wechat": "微信", "douyin": "抖音"}.get(p, p) for p in platforms)
        subject = f"{batch.email_subject_prefix} {plat_cn} 发现 {len(new_messages)} 条新消息 ({now_str})"

        plain_body, html_body = self._render_email(
            subject=subject,
            summary_text=summary_text,
            messages=new_messages,
            now_str=now_str,
            headline=headline,
            highlights=highlights,
            execution_audit=execution_audit,
        )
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

    async def _collect_execution_audit(
        self,
        session: AsyncSession,
        tasks: list[Task],
    ) -> list[dict[str, Any]]:
        """Builds a clear per-app audit of how TouchLink operated each App and extracted content."""
        audit_list: list[dict[str, Any]] = []
        for t in sorted(tasks, key=lambda x: x.created_at):
            grp = await session.get(AppGroup, t.app_group_id)
            steps_res = await session.execute(
                select(TaskStep).where(TaskStep.task_id == t.id).order_by(TaskStep.step_no.asc())
            )
            steps = list(steps_res.scalars().all())
            out = t.output_result or {}

            platform = str(out.get("platform") or (grp.code if grp else ""))
            app_name = {
                "wechat": "微信（主微信）",
                "wechat_msg_check": "微信（主微信）",
                "douyin": "抖音",
                "douyin_msg_check": "抖音",
            }.get(platform, grp.name if grp else platform or "目标应用")

            executors_seen: list[str] = []
            fallbacks: list[str] = []
            used_screenshot = False
            total_latency_ms = 0
            trail: list[str] = []

            for st in steps:
                total_latency_ms += int(st.latency_ms or 0)
                ex = (st.executor_actual or "").strip().lower()
                if ex in _EXECUTOR_LABELS and ex not in executors_seen:
                    executors_seen.append(ex)
                fb = (st.fallback_reason or "").strip()
                if fb:
                    fb_cn = _FALLBACK_REASONS_CN.get(fb, f"自动降级（{fb}）")
                    if fb_cn not in fallbacks:
                        fallbacks.append(fb_cn)
                obs_sum = st.observation_summary or {}
                if obs_sum.get("screenshot_source") not in (None, "", "none"):
                    used_screenshot = True
                reason = str((st.analysis_decision or {}).get("reason") or "").strip()
                if reason:
                    ex_tag = {
                        "intent": "L1 Intent",
                        "a11y": "L2 无障碍",
                        "esp32": "L3 ESP32硬件",
                    }.get(ex, "视觉观测" if st.rpc_method == "observe.snapshot" else "执行")
                    trail.append(f"第{st.step_no}步[{ex_tag}]：{reason}")

            extraction_mode = str(out.get("extraction_mode") or "")
            opened_chats = int(out.get("opened_chats_count") or 0)
            if extraction_mode == "vision_extracted" or used_screenshot:
                observe_badge = ("按需高清截屏 + DeepSeek-Flash 视觉解析", "#F3E8FF", "#7E22CE")
                observe_desc = "目标 App 隐藏无障碍节点树 → 按需触发零弹窗高清截屏，由 DeepSeek-Flash 视觉提取内容"
            else:
                observe_badge = ("无障碍 UI 语义树直读（零截屏）", "#E0F2FE", "#0369A1")
                observe_desc = "直接解析 Android 无障碍 UI 语义树提取内容（全程零截屏）"

            if opened_chats > 0:
                observe_desc += f"；已自动点进 {opened_chats} 个未读会话读取完整正文"

            action_badges = [_EXECUTOR_LABELS[ex] for ex in executors_seen if ex in _EXECUTOR_LABELS]
            if not action_badges:
                action_badges = [("L1/L2 自动混合执行", "#E2E8F0", "#334155")]

            audit_list.append(
                {
                    "app_name": app_name,
                    "status": "成功" if t.status == "succeeded" else t.status,
                    "device_id": t.assigned_device_id or "-",
                    "step_count": len(steps),
                    "total_latency_sec": round(total_latency_ms / 1000.0, 1),
                    "opened_chats_count": opened_chats,
                    "action_badges": action_badges,
                    "observe_badge": observe_badge,
                    "observe_desc": observe_desc,
                    "fallbacks": fallbacks,
                    "trail": trail,
                }
            )
        return audit_list

    async def _build_summary(self, messages: list[ObservedMessage], use_llm: bool) -> tuple[str, str, list[str]]:
        if use_llm and self.llm.is_configured:
            items = [
                {
                    "platform": "微信" if m.platform == "wechat" else ("抖音" if m.platform == "douyin" else m.platform),
                    "conversation": m.conversation,
                    "sender": m.sender or m.conversation,
                    "content": m.content,
                    "unread_count": m.unread_count,
                    "time": m.msg_time_label,
                }
                for m in messages
            ]
            sys_prompt = (
                "你是用户的个人消息助理。请把手机刚刚巡检收集到的微信和抖音新消息整理成清晰、高信息密度的中文速览。\n"
                "要求：\n"
                "1. 必须直接说明**具体发送人和实际消息内容是什么**，不要空泛地只说“有几条未读”；\n"
                "2. 按“私聊/重要工作群/待回复”优先排序；同一群聊的多条消息可合并成一条精炼要点；\n"
                "3. 严禁使用任何 Markdown 符号（不要出现 **、*、#、`）；\n"
                "4. 不要编造未出现的信息，严格输出合法 JSON 对象：\n"
                '{"headline": "1句话总览本轮最关键的新消息内容(20~55字)", "highlights": ["【会话名】谁发了什么核心内容及建议动作"]}'
            )
            user_prompt = f"新消息 JSON：\n{json.dumps(items, ensure_ascii=False, indent=2)}"
            try:
                with llm_role_scope("fast"):
                    raw = await self.llm.complete_text(sys_prompt, user_prompt, expect_json=True)
                parsed = extract_json_object(raw)
                headline = _strip_markdown(str(parsed.get("headline") or "").strip())
                raw_hl = parsed.get("highlights") or []
                highlights = [_strip_markdown(str(x).strip()) for x in raw_hl if str(x).strip()]
                if headline or highlights:
                    lines = [headline] if headline else []
                    for h in highlights:
                        lines.append(f"• {h}")
                    return "\n".join(lines), headline, highlights
            except Exception as exc:
                logger.warning("LLM digest summary failed, falling back to template: %s", exc)

        # Deterministic clean template fallback
        by_platform: dict[str, list[ObservedMessage]] = {}
        for m in messages:
            by_platform.setdefault(m.platform, []).append(m)

        plat_parts = [
            f"{ {'wechat': '微信', 'douyin': '抖音'}.get(p, p) } {len(items)} 条"
            for p, items in by_platform.items()
        ]
        headline = f"本次巡检共提取 {len(messages)} 条新消息（{'，'.join(plat_parts)}），具体内容如下："
        highlights: list[str] = []
        for m in messages:
            time_part = f" · {m.msg_time_label}" if m.msg_time_label else ""
            sender_part = f"{m.sender}：" if (m.sender and m.sender != m.conversation) else ""
            highlights.append(f"【{m.conversation}】{time_part} {sender_part}{m.content}")
        summary_text = "\n".join([headline] + [f"• {h}" for h in highlights])
        return summary_text, headline, highlights

    @staticmethod
    def _render_email(
        subject: str,
        summary_text: str,
        messages: list[ObservedMessage],
        now_str: str,
        headline: str = "",
        highlights: list[str] | None = None,
        execution_audit: list[dict[str, Any]] | None = None,
    ) -> tuple[str, str]:
        plain_lines = [subject, f"巡检时间：{now_str}", ""]
        if headline:
            plain_lines.append(headline)
        if highlights:
            for h in highlights:
                plain_lines.append(f"  - {h}")
        else:
            plain_lines.append(summary_text)
        plain_lines.append("\n--- 未读消息完整内容 ---")
        for m in messages:
            plat_cn = "微信" if m.platform == "wechat" else ("抖音" if m.platform == "douyin" else m.platform)
            t_str = f" [{m.msg_time_label}]" if m.msg_time_label else ""
            sender_str = f" ({m.sender})" if (m.sender and m.sender != m.conversation) else ""
            plain_lines.append(f"[{plat_cn}] {m.conversation}{sender_str}{t_str}\n    {m.content}")

        if execution_audit:
            plain_lines.append("\n--- 本次操作方式与内容获取通道 ---")
            for item in execution_audit:
                ch_str = " + ".join(b[0] for b in item["action_badges"])
                plain_lines.append(
                    f"• {item['app_name']}（{item['status']} · 设备 {item['device_id']} · {item['step_count']}步 / {item['total_latency_sec']}s）\n"
                    f"  操作通道：{ch_str}\n"
                    f"  内容获取：{item['observe_desc']}"
                )
                for fb in item.get("fallbacks") or []:
                    plain_lines.append(f"  自动降级：{fb}")
        plain_body = "\n".join(plain_lines) + "\n"

        # Group messages by platform -> conversation for clean, un-cluttered reading
        by_platform: dict[str, list[ObservedMessage]] = {}
        for m in messages:
            by_platform.setdefault(m.platform, []).append(m)

        sections_html: list[str] = []
        for plat, items in by_platform.items():
            plat_label = "微信" if plat == "wechat" else ("抖音" if plat == "douyin" else plat)
            badge_bg = "#07C160" if plat == "wechat" else ("#111827" if plat == "douyin" else "#2563EB")

            by_conv: dict[str, list[ObservedMessage]] = {}
            for m in items:
                by_conv.setdefault(m.conversation, []).append(m)

            cards: list[str] = []
            for conv_name, conv_msgs in by_conv.items():
                msg_count_label = f"{len(conv_msgs)} 条新消息" if len(conv_msgs) > 1 else (
                    f"{conv_msgs[0].unread_count} 条未读" if conv_msgs[0].unread_count > 1 else "1 条新消息"
                )
                unread_pill = (
                    f'<span style="display:inline-block;margin-left:8px;padding:1px 8px;border-radius:999px;'
                    f'background:#FEE2E2;color:#B91C1C;font-size:11px;font-weight:600;vertical-align:middle;">'
                    f'{html.escape(msg_count_label)}</span>'
                )

                bubbles_html: list[str] = []
                for idx, m in enumerate(conv_msgs):
                    sender_name = (m.sender or "").strip()
                    show_sender = bool(sender_name and sender_name != conv_name)
                    top_border = "border-top:1px dashed #E2E8F0;padding-top:10px;margin-top:10px;" if idx > 0 else ""
                    meta_row = ""
                    if show_sender or m.msg_time_label:
                        s_html = (
                            f'<span style="font-size:12.5px;font-weight:700;color:#1D4ED8;">{html.escape(sender_name)}</span>'
                            if show_sender
                            else ""
                        )
                        t_html = (
                            f'<span style="font-size:11.5px;color:#64748B;">{html.escape(m.msg_time_label)}</span>'
                            if m.msg_time_label
                            else ""
                        )
                        meta_row = (
                            f'<table role="presentation" style="width:100%;border-collapse:collapse;margin-bottom:4px;">'
                            f'<tr><td style="padding:0;">{s_html}</td>'
                            f'<td style="padding:0;text-align:right;">{t_html}</td></tr></table>'
                        )
                    bubbles_html.append(
                        f'<div style="{top_border}">'
                        f'{meta_row}'
                        f'<div style="font-size:14px;line-height:1.68;color:#1E293B;word-break:break-word;white-space:pre-wrap;">'
                        f'{html.escape(m.content)}</div>'
                        f'</div>'
                    )

                cards.append(
                    f"""
                    <div style="border:1px solid #E2E8F0;border-radius:12px;padding:14px 16px;margin-bottom:12px;background:#FFFFFF;">
                      <div style="margin-bottom:10px;">
                        <span style="font-size:15.5px;font-weight:700;color:#0F172A;vertical-align:middle;">{html.escape(conv_name)}</span>{unread_pill}
                      </div>
                      <div style="padding:10px 13px;background:#F8FAFC;border-radius:8px;">
                        {''.join(bubbles_html)}
                      </div>
                    </div>
                    """
                )

            sections_html.append(
                f"""
                <div style="margin-top:22px;">
                  <div style="margin-bottom:10px;">
                    <span style="display:inline-block;padding:3px 10px;border-radius:999px;background:{badge_bg};color:#FFFFFF;font-size:12px;font-weight:700;vertical-align:middle;">{html.escape(plat_label)}</span>
                    <span style="margin-left:8px;font-size:13px;color:#64748B;vertical-align:middle;">{len(by_conv)} 个未读会话 · {len(items)} 条内容</span>
                  </div>
                  {''.join(cards)}
                </div>
                """
            )

        # Render execution-channel audit block ("本次使用什么方式操作 App 拿到内容")
        audit_html = ""
        if execution_audit:
            audit_rows: list[str] = []
            for item in execution_audit:
                pills = "".join(
                    f'<span style="display:inline-block;margin:2px 6px 2px 0;padding:2px 9px;border-radius:999px;'
                    f'background:{bg};color:{fg};font-size:11.5px;font-weight:600;">{html.escape(lbl)}</span>'
                    for (lbl, bg, fg) in item["action_badges"]
                )
                obs_lbl, obs_bg, obs_fg = item["observe_badge"]
                obs_pill = (
                    f'<span style="display:inline-block;margin:2px 6px 2px 0;padding:2px 9px;border-radius:999px;'
                    f'background:{obs_bg};color:{obs_fg};font-size:11.5px;font-weight:600;">{html.escape(obs_lbl)}</span>'
                )
                fb_html = "".join(
                    f'<div style="margin-top:5px;font-size:12px;color:#C2410C;">⚡ 触发降级：{html.escape(fb)}</div>'
                    for fb in (item.get("fallbacks") or [])
                )
                trail_html = ""
                if item.get("trail"):
                    trail_items = " → ".join(html.escape(step_s) for step_s in item["trail"])
                    trail_html = (
                        f'<div style="margin-top:6px;font-size:11.5px;line-height:1.55;color:#64748B;">'
                        f'执行轨迹：{trail_items}</div>'
                    )
                audit_rows.append(
                    f"""
                    <div style="border:1px solid #E2E8F0;border-radius:10px;padding:12px 14px;margin-top:10px;background:#FFFFFF;">
                      <table role="presentation" style="width:100%;border-collapse:collapse;">
                        <tr>
                          <td style="padding:0;font-size:13.5px;font-weight:700;color:#0F172A;">{html.escape(item['app_name'])}</td>
                          <td style="padding:0;text-align:right;font-size:11.5px;color:#64748B;">{html.escape(item['status'])} · {item['step_count']}步 · {item['total_latency_sec']}s</td>
                        </tr>
                      </table>
                      <div style="margin-top:7px;">{pills}{obs_pill}</div>
                      <div style="margin-top:6px;font-size:12.5px;line-height:1.55;color:#475569;">{html.escape(item['observe_desc'])}</div>
                      {fb_html}
                      {trail_html}
                    </div>
                    """
                )
            audit_html = f"""
            <div style="margin-top:24px;background:#F8FAFC;border:1px solid #E2E8F0;border-radius:12px;padding:14px 16px;">
              <div style="font-size:12.5px;font-weight:700;color:#334155;">本次操作方式与内容获取通道</div>
              <div style="font-size:11.5px;color:#64748B;margin-top:2px;">展示本轮巡检在手机上实际使用的软硬件控制层级与内容读取方式</div>
              {''.join(audit_rows)}
            </div>
            """

        hl_items = highlights or []
        if hl_items:
            hl_list_html = "".join(
                f'<li style="margin:6px 0;color:#334155;font-size:13.5px;line-height:1.65;">{html.escape(h)}</li>'
                for h in hl_items
            )
            highlights_block = f'<ul style="margin:8px 0 0 0;padding-left:18px;">{hl_list_html}</ul>'
        else:
            highlights_block = ""

        headline_text = headline or _strip_markdown(summary_text)
        html_body = f"""<!DOCTYPE html>
<html lang="zh-CN">
<head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>{html.escape(subject)}</title></head>
<body style="margin:0;padding:24px 12px;background:#F1F5F9;font-family:-apple-system,BlinkMacSystemFont,'PingFang SC','Microsoft YaHei','Segoe UI',sans-serif;color:#0F172A;">
  <div style="max-width:640px;margin:0 auto;background:#FFFFFF;border-radius:16px;overflow:hidden;border:1px solid #E2E8F0;box-shadow:0 4px 16px rgba(15,23,42,0.06);">
    <div style="background:#0F172A;padding:20px 24px;color:#FFFFFF;">
      <div style="font-size:11px;letter-spacing:0.08em;text-transform:uppercase;color:#38BDF8;font-weight:700;">TOUCHLINK · 灵指消息巡检</div>
      <div style="margin-top:6px;font-size:19px;font-weight:700;line-height:1.35;">提取到 {len(messages)} 条未读新消息</div>
      <div style="margin-top:6px;font-size:12px;color:#94A3B8;">巡检时间：{html.escape(now_str)}</div>
    </div>
    <div style="padding:20px 24px 24px 24px;">
      <div style="background:#F0F7FF;border:1px solid #DBEAFE;border-left:4px solid #2563EB;border-radius:10px;padding:14px 16px;">
        <div style="font-size:12px;font-weight:700;color:#1D4ED8;margin-bottom:4px;">智能速览</div>
        <div style="font-size:14.5px;font-weight:600;color:#0F172A;line-height:1.6;">{html.escape(headline_text)}</div>
        {highlights_block}
      </div>
      {''.join(sections_html)}
      {audit_html}
      <div style="margin-top:24px;padding-top:14px;border-top:1px solid #F1F5F9;font-size:12px;color:#94A3B8;text-align:center;">
        由 TouchLink · 灵指中枢自动巡检并跨轮次去重生成 · 无新消息不打扰
      </div>
    </div>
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
