# TouchLink（灵指）— 多租户混合执行手机 Agent 平台系统设计文档

> **目标**：把当前纯视觉 + ESP32 屏幕操控的 [android_agent](../android_agent) 升级为**多租户、多应用组中控 Server 驱动的混合执行平台**——85%+ 日常操作通过端侧原生 Intent / AccessibilityService 语义树高效完成，仅在受限控件、强风控 App 或无障碍失效时自动降级到 [esp_agent](../esp_agent)（ESP32-S3 BLE 硬件 HID），形成“**任务下发 → 混合执行 → 结构化回传 → 服务端分析 → 下一跳决策**”的完整闭环。

---

## 1. 设计目标与核心原则

### 1.1 核心目标
1. **效率质变**：优先用原生 Intent 直达页面 + 精简 UI 树文本（2–5KB）+ 节点直点/直填中文，告别每一步都截屏上传 VLM 再猜坐标的低效循环。
2. **无缝硬件兜底**：保留现有 [esp_agent](../esp_agent) 固件零重构，当无障碍点击无响应、遇到安全键盘/自绘 Canvas/游戏或命中强风控 App 策略时，无缝路由到 ESP32 BLE HID（系统识别为真实物理触摸屏与键盘）。
3. **多租户与多应用组（AppGroup）隔离**：Server 支持多个业务系统/租户接入，不同应用组拥有独立的执行策略、设备池筛选标签、信息解析器（规则状态机 / 文本 LLM / 视觉 VLM）与回调通知机制。
4. **端云协同降往返**：支持**单步原子 RPC**与**端侧复合宏（Batch）**双粒度下发，常规路径在手机端一次跑完再回传结构化结果，降低公网 RTT 与服务端并发开销。
5. **平滑演进**：保留现有 [android_agent](../android_agent) 的本地调试模式，可一键切换“Server 托管模式 / 本地独立模式”。

### 1.2 非目标（一期不做）
- 一期**不强依赖 Shizuku / Root**（避免无 Root 手机重启后反复无线配对的运维负担；架构预留 `shizuku` 能力标签与执行器接口，二期按需接入虚拟屏并发）。
- 一期**不改动 ESP32-S3 固件核心协议**（复用现有 [cmd_engine.c](../esp_agent/main/cmd_engine.c) 的 `tap_abs`、`swipe`、`key`、`text`、`media`、`ping`、`stop`）。

---

## 2. 总体系统架构

### 2.1 分层架构图

```mermaid
flowchart TB
    subgraph Callers["外部接入层 (多租户业务 App)"]
        AppA["业务 App A (Tenant 1 / 电商组)"]
        AppB["业务 App B (Tenant 1 / 社媒组)"]
        AppC["业务 App C (Tenant 2 / 金融风控组)"]
    end

    subgraph Server["多租户中控 Server (agent_server / FastAPI)"]
        GW["API Gateway & 租户鉴权"]
        Policy["AppGroup 策略中心与规则库"]
        Orch["编排与分析引擎 (状态机 / TextLLM / VLM)"]
        Sched["设备调度器 & 独占锁 Lease"]
        WSHub["Reverse WebSocket Hub (JSON-RPC 2.0)"]
        CB["Webhook 异步回调服务"]
        PG[("PostgreSQL (租户/策略/任务/审计)")]
        RD[("Redis (在线池/设备锁/队列)")]
    end

    subgraph StdPool["标准效率设备池 (capabilities: intent, a11y, esp32)"]
        Phone1["Android 节点 1 (android_agent)"]
        ESP1["ESP32-S3 HID 1 (兜底)"]
        Phone1 -- "BLE GATT/HID (仅降级触发)" --> ESP1
    end

    subgraph CleanPool["纯净硬件设备池 (capabilities: esp32_only, media_projection)"]
        Phone2["Android 纯净机 2 (关闭无障碍/Shizuku)"]
        ESP2["ESP32-S3 HID 2 (主力)"]
        Phone2 -- "BLE GATT/HID (全程硬件输入)" --> ESP2
    end

    AppA & AppB & AppC -- "REST API (X-API-Key)" --> GW
    GW --> Policy
    GW --> Orch
    Orch <--> Policy
    Orch --> Sched
    Orch --> CB
    CB -. "HMAC Webhook 回调" .-> AppA & AppB & AppC
    Sched <--> RD
    Orch & Policy & GW <--> PG
    Sched --> WSHub
    Orch <--> WSHub

    Phone1 -- "Outbound WSS (反向长连接)" --> WSHub
    Phone2 -- "Outbound WSS (反向长连接)" --> WSHub
```

### 2.2 端云闭环时序图

