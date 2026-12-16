from __future__ import annotations

from typing import Any

from pydantic import BaseModel, Field


class UiNode(BaseModel):
    id: int = 0
    cls: str = ""
    res: str = ""
    text: str = ""
    desc: str = ""
    bounds: list[int] = Field(default_factory=lambda: [0, 0, 0, 0])
    flags: list[str] = Field(default_factory=list)
    win: str = ""

    @property
    def center(self) -> tuple[int, int]:
        if len(self.bounds) != 4:
            return (500, 500)
        return ((self.bounds[0] + self.bounds[2]) // 2, (self.bounds[1] + self.bounds[3]) // 2)


class ObservationEnvelope(BaseModel):
    ts_ms: int = 0
    pkg: str = ""
    activity: str = ""
    screen_w: int = 1080
    screen_h: int = 2400
    tree_hash: str = ""
    node_count: int = 0
    ime_visible: bool = False
    ime_bounds: list[int] | None = None
    window_count: int = 1
    nodes: list[UiNode] = Field(default_factory=list)
    screenshot_b64: str | None = None
    screenshot_source: str = "none"
    screenshot_blocked: bool = False
    som_overlay: bool = False
    visual_hash: str = ""


class DeviceRegisterParams(BaseModel):
    device_id: str
    pool_name: str = "standard"
    model: str = ""
    android_api: int = 0
    screen_w: int = 1080
    screen_h: int = 2400
    capabilities: list[str] = Field(default_factory=list)
    installed_packages: list[str] = Field(default_factory=list)
    esp32_ready: bool = False
    esp32_touch_ready: bool = False
    esp32_battery: int = -1
    phone_battery: int = -1
    app_version: str = ""


class DeviceHeartbeatParams(BaseModel):
    foreground_pkg: str = ""
    a11y_enabled: bool = False
    capabilities: list[str] = Field(default_factory=list)
    esp32_ready: bool = False
    esp32_touch_ready: bool = False
    esp32_battery: int = -1
    phone_battery: int = -1
    screen_on: bool = True
    active_task_id: str | None = None


class DeviceEventPush(BaseModel):
    type: str
    ts_ms: int = 0
    payload: dict[str, Any] = Field(default_factory=dict)


class RpcExecutionResult(BaseModel):
    ok: bool = False
    executor_actual: str = ""
    fallback_reason: str = ""
    detail: str = ""
    latency_ms: int = 0
    data: dict[str, Any] | None = None
    steps: list[dict[str, Any]] = Field(default_factory=list)
    observation: ObservationEnvelope | None = None
