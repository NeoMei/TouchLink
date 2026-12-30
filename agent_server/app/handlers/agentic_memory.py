from __future__ import annotations

import json
import re
from typing import Any

from app.core.protocol import ObservationEnvelope, RpcExecutionResult

# ==================== Neutral-Wording Contract (ARTEMIS Step Capsule) ====================
# Subjective verdict words in compressed history cause later turns to falsely believe a sub-goal
# was definitively completed or permanently impossible. Strip/neutralize them in archived capsules.

_SUBJECTIVE_REPLACEMENTS: tuple[tuple[re.Pattern[str], str], ...] = (
    (re.compile(r"已成功|成功地|成功"), "已执行"),
    (re.compile(r"圆满完成|全部完成|已完成"), "已执行过"),
    (re.compile(r"已达成目标|已达成"), "已观察到"),
    (re.compile(r"彻底失败|完全失败|操作失败|失败"), "未产生预期变化"),
    (re.compile(r"无法进入|不可能|无法完成"), "当次未响应"),
    (re.compile(r"\bsuccessfully\b", re.IGNORECASE), "executed"),
    (re.compile(r"\b(completed|achieved)\b", re.IGNORECASE), "observed"),
    (re.compile(r"\b(failed|unsuccessful|impossible)\b", re.IGNORECASE), "unchanged"),
    (re.compile(r"\[(\d{1,4})\s*,\s*(\d{1,4})\]"), "(coord)"),
    (re.compile(r"\((\d{1,4})\s*,\s*(\d{1,4})\)"), "(coord)"),
    (re.compile(r"#\d+"), "target_node"),
)


def sanitize_neutral_text(text: str, max_len: int = 120) -> str:
    """Enforces ARTEMIS's Neutral-Wording Contract & strips stale coordinates / node IDs."""
    clean = (text or "").replace("\n", " ").strip()
    if not clean:
        return ""
    for pattern, repl in _SUBJECTIVE_REPLACEMENTS:
        clean = pattern.sub(repl, clean)
    clean = re.sub(r"\s+", " ", clean).strip()
    return clean[:max_len]


def hamming_hex64(h1: str, h2: str) -> int:
    if not h1 or not h2:
        return 64
    try:
        return (int(h1, 16) ^ int(h2, 16)).bit_count()
    except ValueError:
        return 64


def _compact_action_target(action: dict[str, Any]) -> str:
    """Returns a coordinate-free, stale-index-free semantic description of an action."""
    if not isinstance(action, dict):
        return "unknown"
    act_type = str(action.get("type") or "unknown")
    if act_type == "batch":
        steps = action.get("steps") or []
        sub_types = [str((s.get("action") or s).get("type", "?")) for s in steps[:4] if isinstance(s, dict)]
        return f"batch[{','.join(sub_types)}](n={len(steps)})"
    sel = action.get("selector") if isinstance(action.get("selector"), dict) else {}
    label = (
        sel.get("text")
        or sel.get("text_contains")
        or sel.get("desc")
        or sel.get("desc_contains")
        or sel.get("res_id")
        or action.get("package")
        or action.get("uri")
        or action.get("direction")
        or action.get("act")
        or action.get("key")
        or ""
    )
    text_arg = str(action.get("text") or "").strip()
    parts = [act_type]
    if label:
        parts.append(f"'{str(label)[:32]}'")
    if text_arg:
        parts.append(f"input='{text_arg[:24]}'")
    return " ".join(parts)


def _action_homogeneity_key(entry: dict[str, Any]) -> str:
    """Groups consecutive homogeneous steps (e.g. repeated scrolls, waits, or polling taps)."""
    pkg = str(entry.get("pkg") or "")
    act = entry.get("action") if isinstance(entry.get("action"), dict) else {}
    act_type = str(act.get("type") or "")
    if act_type in ("scroll_node", "swipe_coord"):
        return f"{pkg}:scroll:{act.get('direction', 'swipe')}"
    if act_type == "wait":
        return f"{pkg}:wait"
    return ""