```mermaid
sequenceDiagram
    participant Biz as 业务系统 (Tenant)
    participant Srv as 中控 Server (Orchestrator)
    participant Hub as WS Hub / Scheduler
    participant Dev as Android 执行节点
    participant ESP as ESP32-S3 HID

    Biz->>Srv: POST /api/v1/tasks (tenant, app_group, payload, callback_url)
    Srv-->>Biz: 202 Accepted (task_id)
    Srv->>Hub: 按 tenant + app_group.required_caps 申请空闲设备并加 Lease 锁
    Hub-->>Srv: 分配 device_id

    loop 直到任务完成 / 失败 / 人工介入
        Srv->>Dev: RPC action.batch 或 action.exec (附带 executor/fallback 策略)
        alt L1 原生 Intent / 系统 API
            Dev->>Dev: startActivity / DeepLink / Clipboard
        else L2 无障碍节点执行
            Dev->>Dev: AccessibilityService performAction + UI 树变更校验
            opt L2 点击失败或界面无变化且允许降级
                Dev->>ESP: BLE tap_abs / swipe / paste_text
                ESP-->>Dev: GATT ACK (ok: true)
            end
        else L3 强制硬件模式 (纯净池/风控包名)
            Dev->>ESP: BLE tap_abs / swipe / key
            ESP-->>Dev: GATT ACK
        end
        Dev-->>Srv: RPC Result + ObservationEnvelope (精简 UI 树 / 按需截图 / 降级原因)
        Srv->>Srv: AppGroupHandler 分析提取信息并更新 TaskContext
    end

    Srv->>Dev: RPC env.reset (回桌面 / 清剪贴板 / 复位态)
    Srv->>Hub: 释放设备 Lease 锁
    Srv->>Biz: POST callback_url (结构化结果 + 审计摘要 + HMAC 签名)
```

---

## 3. 多租户与“应用组（AppGroup）”领域模型

### 3.1 数据实体关系（ER 图）

```mermaid
erDiagram
    TENANT ||--o{ APP_GROUP : "owns"
    TENANT ||--o{ DEVICE : "dedicated_pool (nullable)"
    TENANT ||--o{ TASK : "submits"
    APP_GROUP ||--o{ TASK : "configures"
    DEVICE ||--o{ TASK : "executes"
    TASK ||--o{ TASK_STEP : "records"

    TENANT {
        uuid id PK
        string code UK
        string name
        string api_key_hash
        string webhook_secret
        string default_callback_url
        int max_concurrency
        string status
        timestamp created_at
    }

    APP_GROUP {
        uuid id PK
        uuid tenant_id FK
        string code
        string name
        jsonb target_packages
        jsonb required_capabilities
        jsonb policy_json
        string handler_type
        jsonb handler_config_json
        int default_max_steps
        int step_timeout_ms
        boolean enabled
    }

    DEVICE {
        string id PK
        uuid tenant_id FK
        string pool_name
        string token_hash
        string model_name
        int screen_w
        int screen_h
        jsonb capabilities
        jsonb supported_app_groups
        string status
        string foreground_pkg
        int phone_battery
        int esp32_battery
        boolean esp32_touch_ready
        timestamp last_heartbeat_at
    }

    TASK {
        uuid id PK
        uuid tenant_id FK
        uuid app_group_id FK
        string external_ref_id
        string assigned_device_id FK
        int priority
        string status
        jsonb input_payload
        jsonb context_state
        jsonb output_result
        string callback_url
        int step_count
        int max_steps
        string error_code
        string error_message
        timestamp created_at
        timestamp started_at
        timestamp finished_at
    }

    TASK_STEP {
        uuid id PK
        uuid task_id FK
        int step_no
        string rpc_method
        jsonb request_json
        string executor_requested
        string executor_actual
        string fallback_reason
        string status
        int latency_ms
        jsonb observation_summary
        string screenshot_ref
        jsonb analysis_decision
        timestamp created_at
    }
```

### 3.2 `AppGroup.policy_json` 策略配置规范

每个应用组通过声明式策略控制**设备池选型、执行层级、降级阈值、观察模式与风控清理**，无需修改手机端代码：

```json
{
  "required_capabilities": ["intent", "a11y"],
  "preferred_capabilities": ["esp32_touch"],
  "executor_priority": ["intent", "a11y", "esp32"],
  "esp32_only_packages": ["com.icbc", "com.eg.android.AlipayGphone.security"],
  "auto_fallback_to_esp32": true,
  "verify_ui_change_ms": 380,
  "observe_mode": "ui_tree_first",
  "screenshot_on_fallback": true,
  "max_nodes": 120,
  "human_jitter_ms": [80, 260],
  "cleanup_on_finish": {
    "go_home": true,
    "clear_clipboard": true,
    "release_ble": true
  },
  "privacy": {
    "mask_password_nodes": true,
    "allowed_notif_packages": ["com.example.targetapp"]
  }
}
```

> [!TIP]
> **纯净硬件池隔离策略**：对于强风控的银行/政务类应用组，只需把 `required_capabilities` 设为 `["esp32_touch", "clean_os"]`，`executor_priority` 设为 `["esp32"]`，`observe_mode` 设为 `"vision_only"`。调度器会自动将任务派发给**未开启无障碍、未安装 Shizuku 的纯净机 + ESP32**，彻底避免全局无障碍风控检测。

