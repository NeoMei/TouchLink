from __future__ import annotations

import pytest

from app.core.protocol import RpcExecutionResult
from app.gateway.ws_hub import RpcCallError
from app.handlers.agentic_memory import format_execution_incident, update_execution_incident
from app.scheduler.dispatcher import TaskDispatcher


class _FakeWsHub:
    def __init__(self, *, fail_first_disconnect: bool = True, reconnect_ok: bool = True) -> None:
        self.calls: list[tuple[str, str, dict]] = []
        self.fail_first_disconnect = fail_first_disconnect
        self.reconnect_ok = reconnect_ok

    def is_connected(self, device_id: str) -> bool:
        return True

    async def call_rpc(self, device_id: str, method: str, params: dict, timeout: float = 10.0) -> dict:
        self.calls.append((device_id, method, dict(params)))
        if self.fail_first_disconnect and len(self.calls) == 1:
            raise RpcCallError("Device disconnected mid-RPC", code=-32010)
        return {"ok": True, "executor_actual": "a11y"}

    async def wait_for_reconnect(self, device_id: str, grace: float) -> bool:
        return self.reconnect_ok


@pytest.mark.asyncio
async def test_dispatcher_refuses_blind_replay_on_non_idempotent_disconnect_but_allows_idempotent():
    hub_non_idem = _FakeWsHub()
    disp = TaskDispatcher(
        db=None,  # type: ignore[arg-type]
        ws_hub=hub_non_idem,  # type: ignore[arg-type]
        lease_backend=None,  # type: ignore[arg-type]
        handlers=None,  # type: ignore[arg-type]
        webhooks=None,  # type: ignore[arg-type]
        digest_service=None,  # type: ignore[arg-type]
    )

    # Non-idempotent action.exec (e.g. Send / Pay) -> MUST NOT replay on reconnect!
    res = await disp._call_rpc_with_grace(
        "dev-1",
        "task-1",
        "action.exec",
        {
            "action": {"type": "click_node", "selector": {"text": "发送"}},
            "policy": {"idempotent": False},
        },
        timeout_sec=10.0,
    )
    assert res["ok"] is False
    assert res["error_code"] == "DISPATCHED_UNVERIFIED_DISCONNECT"
    assert res["delivery_state"] == "dispatched_unverified"
    assert res["retry_disposition"] == "unsafe"
    assert len(hub_non_idem.calls) == 1

    # Idempotent observe.snapshot -> safe to replay after reconnect!
    hub_idem = _FakeWsHub()
    disp_idem = TaskDispatcher(
        db=None,  # type: ignore[arg-type]
        ws_hub=hub_idem,  # type: ignore[arg-type]
        lease_backend=None,  # type: ignore[arg-type]
        handlers=None,  # type: ignore[arg-type]
        webhooks=None,  # type: ignore[arg-type]
        digest_service=None,  # type: ignore[arg-type]
    )
    res_obs = await disp_idem._call_rpc_with_grace(
        "dev-1",
        "task-1",
        "observe.snapshot",
        {"include_tree": True},
        timeout_sec=10.0,
    )
    assert res_obs["ok"] is True
    assert len(hub_idem.calls) == 2


def test_monotonic_device_generation_and_dispatched_unverified_incident_guidance():
    disp = TaskDispatcher(
        db=None,  # type: ignore[arg-type]
        ws_hub=None,  # type: ignore[arg-type]
        lease_backend=None,  # type: ignore[arg-type]
        handlers=None,  # type: ignore[arg-type]
        webhooks=None,  # type: ignore[arg-type]
        digest_service=None,  # type: ignore[arg-type]
    )
    first = disp._bump_device_generation("dev-1")
    assert first > 1100
    assert disp._bump_device_generation("dev-1") > first
    assert first <= disp._bump_device_generation("dev-2") < 2**53
    disp._device_generations.clear()
    assert disp._bump_device_generation("dev-1") > first

    inc = update_execution_incident(
        None,
        step_no=4,
        last_step=RpcExecutionResult(
            ok=False,
            executor_actual="dispatcher",
            error_code="DISPATCHED_UNVERIFIED_DISCONNECT",
            delivery_state="dispatched_unverified",
            retry_disposition="unsafe",
            detail="Disconnected mid-flight",
        ),
        screen_changed=False,
        last_action={"type": "click_node", "selector": {"text": "发送"}},
        is_observe_only=False,
    )
    assert inc is not None
    assert inc["category"] == "dispatched_unverified"
    msg = format_execution_incident(inc)
    assert "严禁盲目重复点击" in msg


@pytest.mark.parametrize("method", ["action.exec", "action.batch", "action.read_list", "unknown"])
@pytest.mark.parametrize("params", [{}, {"idempotent": True}, {"policy": {"idempotent": True}},
                                    {"steps": [{"policy": {"idempotent": False}}]}])
def test_writes_never_replay_on_lost_ack(method, params):
    assert not TaskDispatcher._is_disconnect_replay_safe(method, params)


@pytest.mark.parametrize("ok,code", [(True, ""), (False, "STALE_REF")])
def test_unverified_delivery_survives_changed_screen_and_wait(ok, code):
    def update(incident, action, **kwargs):
        return update_execution_incident(
            incident, step_no=5, last_step=RpcExecutionResult(executor_actual="a11y", **kwargs),
            screen_changed=True, last_action={"type": action}, is_observe_only=False,
        )

    incident = update(None, "click_node", ok=ok, error_code=code,
                      delivery_state="dispatched_unverified", retry_disposition="unsafe")
    assert incident and incident["category"] == "dispatched_unverified"
    assert "严禁盲目重复点击" in format_execution_incident(incident)
    assert update(incident, "wait", ok=True, delivery_state="not_dispatched") == incident
    blocked = update(incident, "click_node", ok=False, error_code="STALE_REF", delivery_state="not_dispatched")
    assert blocked == incident
    assert update(incident, "click_node", ok=True, delivery_state="dispatched_verified") is None