def build_segment_capsule(segment: list[dict[str, Any]]) -> dict[str, Any]:
    """
    Compresses a contiguous slice of completed history steps into a 3-band ARTEMIS Segment Capsule:
    - Band 1 (Synopsis & structured facts): entry_state, exit_state, entities, failed_paths
    - Band 2 (Merged interval narrative): homogeneous runs merged, zero coordinates or stale `#id`s
    """
    if not segment:
        return {}
    start_step = int(segment[0].get("step") or 1)
    end_step = int(segment[-1].get("step") or start_step)
    entry_pkg = str(segment[0].get("pkg") or "unknown")
    exit_pkg = str(segment[-1].get("pkg") or entry_pkg)

    entities: list[str] = []
    failed_paths: list[str] = []
    intervals: list[dict[str, Any]] = []

    idx = 0
    n = len(segment)
    while idx < n:
        cur = segment[idx]
        h_key = _action_homogeneity_key(cur)
        run_end = idx
        if h_key:
            while run_end + 1 < n and _action_homogeneity_key(segment[run_end + 1]) == h_key:
                run_end += 1

        s_from = int(cur.get("step") or (idx + 1))
        s_to = int(segment[run_end].get("step") or s_from)
        run_slice = segment[idx : run_end + 1]

        # Collect concrete entities & failed paths across slice
        for item in run_slice:
            act = item.get("action") if isinstance(item.get("action"), dict) else {}
            for field_name in ("package", "uri", "text"):
                val = str(act.get(field_name) or "").strip()
                if val and val not in entities and len(entities) < 8:
                    entities.append(val[:40])
            ok = item.get("ok")
            changed = item.get("screen_changed")
            err = str(item.get("error_code") or item.get("fallback_reason") or "").strip()
            if ok is False or (changed is False and str(act.get("type")) not in ("wait", "list_packages")):
                desc = f"Step {item.get('step')} [{item.get('pkg')}] {_compact_action_target(act)}"
                if err:
                    desc += f" ({err})"
                else:
                    desc += " (界面无变化)"
                if desc not in failed_paths and len(failed_paths) < 6:
                    failed_paths.append(desc)

        if run_end > idx:
            count = run_end - idx + 1
            changed_cnt = sum(1 for x in run_slice if x.get("screen_changed"))
            target_desc = _compact_action_target(cur.get("action") or {})
            text = f"[{cur.get('pkg')}] 连续执行 {count} 次 {target_desc}（界面变化 {changed_cnt}/{count} 次）"
        else:
            act_desc = _compact_action_target(cur.get("action") or {})
            outcome_bits = [
                f"ok={cur.get('ok')}",
                f"via={cur.get('executor_actual') or cur.get('executor_requested') or 'auto'}",
                f"changed={cur.get('screen_changed')}",
            ]
            if cur.get("error_code"):
                outcome_bits.append(f"err={cur['error_code']}")
            rfl = sanitize_neutral_text(str(cur.get("reflection") or cur.get("thought") or ""), max_len=72)
            text = f"[{cur.get('pkg')}] {act_desc} -> {','.join(outcome_bits)}"
            if rfl:
                text += f" | 记录:{rfl}"

        intervals.append({"start_step": s_from, "end_step": s_to, "text": text})
        idx = run_end + 1

    return {
        "start_step": start_step,
        "end_step": end_step,
        "entry_state": entry_pkg,
        "exit_state": exit_pkg,
        "entities": entities,
        "failed_paths": failed_paths,
        "intervals": intervals,
    }