### 3.3 多租户与并发隔离规则
1. **租户鉴权与配额**：所有业务 API 校验 `X-API-Key`（数据库仅存 SHA-256 哈希），并通过 Redis 计数器限制该租户的并发执行任务数（`max_concurrency`）。
2. **设备池归属**：`device.tenant_id` 非空表示**租户专属独享机**；为空表示**公共共享设备池**（由平台按优先级分配）。
3. **物理设备独占锁（Lease）**：调度器选中空闲设备后，原子写入 Redis 锁 `SET device:lease:{device_id} {task_id} NX EX 45`，任务执行期间由后台协程每 15s 续租，任务结束/异常/断连后立即释放，杜绝两个应用组抢同一块屏幕。
4. **跨租户状态清理**：任意任务结束或失败，Server 强制下发 `env.reset`（回桌面 + 清空剪贴板 + ESP32 释放所有 HID 状态），防止剪贴板敏感数据或残留界面泄漏给下一个租户。

---

## 4. 端云通信协议规范（Reverse WebSocket + JSON-RPC 2.0）

### 4.1 连接建立、鉴权与保活
- **Endpoint**：`wss://{server_host}/ws/v1/device?device_id={device_id}`
- **Headers**：
  - `Authorization: Bearer {device_token}`
  - `X-Protocol-Version: 1.0`
- **建连握手**：连接建立后 5 秒内，手机端必须发送 `device.register`，Server 校验通过后回执注册结果并将设备置为 `idle`。
- **心跳机制**：手机端每 15 秒发送 `device.heartbeat`；Server 45 秒未收到心跳则判定 `offline`，立即中止该设备占用任务并按策略重试或报警。
- **断线重连**：手机端采用指数退避（1s → 2s → 4s → 8s → 最大 30s + 随机抖动），网络恢复后自动重连并重新注册。

### 4.2 统一信封格式

```json
// Request (Server -> Device 或 Device -> Server)
{
  "jsonrpc": "2.0",
  "id": "req_01J9X...",          // Notification(事件推送/心跳) 可省略 id
  "method": "action.exec",
  "params": { ... }
}

// Success Response
{
  "jsonrpc": "2.0",
  "id": "req_01J9X...",
  "result": { ... }
}

// Error Response
{
  "jsonrpc": "2.0",
  "id": "req_01J9X...",
  "error": {
    "code": -32010,
    "message": "ESP32 BLE not connected",
    "data": { "retryable": true, "executor": "esp32" }
  }
}
```

### 4.3 完整 RPC 方法清单

#### A. 设备上报（Device → Server）

| Method | 类型 | 参数与作用 |
| :--- | :--- | :--- |
| `device.register` | Request | 上报 `device_id`, `model`, `android_api`, `screen_w`, `screen_h`, `capabilities[]`, `esp32_state`, `esp32_touch_ready`, `esp32_battery`, `app_version` |
| `device.heartbeat` | Notification | 每 15s 上报 `foreground_pkg`, `a11y_enabled`, `esp32_ready`, `esp32_touch_ready`, `esp32_battery`, `phone_battery`, `screen_on`, `active_task_id` |
| `event.push` | Notification | 异步事件推送：`NOTIFICATION_RECEIVED`, `FOREGROUND_CHANGED`, `ESP32_STATE_CHANGED`, `A11Y_STATE_CHANGED`, `HUMAN_STOP_TRIGGERED` |

#### B. 服务端指令（Server → Device）

| Method | 核心参数 | 作用与返回值 |
| :--- | :--- | :--- |
| `observe.snapshot` | `include_tree`, `include_screenshot`, `screenshot_quality`, `max_nodes` | 采集并返回标准化 `ObservationEnvelope` |
| `action.exec` | `task_id`, `step_id`, `executor` (`auto`/`intent`/`a11y`/`esp32`), `fallback` (`esp32`/`none`), `verify_change`, `action` | 执行单个原子动作，返回 `{ok, executor_actual, fallback_reason, latency_ms, observation}` |
| `action.batch` | `task_id`, `steps[]`, `stop_on_error`, `default_fallback`, `return_final_observe` | **端侧复合宏**：本地连续执行多步（含条件等待 `wait_node`），最后一次返回每步摘要 + 最终 `ObservationEnvelope` |
| `task.cancel` | `task_id`, `reason` | 立即取消端侧运行中的宏/动作，并向 ESP32 发 `stop` |
| `env.reset` | `go_home`, `clear_clipboard`, `release_ble` | 跨任务/跨租户状态清理 |

### 4.4 动作指令集（`action.type`）

所有屏幕坐标统一采用 **`0..1000` 归一化整数坐标**（左上 `0,0`，右下 `1000,1000`），与 [cmd_engine.c](../esp_agent/main/cmd_engine.c) 保持完全一致，消除不同分辨率手机的换算误差。

