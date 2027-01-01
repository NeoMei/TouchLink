from __future__ import annotations

from typing import Any

from pydantic import BaseModel, Field, StrictBool, StrictInt


class UiNode(BaseModel):
    id: int = 0
    cls: str = ""
    res: str = ""
    text: str = ""
    desc: str = ""
    hint: str = ""
    state_desc: str = ""
    bounds: list[int] = Field(default_factory=lambda: [0, 0, 0, 0])
    flags: list[str] = Field(default_factory=list)
    can_scroll: list[str] = Field(default_factory=list)
    win: str = ""
    parent: int | None = None
    depth: int = 0
    src: str = "a11y"

    @property
    def center(self) -> tuple[int, int]:
        if len(self.bounds) != 4:
            return (500, 500)
        return ((self.bounds[0] + self.bounds[2]) // 2, (self.bounds[1] + self.bounds[3]) // 2)


class ObservationEnvelope(BaseModel):
    ts_ms: int = 0
    snapshot_id: str = ""
    pkg: str = ""
    activity: str = ""
    screen_w: int = 1080
    screen_h: int = 2400
    rotation: int = 0
    tree_hash: str = ""
    node_count: int = 0
    truncated_nodes: int = 0
    loading: bool = False
    ime_visible: bool = False
    ime_bounds: list[int] | None = None
    window_count: int = 1
    nodes: list[UiNode] = Field(default_factory=list)
    recent_toasts: list[str] = Field(default_factory=list)
    last_action_events: list[str] = Field(default_factory=list)
    ui_diff: dict[str, Any] | None = None
    screenshot_b64: str | None = None
    screenshot_source: str = "none"
    screenshot_blocked: bool = False
    som_overlay: bool = False
    visual_hash: str = ""
    captured_at_ms: int = 0
    frame_age_ms: int = 0
    frame_unchanged_after_action: bool = False
    crop_box: list[int] | None = None
    subtree_root_id: int | None = None
    safety_redacted: bool = False


class DeviceRegisterParams(BaseModel):
    device_id: str
    pool_name: str = "standard"
    device_type: str = ""  # phone | esp32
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
    protocol_version: str = "1.0"
    supported_methods: list[str] = Field(default_factory=list)
    firmware_version: str = ""
    reset_reason: str = ""
    min_free_heap: int = -1
    largest_dma_block: int = -1
    psram_free: int = -1
    wifi_channel: int = 0
    wifi_disconnects: int = 0
    cmd_executed: int = -1
    cmd_errors: int = -1
    cmd_max_us: int = -1


class DeviceHeartbeatParams(BaseModel):
    # Absent fields mean unknown, never a healthy receiver.
    wechat_listener_enabled: StrictBool | None = None
    wechat_listener_connected: StrictBool | None = None
    wechat_window_ocr: StrictBool | None = None
    wechat_unlocked: StrictBool | None = None
    wechat_patrol_age_ms: StrictInt | None = None
    wechat_scan_age_ms: StrictInt | None = None
    foreground_pkg: str = ""
    a11y_enabled: bool = False
    capabilities: list[str] = Field(default_factory=list)
    esp32_ready: bool = False
    esp32_touch_ready: bool = False
    esp32_battery: int = -1
    phone_battery: int = -1
    screen_on: bool = True
    paused: bool = False
    active_task_id: str | None = None
    uptime_s: int = -1
    min_free_heap: int = -1
    largest_dma_block: int = -1
    psram_free: int = -1
    wifi_channel: int = 0
    wifi_disconnects: int = 0
    cmd_executed: int = -1
    cmd_errors: int = -1
    cmd_max_us: int = -1
    rssi: int = 0
    firmware_version: str = ""


class DeviceEventPush(BaseModel):
    type: str
    ts_ms: int = 0
    payload: dict[str, Any] = Field(default_factory=dict)


class RpcExecutionResult(BaseModel):
    ok: bool = False
    executor_actual: str = ""
    fallback_reason: str = ""
    error_code: str = ""
    delivery_state: str = ""
    retry_disposition: str = ""
    expect_met: bool | None = None
    detail: str = ""
    latency_ms: int = 0
    data: dict[str, Any] | None = None
    steps: list[dict[str, Any]] = Field(default_factory=list)
    pages_visited: int = 0
    item_count: int = 0
    stop_reason: str = ""
    items: list[dict[str, Any]] = Field(default_factory=list)
    observation: ObservationEnvelope | None = None