def compress_history_into_capsules(
    history: list[dict[str, Any]],
    existing_capsules: list[dict[str, Any]],
    *,
    active_keep: int = 6,
    min_chunk_steps: int = 4,
    max_capsules: int = 10,
) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """
    Folds verified older history turns into Segment Capsules once history grows past `active_keep + min_chunk_steps`,
    keeping recent `active_keep` turns verbatim while retaining long-horizon context across 100+ steps.
    """
    capsules = list(existing_capsules or [])
    items = list(history or [])

    while len(items) >= active_keep + min_chunk_steps:
        eligible_count = len(items) - active_keep
        chunk_len = min(eligible_count, 8)
        chunk = items[:chunk_len]
        # Only fold verified steps so the in-flight step stays in active history
        if not all(c.get("verified", True) for c in chunk):
            break
        cap = build_segment_capsule(chunk)
        if cap:
            capsules.append(cap)
        items = items[chunk_len:]

    # Era folding if capsules exceed max_capsules on 100+ step runs
    while len(capsules) > max_capsules and len(capsules) >= 2:
        c0, c1 = capsules[0], capsules[1]
        merged_era = {
            "start_step": c0.get("start_step"),
            "end_step": c1.get("end_step"),
            "entry_state": c0.get("entry_state"),
            "exit_state": c1.get("exit_state"),
            "entities": list(dict.fromkeys((c0.get("entities") or []) + (c1.get("entities") or [])))[:8],
            "failed_paths": list(dict.fromkeys((c0.get("failed_paths") or []) + (c1.get("failed_paths") or [])))[:6],
            "intervals": ((c0.get("intervals") or []) + (c1.get("intervals") or []))[-8:],
        }
        capsules = [merged_era] + capsules[2:]

    return items, capsules


def format_capsules_for_prompt(capsules: list[dict[str, Any]]) -> str:
    if not capsules:
        return ""
    lines: list[str] = []
    for cap in capsules:
        hdr = (
            f"• Steps {cap.get('start_step')}–{cap.get('end_step')} "
            f"({cap.get('entry_state')} -> {cap.get('exit_state')})"
        )
        if cap.get("entities"):
            hdr += f" | 涉及实体: {', '.join(cap['entities'][:5])}"
        lines.append(hdr)
        for iv in (cap.get("intervals") or [])[:6]:
            s1, s2 = iv.get("start_step"), iv.get("end_step")
            prefix = f"  [{s1}]" if s1 == s2 else f"  [{s1}-{s2}]"
            lines.append(f"{prefix} {iv.get('text')}")
        if cap.get("failed_paths"):
            lines.append(f"  [已尝试未生效路径] {'; '.join(cap['failed_paths'][:3])}")
    return "\n".join(lines)


# ==================== Historical dHash / TreeHash Loop Detector ====================


def update_screen_ledger_and_detect_revisit(
    ledger: list[dict[str, Any]],
    *,
    step_no: int,
    obs: ObservationEnvelope,
    last_history_entry: dict[str, Any] | None,
    dhash_max_distance: int = 4,
    max_ledger_entries: int = 60,
) -> tuple[list[dict[str, Any]], str]:
    """
    Records compact perceptual screen fingerprints (`tree_hash` + 64-bit `visual_hash` dHash)
    and checks if the agent returned to a non-adjacent earlier screen state (loop / revisit hint).
    """
    updated = list(ledger or [])

    # Attach the action taken on the previous recorded ledger frame
    if updated and last_history_entry and updated[-1].get("action_taken") is None:
        act = last_history_entry.get("action") or {}
        updated[-1]["action_taken"] = _compact_action_target(act)
        updated[-1]["outcome"] = (
            f"ok={last_history_entry.get('ok')}, changed={last_history_entry.get('screen_changed')}"
        )

    hint = ""
    # Check non-adjacent historical frames (step_no - entry.step >= 2) to detect A -> B -> A cycles
    for entry in reversed(updated):
        prev_step = int(entry.get("step") or 0)
        if step_no - prev_step < 2:
            continue
        same_pkg = bool(obs.pkg and entry.get("pkg") == obs.pkg)
        tree_match = (
            obs.node_count > 0
            and bool(obs.tree_hash)
            and obs.tree_hash == entry.get("tree_hash")
        )
        dhash_dist = (
            hamming_hex64(obs.visual_hash, str(entry.get("visual_hash") or ""))
            if (same_pkg and obs.visual_hash and entry.get("visual_hash"))
            else 64
        )
        if tree_match or dhash_dist <= dhash_max_distance:
            match_kind = "UI语义树完全相同" if tree_match else f"视觉dHash高度相似(距离={dhash_dist})"
            prev_act = entry.get("action_taken") or "观察"
            prev_out = entry.get("outcome") or "未知"
            hint = (
                f"当前画面与第 {prev_step} 步 [{entry.get('pkg')}] {match_kind}；"
                f"当时曾执行 `{prev_act}` ({prev_out})。若非计划内轮询，请更换新入口避免回环。"
            )
            break

    if obs.tree_hash or obs.visual_hash:
        updated.append(
            {
                "step": step_no,
                "pkg": obs.pkg,
                "activity": obs.activity,
                "tree_hash": obs.tree_hash,
                "visual_hash": obs.visual_hash,
                "action_taken": None,
                "outcome": None,
            }
        )
    if len(updated) > max_ledger_entries:
        updated = updated[-max_ledger_entries:]

    return updated, hint