| 层级 | `action.type` | 参数 | 说明 |
| :--- | :--- | :--- | :--- |
| **L1 原生** | `open_app` | `package`, `activity?` | 直接通过 `PackageManager` 拉起目标 App，免找桌面图标 |
| **L1 原生** | `open_uri` | `uri`, `package?` | Deep Link / URL Scheme 直达具体业务页 |
| **L1 原生** | `global_action` | `act`: `home\|back\|recents\|notifications` | 优先 A11y 全局动作，无 A11y 时自动转 ESP32 `media` |
| **L1 原生** | `clipboard_set` / `clipboard_get` | `text?` | 读写系统剪贴板 |
| **L2 无障碍** | `click_node` | `selector` (`node_id`/`res_id`/`text`/`text_contains`/`desc`/`index`) | 优先节点 `ACTION_CLICK`，不可点则向上找可点父节点，再试坐标手势，最后按策略降级 ESP32 |
| **L2 无障碍** | `long_click_node` | `selector`, `ms?` | 节点长按，失败降级 ESP32 `long_press` |
| **L2 无障碍** | `set_text` | `selector?`, `text`, `clear_first`, `submit` | 直接 `ACTION_SET_TEXT` 注入中文/UTF-8；遇到密码框/禁用输入时降级 ESP32 `paste_text` |
| **L2 无障碍** | `scroll_node` | `selector?`, `direction`: `up\|down\|left\|right` | 滚动容器或执行滑动，失败降级 ESP32 `swipe` |
| **L2 无障碍** | `wait_node` | `selector`, `state`: `appear\|disappear`, `timeout_ms` | 端侧本地轮询等待元素出现/消失（宏执行提效利器） |
| **L2 无障碍** | `tap_coord` / `swipe_coord` | `x, y` / `x1, y1, x2, y2, ms` | 坐标手势（`executor=auto` 时 A11y 优先，失败降级 ESP32） |
| **L3 硬件** | `esp_tap` / `esp_double_tap` / `esp_long_press` | `x, y, ms?` | 强制直达 ESP32 BLE HID 绝对触控 |
| **L3 硬件** | `esp_swipe` / `esp_scroll` | `x1, y1, x2, y2, ms` / `v` | 强制直达 ESP32 BLE HID 滑动/滚轮 |
| **L3 硬件** | `esp_paste_text` / `esp_text` / `esp_key` | `text, submit` / `mod, code` | 硬件键盘输入（剪贴板+Ctrl+V 或直接 HID 按键） |

### 4.5 标准化回传包（`ObservationEnvelope`）

```json
{
  "ts_ms": 1797254400123,
  "pkg": "com.taobao.taobao",
  "activity": "com.taobao.search.sf.MainSearchResultActivity",
  "screen_w": 1080,
  "screen_h": 2400,
  "tree_hash": "a9f31c0b2e11",
  "node_count": 42,
  "nodes": [
    {
      "id": 12,
      "cls": "EditText",
      "res": "searchEdit",
      "text": "蓝牙耳机",
      "desc": "",
      "bounds": [140, 62, 780, 118],
      "flags": ["clickable", "editable"]
    },
    {
      "id": 13,
      "cls": "TextView",
      "res": "searchbtn",
      "text": "搜索",
      "desc": "",
      "bounds": [800, 62, 950, 118],
      "flags": ["clickable"]
    }
  ],
  "screenshot_b64": null,
  "screenshot_source": "none",
  "screenshot_blocked": false
}
```

---

## 5. Android 端侧升级设计（`android_agent`）

### 5.1 三层混合执行与自动降级状态机（`HybridActionRouter`）

```mermaid
stateDiagram-v2
    [*] --> CheckPolicy: 收到 action.exec / batch step
    CheckPolicy --> L3_ESP32: executor==esp32 或 命中风控包名 或 无A11y
    CheckPolicy --> L1_Intent: 动作属于 Intent/系统API
    CheckPolicy --> L2_A11y: 其余语义/坐标动作

    L1_Intent --> Done: 成功
    L1_Intent --> L3_ESP32: 失败且可降级 (如 global_action)
    L1_Intent --> Failed: 失败且不可降级

    L2_A11y --> VerifyChange: 执行节点操作/手势
    VerifyChange --> Done: performAction=true 且 UI树Hash变化 (或无需校验)
    VerifyChange --> CheckFallback: performAction=false 或 密码框拦截 或 UI无变化

    CheckFallback --> L3_ESP32: fallback==esp32 且 ESP32就绪 (取节点中心坐标)
    CheckFallback --> Failed: 不允许降级 或 ESP32未连接

    L3_ESP32 --> Done: BLE ACK ok=true (记录 fallback_reason)
    L3_ESP32 --> Failed: BLE 超时/断连
```

**降级原因枚举（回传给 Server 用于统计与策略自优化）**：
- `pkg_forced_esp32`：命中 AppGroup 强制硬件名单
- `a11y_disabled`：设备属于纯净池未开启无障碍
- `a11y_node_not_found`：语义节点缺失（如自绘 Canvas/游戏，需结合视觉坐标）
- `a11y_action_rejected`：`performAction` 返回 `false` 或目标为 `isPassword` 安全输入框
- `a11y_no_ui_change`：点击返回 `true` 但等待 `verify_ui_change_ms` 后 `tree_hash` 与前台窗口均无变化（典型被 `filterTouchesWhenObscured` 或防注入逻辑拦截）

