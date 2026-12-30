from __future__ import annotations

from app.core.protocol import RpcExecutionResult
from app.handlers.agentic_memory import (
    format_execution_incident,
    update_execution_incident,
)


def test_execution_incident_handles_stale_ref_ambiguous_target_and_pixel_safety_net():
    # 1. STALE_REF maps to safety_net_disappeared with explicit anti-blind-click guidance
    inc_stale = update_execution_incident(
        None,
        step_no=3,
        last_step=RpcExecutionResult(
            ok=False,
            executor_actual="a11y",
            error_code="STALE_REF",
            fallback_reason="a11y_stale_ref",
            detail="Snapshot node #9 disappeared",
        ),
        screen_changed=False,
        last_action={"type": "click_node", "selector": {"node_id": 9, "text": "确定"}},
        is_observe_only=False,
    )
    assert inc_stale is not None
    assert inc_stale["category"] == "safety_net_disappeared"
    assert inc_stale["error_code"] == "STALE_REF"
    formatted_stale = format_execution_incident(inc_stale)
    assert "STALE_REF" in formatted_stale
    assert "最新 UI 树" in formatted_stale

    # 2. AMBIGUOUS_TARGET maps to ambiguous_target with selector disambiguation guidance
    inc_amb = update_execution_incident(
        inc_stale,
        step_no=4,
        last_step=RpcExecutionResult(
            ok=False,
            executor_actual="a11y",
            error_code="AMBIGUOUS_TARGET",
            fallback_reason="a11y_ambiguous_target",
            detail="Selector matched 3 distinct controls",
        ),
        screen_changed=False,
        last_action={"type": "click_node", "selector": {"text": "关注"}},
        is_observe_only=False,
    )
    assert inc_amb is not None
    assert inc_amb["category"] == "ambiguous_target"
    assert inc_amb["consecutive_failures"] == 2
    formatted_amb = format_execution_incident(inc_amb)
    assert "AMBIGUOUS_TARGET" in formatted_amb
    assert "selector.index" in formatted_amb

    # 3. PIXEL_SAFETY_NET_CHANGED maps to pixel_safety_net_changed with re-observe guidance
    inc_pix = update_execution_incident(
        None,
        step_no=5,
        last_step=RpcExecutionResult(
            ok=False,
            executor_actual="pixel_safety_net",
            error_code="PIXEL_SAFETY_NET_CHANGED",
            fallback_reason="pixel_safety_net_changed",
            detail="Local 64x64 target patch changed before tap",
        ),
        screen_changed=False,
        last_action={"type": "tap_coord", "x": 500, "y": 600},
        is_observe_only=False,
    )
    assert inc_pix is not None
    assert inc_pix["category"] == "pixel_safety_net_changed"
    formatted_pix = format_execution_incident(inc_pix)
    assert "像素终审" in formatted_pix
    assert "最新截图" in formatted_pix

    # 4. Subsequent successful mutating action clears the incident
    cleared = update_execution_incident(
        inc_pix,
        step_no=6,
        last_step=RpcExecutionResult(ok=True, executor_actual="a11y"),
        screen_changed=True,
        last_action={"type": "tap_coord", "x": 500, "y": 600},
        is_observe_only=False,
    )
    assert cleared is None