# ==================== Persistent Execution Incident Ledger ====================


def update_execution_incident(
    current_incident: dict[str, Any] | None,
    *,
    step_no: int,
    last_step: RpcExecutionResult,
    screen_changed: bool,
    last_action: dict[str, Any] | None,
    is_observe_only: bool,
) -> dict[str, Any] | None:
    """
    Maintains ARTEMIS-style persistent execution incidents:
    Opened when PreExecutionSafetyNet intercepts an action (`SAFETY_NET_*`) or an action fails,
    and kept visible in the Operator's context with consecutive failure count until a subsequent
    mutating action succeeds.
    """
    err_code = str(last_step.error_code or "").strip()
    # A changed screen or a transport-level success does not prove that a
    # submitted write took effect. A later batch step can also have a stale ref.
    uncertain = (
        last_step.delivery_state == "dispatched_unverified"
        or err_code == "DISPATCHED_UNVERIFIED_DISCONNECT"
    )
    if is_observe_only and not uncertain:
        return current_incident

    safety_category = {
        "SAFETY_NET_OCCUPIED": "safety_net_occupied",
        "STALE_SNAPSHOT": "safety_net_occupied",
        "SAFETY_NET_DISAPPEARED": "safety_net_disappeared",
        "STALE_REF": "safety_net_disappeared",
        "AMBIGUOUS_TARGET": "ambiguous_target",
        "PIXEL_SAFETY_NET_CHANGED": "pixel_safety_net_changed",
    }.get(err_code)
    is_safety_net_intercept = (
        safety_category is not None
        or err_code.startswith("SAFETY_NET_")
        or err_code in ("TOGGLE_STATE_UNCHANGED", "STALE_GENERATION")
        or last_step.executor_actual in ("safety_net", "pixel_safety_net", "fence", "rpc_fence")
    )
    act_type = str((last_action or {}).get("type") or "")
    # A wait, a read or a pre-dispatch rejection cannot verify a prior write.
    if (
        not uncertain
        and (current_incident or {}).get("category") == "dispatched_unverified"
        and (last_step.delivery_state == "not_dispatched" or act_type in ("wait", "list_packages"))
    ):
        return current_incident
    progressed = screen_changed or act_type in ("", "wait", "list_packages")
    if not uncertain and last_step.ok and not is_safety_net_intercept and progressed:
        return None

    prev_count = int((current_incident or {}).get("consecutive_failures") or 0)
    opened_step = int((current_incident or {}).get("opened_step") or step_no)
    failed_list = list((current_incident or {}).get("failed_actions") or [])
    act_summary = _compact_action_target(last_action or {})
    if act_summary and act_summary not in failed_list:
        failed_list.append(act_summary)

    category = safety_category or ("action_error" if not last_step.ok else "no_ui_effect")
    if uncertain:
        category = "dispatched_unverified"

    return {
        "opened_step": opened_step,
        "latest_step": step_no,
        "consecutive_failures": prev_count + 1,
        "category": category,
        "error_code": err_code or last_step.fallback_reason or "NO_EFFECT",
        "detail": (last_step.detail or "")[:180],
        "failed_actions": failed_list[-4:],
    }