### 5.2 精简 UI 树裁剪算法（`UiTreeExtractor`）
1. **过滤自身悬浮球**：跳过 `node.packageName == "com.touchlink.android"`，防止 Agent 误点自己的急停悬浮球。
2. **过滤不可见与屏幕外节点**：跳过 `!isVisibleToUser`、宽高 `<= 0` 或完全在屏幕外的节点。
3. **无意义容器折叠**：对于无 `text`、无 `contentDescription`、无 `viewIdResourceName` 且不可点击/不可编辑/不可滚动的布局容器，不输出该节点，直接递归提升其子节点。
4. **隐私脱敏**：若节点 `isPassword == true`，强制将 `text` 替换为 `"***"` 并打上 `password` 标记，绝不上传明文密码。
5. **坐标归一化**：将物理像素 `Rect` 线性映射到 `[0..1000]`，并计算确定性 `tree_hash`（基于包名 + 所有保留节点的 `cls/text/bounds` 做 SHA-1 前 12 位），用于无障碍点击后的有效性验证。
6. **上限保护**：默认最多输出 `max_nodes = 120` 个节点（优先保留可交互与含文本节点），单帧 JSON 控制在 2–5KB。

### 5.3 双轨按需截屏与 `FLAG_SECURE` 感知
- **轨道 1（优先，零弹窗）**：当 `AgentAccessibilityService` 已启用且手机为 Android 11+（API 30+）时，直接使用 `AccessibilityService.takeScreenshot(Display.DEFAULT_DISPLAY, ...)` 按需截屏——**无需用户每次重启授权 `MediaProjection`**！
- **轨道 2（纯净机兜底）**：对于未开启无障碍的 `clean_os` 纯净机，沿用现有 [ScreenCaptureManager.kt](../android_agent/app/src/main/java/com/espagent/android/capture/ScreenCaptureManager.kt) 的常驻 `MediaProjection` 会话。
- **`FLAG_SECURE` 检测**：若连续截屏均触发全黑帧检测，不再死等重试，直接返回 `screenshot_blocked = true`，由 Server 立刻触发 `human_intervention` 回调通知业务方人工接管。

### 5.4 Android 模块目录规划（在现有 `android_agent` 增量演进）

```text
android_agent/app/src/main/
├── AndroidManifest.xml                   # 新增 AccessibilityService、QUERY_ALL_PACKAGES、(可选)NotificationListener
├── res/xml/
│   └── accessibility_service_config.xml  # 无障碍配置：retrieveWindowContent + performGestures + takeScreenshot
└── java/com/espagent/android/
    ├── MainActivity.kt                   # 升级 UI：模式切换(Server托管/本地调试)、Server配置、A11y/BLE状态卡
    ├── agent/
    │   ├── AgentRuntime.kt               # 扩展 WS 连接态、A11y 态、当前任务状态流
    │   └── AgentForegroundService.kt     # 同时托管 Remote WS 模式与保留的 Local 调试模式
    ├── a11y/                             # [新增] 无障碍感知与执行
    │   ├── AgentAccessibilityService.kt  # 无障碍服务单例、窗口跟踪、API30+按需截屏
    │   └── UiTreeExtractor.kt            # 精简树提取、0..1000归一化、隐私脱敏、TreeHash
    ├── exec/                             # [新增] 三层混合执行器
    │   ├── ActionExecutor.kt             # 统一接口与结果模型
    │   ├── IntentExecutor.kt             # L1: open_app / open_uri / clipboard
    │   ├── A11yExecutor.kt               # L2: 节点选择器匹配、click/set_text/scroll/wait_node
    │   ├── Esp32Executor.kt              # L3: 封装现有 EspAgentBleClient 发送 HID 指令
    │   ├── HybridActionRouter.kt         # 路由决策 + UI变更校验 + 自动降级 ESP32
    │   └── BatchRunner.kt                # 端侧复合宏执行引擎（支持可中断取消）
    ├── net/                              # [新增] Reverse WebSocket 客户端
    │   ├── ProtocolModels.kt             # JSON-RPC 2.0 & ObservationEnvelope 编解码
    │   ├── ServerWsClient.kt             # OkHttp WebSocket 长连接、心跳、指数退避重连
    │   └── RpcDispatcher.kt              # 将 WS RPC 分发给 Router/Batch/Observer/Reset
    ├── ble/EspAgentBleClient.kt          # [保留微调] 暴露 hidReady/touchReady/batteryInt 状态流
    ├── capture/ScreenCaptureManager.kt   # [保留微调] 增加 on-demand 单次抓取与黑屏状态返回
    ├── overlay/FloatingBallController.kt # [保留] 一键物理急停同步触发 HUMAN_STOP_TRIGGERED
    ├── llm/VisionLlmClient.kt            # [保留] 供离线本地调试模式继续使用
    └── data/SettingsStore.kt             # [扩展] 持久化 Server URL、Device ID、Device Token、运行模式
```

---

## 6. 多租户中控 Server 架构设计（`agent_server`）

### 6.1 技术栈选型
- **Web / WebSocket**：Python 3.11+、`FastAPI` + `Uvicorn`（全异步 `asyncio`）。
- **ORM / 数据存储**：`SQLAlchemy 2.0 (async)` + `Pydantic v2`；生产默认 **PostgreSQL**，本地单机开发支持一键切换 **SQLite (`aiosqlite`)** 零依赖启动。
- **状态与调度**：抽象 `LockAndQueueBackend` 接口，生产使用 **Redis**（分布式设备锁、在线状态、任务队列），本地开发默认提供 **In-Memory Backend** 方便秒级联调。
- **LLM / VLM 适配器**：统一 `ModelClient`（兼容 OpenAI / GLM / Qwen / Gemini API），按 `AppGroup.handler_config_json` 灵活指定不同模型（文本步骤用轻量快模型，视觉兜底用 VLM）。

### 6.2 目录结构规划

```text
agent_server/
├── pyproject.toml
├── .env.example
├── alembic/                              # 数据库迁移
├── app/
│   ├── main.py                           # FastAPI 入口、生命周期、路由注册
│   ├── config.py                         # 环境变量与配置（DB/Redis/LLM/Webhook）
│   ├── db/
│   │   ├── session.py                    # Async SQLAlchemy Session
│   │   └── models.py                     # Tenant, AppGroup, Device, Task, TaskStep
│   ├── core/
│   │   ├── auth.py                       # Tenant API Key 校验 & Device Bearer Token 校验
│   │   ├── security.py                   # SHA-256 Token 哈希、Webhook HMAC-SHA256 签名
│   │   └── protocol.py                   # JSON-RPC 2.0 与 ObservationEnvelope Pydantic 模型
│   ├── gateway/
│   │   └── ws_hub.py                     # 手机端 Reverse WS 连接池、RPC Future 追踪、心跳超时巡检
│   ├── scheduler/
│   │   ├── backend.py                    # Lease 锁与队列抽象（RedisBackend / MemoryBackend）
│   │   └── dispatcher.py                 # 按租户配额 + 能力标签选机、独占加锁、后台任务 Worker
│   ├── handlers/                         # 核心：多应用组分析与闭环决策插件
│   │   ├── base.py                       # BaseAppGroupHandler 接口 & HandlerDecision
│   │   ├── registry.py                   # 按 handler_type / app_group.code 动态路由
│   │   ├── rule_fsm.py                   # 确定性状态机 + 节点文本提取（支持 Batch 宏）
│   │   ├── text_llm.py                   # 基于精简 UI 树文本的 LLM 决策与结构化抽取
│   │   ├── hybrid_vision.py              # 文本优先 → 自动按需截屏切 VLM + ESP32 兜底
│   │   └── llm_client.py                 # OpenAI 兼容 / Gemini 统一异步调用客户端
│   ├── callbacks/
│   │   └── webhook.py                    # 带指数重试与 HMAC 签名的租户回调投递器
│   └── api/
│       ├── v1/
│       │   ├── tenants.py                # 租户管理接口
│       │   ├── app_groups.py             # 应用组策略配置接口
│       │   ├── devices.py                # 设备注册签发 Token、设备池状态、远程急停
│       │   ├── tasks.py                  # 下发任务、查状态/步骤审计、取消、人工恢复
│       │   └── ws_device.py              # /ws/v1/device 反向长连接入口
│       └── deps.py
└── tests/
    ├── test_multi_tenant_isolation.py    # 租户隔离与并发配额测试
    ├── test_scheduler_capabilities.py    # 标准池 vs 纯净硬件池路由测试
    └── test_e2e_mock_device.py           # 模拟手机 WS 端完成全链路闭环（含 L2->L3 降级与 Webhook）
```

### 6.3 Server 核心业务 API 概览

| API | 鉴权 | 说明 |
| :--- | :--- | :--- |
| `POST /api/v1/tenants` | Admin Key | 创建租户并返回一次性的 `api_key` 与 `webhook_secret` |
| `POST /api/v1/app-groups` | Tenant Key | 注册/更新某应用组的策略 Profile、目标包名、Handler 配置 |
| `POST /api/v1/devices/provision` | Admin / Tenant Key | 预注册手机设备，签发 `device_token` 与归属池 (`pool_name`/`tenant_id`) |
| `GET /api/v1/devices` | Tenant Key | 查看可用设备池、在线状态、能力标签、当前占用与 ESP32 电量 |
| `POST /api/v1/tasks` | Tenant Key | 提交任务（支持 `external_ref_id` 幂等防重、指定 `app_group_code`、`input_payload`、`priority`、`callback_url`） |
| `GET /api/v1/tasks/{task_id}` | Tenant Key | 查询任务状态、累计提取的 `context_state`、`output_result` 与每步执行/降级审计 |
| `POST /api/v1/tasks/{task_id}/cancel` | Tenant Key | 取消排队中或执行中的任务（向手机下发 `task.cancel`） |
| `POST /api/v1/tasks/{task_id}/resume` | Tenant Key | 人工介入（如输入验证码/支付确认）完成后，通知 Server 恢复继续执行 |
| `WS /ws/v1/device` | Device Token | 手机端主动外连的 Reverse WebSocket 通道 |