def format_execution_incident(incident: dict[str, Any] | None) -> str:
    if not incident:
        return ""
    cat = incident.get("category")
    err = incident.get("error_code")
    cnt = incident.get("consecutive_failures", 1)
    detail = incident.get("detail") or ""
    tried = ", ".join(incident.get("failed_actions") or [])
    guidance = ""
    if cat == "safety_net_occupied":
        guidance = "端侧执行前安全网检测到新弹窗或前台切换遮挡了原目标，请先处理当前顶层弹窗或核对前台应用！"
    elif cat == "safety_net_disappeared":
        guidance = "端侧检测到原目标控件已消失或快照引用失效（STALE_REF），禁止按旧坐标盲点，请基于最新 UI 树重新定位！"
    elif cat == "ambiguous_target":
        guidance = "选择器同时命中了多个独立控件（AMBIGUOUS_TARGET），请使用最新 UI 树中的精确 node_id、res_id 或显式指定 selector.index 消歧！"
    elif cat == "pixel_safety_net_changed":
        guidance = "空无障碍树落点像素终审检测到点击区域画面在决策期间已突变（可能有新消息/弹窗顶入），请基于最新截图重新选点！"
    elif cat == "dispatched_unverified":
        guidance = "上一步不可逆/非幂等动作可能已投递到设备但结果未确认（retry_disposition=unsafe），严禁盲目重复点击或重发，请先核查当前画面确认是否已生效！"
    elif cat == "checker_rejected":
        guidance = "独立终审 Checker 核验发现任务目标尚未在当前屏幕上真正闭环，请按终审缺失项补齐最后操作！"
    else:
        guidance = "前序动作未生效，请勿原样重试已失败路径，改用其他控件、物理 ESP32 或回退重进。"
    return (
        f"连续受阻 {cnt} 次 (起始第 {incident.get('opened_step')} 步, 类型={cat}, 代码={err})"
        + (f" | 详情: {detail}" if detail else "")
        + (f" | 已受阻动作: [{tried}]" if tried else "")
        + f" -> {guidance}"
    )


# ==================== Read-Only Exit Checker Prompt ====================

EXIT_CHECKER_SYSTEM_PROMPT = """你是 TouchLink · 灵指的独立只读终审员（Read-Only Exit Checker）。
执行器（Operator）声称任务已完成并请求退出。你必须仅依据当前屏幕客观状态（UI 树、截图、最近 Toast、系统反馈事件）与已提取数据，独立审计用户的【原始任务目标】是否真正达成。

审计铁律：
1. 不要轻信执行器自己的主观总结；重点检查“最后一跳是否真的落地”（例如：要求发消息时，输入框里是否还残留未发送草稿、是否只是填了字还没点发送；要求打开某设置/查询某数值时，屏幕上或 extracted_data 里是否有真实观测依据）。
2. 若目标已客观达成，返回 `"verdict": "pass"`。
3. 若目标尚未完成或缺少关键收尾步骤，返回 `"verdict": "incomplete"`，并在 `"missing"` 中简洁指出还差哪一步具体操作（不超过 60 字）。

严格只输出单个 JSON 对象：
{
  "verdict": "pass" | "incomplete",
  "reason": "客观核验依据（不超过 50 字）",
  "missing": "若 incomplete，指出还需补做的具体动作；若 pass 传空字符串"
}
"""