### 6.4 服务端“反馈分析 → 下一跳决策”插件接口

为了让不同应用组灵活接入不同业务逻辑，Server 通过 `BaseAppGroupHandler` 解耦编排层：

```python
class HandlerDecision(BaseModel):
    kind: Literal["exec", "batch", "observe", "complete", "fail", "human_intervention"]
    directive: dict | None = None          # 下发给手机的 action.exec / action.batch 参数
    context_patch: dict = {}               # 本步分析出的增量信息，合并写入 task.context_state
    output_result: dict | None = None      # kind == "complete" 时回传给租户的结构化业务结果
    reason: str = ""

class BaseAppGroupHandler(ABC):
    @abstractmethod
    async def on_start(self, task: TaskCtx, group: AppGroupCfg) -> HandlerDecision: ...

    @abstractmethod
    async def on_observation(
        self, task: TaskCtx, group: AppGroupCfg,
        obs: ObservationEnvelope, last_step: StepResult
    ) -> HandlerDecision: ...
```

**典型应用组复用模式**：
1. **数据采集/信息查询类应用组**：`on_start` 直接下发一段 `action.batch`（打开 App → 跳转目标页 → 输入关键词 → 搜索）；`on_observation` 用规则选择器从回传的精简 UI 树里直接解析列表/状态写入 `context_patch`，如需翻页则下发下一次 `scroll_node + observe`，翻完后 `complete(output_result)` 触发 Webhook！
2. **动态交互/长尾流程类应用组**：`HybridVisionHandler` 优先把精简 UI 树喂给轻量文本 LLM；当发现 `node_count < 5` 或上一步出现 `a11y_no_ui_change` 时，自动向手机发 `observe.snapshot(include_screenshot=True)` 并切换到 VLM + `executor="esp32"` 破局。

---

### 6.5 首批实战业务场景设计：微信 + 抖音定期新消息巡检与邮件汇总

针对你的核心落地场景——**“定期巡检微信和抖音，发现新消息后整理并发送汇总邮件”**，我们在多租户 Server 中补充 3 个通用业务组件（所有租户与应用组均可复用）：

1. **定时巡检调度器（`ScheduledJob` + `CronScheduler`）**
   - 表结构 `scheduled_jobs`：关联 `tenant_id`、多个待巡检的 `app_group_codes`（例如 `["wechat_msg_check", "douyin_msg_check"]`）、周期 `interval_seconds`（如 `600` 秒）、是否启用、最近一次巡检时间、邮件接收地址与主题模板。
   - 到点后自动按序为该租户创建一批巡检 `Task`（绑定同一个 `digest_batch_id`），等该批次内所有 App 巡检完成后触发聚合汇总。
2. **微信 / 抖音双应用组 Handler（`WeChatMsgHandler` & `DouyinMsgHandler`）**
   - **`wechat_msg_check`（`com.tencent.mm`）**：
     - Step 1：下发 `action.batch` —— L1 `open_app("com.tencent.mm")` → L2 `wait_node` 确认进入主界面 → 点击底部 `"微信"` Tab（如不在消息页）→ 回传精简 UI 树。
     - Step 2：Server 解析聊天列表中的未读会话（红点/未读数字 + 联系人名 + 预览摘要 + 时间）；若配置 `open_unread_chats=true`，可进一步下发进入未读会话抓取最新多条消息正文后返回（点不动时自动降级 ESP32 硬件点击）。
   - **`douyin_msg_check`（`com.ss.android.ugc.aweme`）**：
     - Step 1：下发 `action.batch` —— L1 `open_app("com.ss.android.ugc.aweme")` → 等待加载 → L2 点击底部 `"消息"` Tab（抖音首页为全屏视频，若无障碍点击被拦则自动按坐标降级到 **ESP32 BLE HID**）→ 回传消息列表 UI 树。
     - Step 2：Server 解析未读私信/互动提醒；同样支持按需点进未读会话读取详情，支持视觉兜底（`HybridVisionHandler`）应对自定义渲染或版本 UI 变化。
3. **跨轮次去重 + 摘要整理 + 邮件投递（`MessageCheckpoint` + `DigestEmailService`）**
   - 表结构 `observed_messages`：按 `(tenant_id, app_group_code, conversation, content_fingerprint)` 做持久化去重。
   - **仅当存在“此前未汇报过的新消息”时**才触发邮件发送（无新消息则静默记录巡检日志，绝不发垃圾邮件）：
     - 若配置了 LLM API Key：调用 LLM 将微信与抖音新消息按**重要程度 / 平台 / 联系人**整理成结构化摘要（HTML + 纯文本双版本）。
     - 若未配置 LLM：使用内置高可读性 HTML 模板直接按平台分组整理发送。
     - 通过标准 **SMTP (SSL/STARTTLS)** 发出邮件；本地测试无 SMTP 时支持 `DRY_RUN` 模式将渲染好的 HTML 邮件落盘到 `agent_server/outbox/` 便于验收预览。

---

## 7. 安全、风控与容错设计

1. **物理急停最高优先级**：手机悬浮球点击停止时，端侧立刻中断 `BatchRunner`、向 ESP32 发送 `stop` 释放所有触点/按键，并上报 `HUMAN_STOP_TRIGGERED`，Server 收到后立即将任务置为 `cancelled` 不再重发。
2. **敏感操作强制停机交还人工**：遇到支付确认、短信验证码、人脸验证、或端侧上报 `screenshot_blocked == true`（`FLAG_SECURE`）时，自动进入 `human_intervention` 状态并通过 Webhook 通知租户，等人工处理完再调用 `/resume` 继续。
3. **拟人化与防抖**：端侧支持按 `AppGroup.policy_json.human_jitter_ms` 在步间注入随机微延迟，ESP32 绝对坐标点击允许 ±3（千分比）随机微偏移，降低机械点击特征。
4. **可观测与降级统计**：`task_steps` 表完整记录 `executor_requested`、`executor_actual`、`fallback_reason` 和 `latency_ms`，便于后期按应用组统计各 App 的“软件成功率 vs ESP32 降级率”，持续把高频场景沉淀成确定性 Batch 宏。

---

## 8. 分阶段实施计划与验收标准

### Phase 1：升级 Android 端侧为混合执行节点（`android_agent`）
- **交付物**：
  1. `AgentAccessibilityService` + `UiTreeExtractor`（精简 UI 树、隐私脱敏、0..1000 归一化、API 30+ 按需截屏）。
  2. `IntentExecutor`、`A11yExecutor`、`Esp32Executor`、`HybridActionRouter`（含自动降级与 UI Hash 校验）、`BatchRunner`。
  3. `ServerWsClient` + `ProtocolModels` + `RpcDispatcher`（Reverse WS + 心跳 + 断线重连）。
  4. `MainActivity` 与 `AgentForegroundService` 升级（支持 Server 托管模式 + 保留本地调试模式，界面直观展示 A11y / BLE / WS 三态）。
- **验收标准**：
  - `./gradlew assembleDebug` 编译零错误；
  - 可在真机上完成 L1 Intent 启动、L2 无障碍节点点击/中文直填、以及无障碍失败自动降级 ESP32 BLE 触控。

### Phase 2：实现多租户中控 Server（`agent_server`）
- **交付物**：
  1. 完整 `FastAPI` 服务骨架、异步 DB 模型（默认 SQLite 零配置本地启动，配置 `DATABASE_URL` 即无缝切换 PostgreSQL）。
  2. `WsHub` 反向长连接网关、心跳保活与 RPC 超时控制。
  3. `DeviceScheduler`（租户专属池/共享池、能力标签路由、独占 Lease 锁、任务队列调度）。
  4. 3 种内置 Handler：`RuleFsmHandler`、`TextLlmHandler`、`HybridVisionHandler` + 至少 2 个开箱即用的示例应用组配置（常规混合组 + 纯净 ESP32 组）。
  5. HMAC 签名 Webhook 回调器与完整自动化测试套件（含模拟手机端 WS 客户端的端到端测试）。
- **验收标准**：
  - `pytest` 全量通过（覆盖多租户隔离、能力标签分流、Batch 宏执行、L2→L3 降级回传、Webhook 闭环）；
  - 启动 Server 后用真机连接完成一次完整的“API 发任务 → 端侧混合执行 → 反馈解析 → 下一步决策 → 回调结果”联调。

### Phase 3：生产加固（后续按需迭代）
- 接入 Redis 生产调度与多实例网关；
- 视需求引入 `Shizuku` + 后台虚拟屏并行会话；
- 上线 Web 运维控制台（设备监控、任务步骤回放、AppGroup 策略热更新）。

---

### 待确认的关键决策点
请确认以下 3 点，确认后我将按 **Phase 1 → Phase 2** 的顺序开始完整编码实现：
1. **Server 默认本地运行方式**：开发阶段是否默认用 **SQLite + 内存调度器** 做到一条命令启动（同时代码完整兼容 PostgreSQL + Redis，通过环境变量切换）？
2. **Android 端现有本地调试模式**：是否保留现有的本地 VLM 独立调试入口（做成“本地调试 / Server 托管”双模式切换），方便无 Server 时单独测试手机和 ESP32？
3. **首批验证的应用组场景**：Phase 2 联调时，你希望先内置哪 1~2 个典型演示/实战应用组（例如：系统设置查询、电商/社媒搜索信息提取、或你实际要跑的某个目标 App）？
