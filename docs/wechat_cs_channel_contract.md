# TouchLink 微信客服通道接口契约（SuperBots 接入指南）

> 适用范围：TouchLink Server（既有真机微信通道 `device_wechat`）。
> 企业微信官方「微信客服」（`wecom_kf`）仅在模型与状态结构中预留通道边界，本次**未启用**，不申请外部服务或生产权限。

---

## 1. 核心架构与隔离原则

1. **多根 Agent 与一对一实例隔离**
   - 同一个企业/用户可拥有多个独立的微信客服实例（`ServiceSubscription`，`service_code="wechat_cs"`），例如「北区售前」与「北区售后」。
   - **1 份客服实例仅允许绑定 1 个外部 Agent**（`slot_limit = 1`）。不同实例拥有独立的：
     - `subscription_id`、`account_label`、客服微信昵称（`wechat_account_name`）、微信号（`wechat_id`）
     - 专属绑定物理设备（`bound_device_id`）与微信登录槽位（`wechat_clone_slot`: `primary` 主微信 | `clone` 双开分身）
     - 独立凭据 `tl_mcp_...`（`mcp_token_hash`）
     - 独立话术规则（`ServiceScriptRule`）、客户会话状态（`WeChatCsCustomer`）、入站事件流与游标（`WeChatCsInboundEvent`）、出站幂等记录（`WeChatCsOutboundMessage`）与脱敏审计日志（`WeChatCsEventLog`）。
   - **同名客户跨账号隔离**：相同客户昵称（如「林女士」）在不同客服账号下分属不同 `WeChatCsCustomer` 记录，会话历史、人工接管状态、标签与事件流完全隔离，绝不合并。

2. **确定性路由与防误发保护**
   - 同一物理设备（`bound_device_id`）的 `(primary, clone)` 两个槽位可分别绑定不同客服实例，所有真机操作通过 `device_exec_lock.serial_hold` 严格串行排队执行。
   - **离线不换机**：当绑定的 `bound_device_id` 离线、未绑定或归属校验失败时，直接暂停该实例收发并返回 `DEVICE_OFFLINE` / `DEVICE_UNBOUND` / `DEVICE_OWNERSHIP_MISMATCH`，**禁止改用其他在线手机**。
   - **身份与窗口核实**：账号未配置微信身份（`IDENTITY_UNKNOWN`）、搜索出现重名多候选（`AMBIGUOUS_CUSTOMER`）、未找到联系人（`CUSTOMER_NOT_FOUND`）、聊天窗口顶部标题缺失（`TITLE_MISSING`）或标题不符（`TITLE_MISMATCH`）时，自动中止发送并暂停转人工。
   - **绑定版本（`binding_version`）**：更换设备、切换主微信/分身或修改微信身份时 `binding_version` 自增，旧版本下排队的任务与发送请求自动失效（`cancelled_stale` / `BINDING_VERSION_MISMATCH`）。

3. **回复决策协调**
   - `mode = "external_mcp"` 或 `external_reply_only = true` 时，TouchLink 仅负责收信/通知入流与未读核对，**禁止官方托管自动回复**，由 SuperBots 统一决策与发送。
   - 人工接管（`human_takeover = true`）立即递增 `takeover_version`、取消该客户处于 `queued` 状态的待发 AI 回复（`cancelled_takeover`），并在每次点击发送前复核绑定版本与接管状态。

---

## 2. 鉴权方式

SuperBots 通道接口（`/api/v1/services/wechat-cs/channel/*`）支持两种 Bearer 鉴权方式：

1. **单实例专属通道密钥（推荐 SuperBots 主机使用）**
   - `Authorization: Bearer tl_mcp_<token>` 或 `X-API-Key: tl_mcp_<token>`
   - 该密钥天然绑定到唯一客服实例，若请求中额外传入 `subscription_id` 但与密钥不匹配，返回 `403`。
2. **TouchLink 用户会话 JWT（控制台 / 多实例管理使用）**
   - `Authorization: Bearer <user_jwt>`
   - 可选配合 `?subscription_id=svc_xxx` 或请求体 `subscription_id` 指定目标实例；缺省时回退到该用户的默认首个实例（兼容存量调用）。

---

## 3. 多实例管理接口（用户 JWT）

### 3.1 列出所有客服实例
- `GET /api/v1/services/wechat-cs/instances`
- 返回 `{ "items": [ <Subscription> ] }`

### 3.2 新增独立客服实例
- `POST /api/v1/services/wechat-cs/instances`
- 请求体：
```json
{
  "account_label": "北区售后",
  "wechat_account_name": "北区售后-小周",
  "wechat_id": "cs_after_02",
  "wechat_clone_slot": "primary",
  "bound_device_id": "phone-north-after",
  "mode": "hybrid",
  "external_reply_only": true,
  "channel_type": "device_wechat"
}
```
- 约束：同一 `(bound_device_id, wechat_clone_slot)` 不可被两个 `active` 实例同时占用（冲突返回 `409 DEVICE_SLOT_CONFLICT`）；设备归属不匹配返回 `403`；`channel_type = "wecom_kf"` 当前返回 `400 CHANNEL_NOT_ENABLED`。
- 响应（`201`）：返回 `subscription` 与新签发的明文 `new_mcp_token`。

---

## 4. SuperBots 消息通道接口（`/api/v1/services/wechat-cs/channel/*`）

### 4.1 查询通道与绑定状态
- `GET /api/v1/services/wechat-cs/channel/status`
- 关键返回字段：
  - `subscription`: 包含 `id`, `account_label`, `channel_type`, `binding_version`, `bound_device_id`, `bound_device_online`, `wechat_account_name`, `wechat_id`, `wechat_clone_slot`, `mode`, `external_reply_only`, `event_seq`, `consumer_cursor_seq`, `needs_unread_reconcile`, `last_notification_at`, `last_device_disconnect_at`, `last_device_reconnect_at`, `agent_runtime`。
  - `ready_to_send`: `boolean`（通道、身份、绑定设备与在线状态全部就绪时为 `true`）。
  - `block_reason_code` / `block_reason_detail`: 不可发送时的明确原因（如 `DEVICE_OFFLINE`、`IDENTITY_UNKNOWN`、`DEVICE_UNBOUND`）。
  - `reserved_channels`: 通道能力声明（`device_wechat.enabled = true`，`wecom_kf.enabled = false`）。

### 4.2 增量拉取账号事件流（游标 + 去重）
- `GET /api/v1/services/wechat-cs/channel/events?cursor_seq=0&limit=50&include_system=true`
- 说明：省略 `cursor_seq` 时，默认从服务端已确认的 `consumer_cursor_seq` 之后开始拉取。
- 事件类型（`event_type`）：
  - `notification_hint`: Android 通知栏捕获到的微信新消息提示（`needs_read_confirm=true`，触发读取，不代表已读取全文）
  - `unread_detected`: 巡检/对账扫描到的未读会话
  - `inbound_message`: 已确认的客户来信内容
  - `resync_required`: 设备断线重连或通知未区分分身槽位时触发，附带 `reconcile_warning`
  - `device_offline` / `device_online`: 绑定真机断线/上线状态事件
  - `takeover_changed`: 人工接管或释放状态变更事件
  - `binding_changed`: 设备/微信号/分身绑定变更事件
  - `outbound_status`: 外发结果状态事件
  - `escalation`: 转人工告警与安全暂停事件
- 响应样例：
```json
{
  "subscription_id": "svc_abc123",
  "binding_version": 2,
  "cursor_seq": 0,
  "acknowledged_cursor_seq": 0,
  "next_cursor_seq": 14,
  "latest_seq": 14,
  "has_more": false,
  "needs_unread_reconcile": true,
  "reconcile_warning": "设备曾断线或收到未区分槽位通知，建议调用 /channel/reconcile 重新核对未读列表",
  "events": [
    {
      "id": "wcev_001",
      "subscription_id": "svc_abc123",
      "seq": 14,
      "event_type": "inbound_message",
      "channel_type": "device_wechat",
      "device_id": "phone-north-after",
      "wechat_clone_slot": "primary",
      "binding_version": 2,
      "customer_id": "csc_001",
      "customer_name": "林女士",
      "is_group": false,
      "source_msg_id": "m_after_1",
      "dedupe_key": "src:svc_abc123:m_after_1",
      "direction": "inbound",
      "msg_type": "text",
      "content_text": "订单1048想换码",
      "raw_summary": "",
      "needs_read_confirm": false,
      "reconcile_warning": "",
      "meta": {},
      "occurred_at": "2026-12-20T06:00:00+00:00"
    }
  ]
}
```

### 4.3 推进消费游标（先落库再确认）
- `POST /api/v1/services/wechat-cs/channel/events/ack`
- 请求体：`{ "cursor_seq": 14 }`
- 规则：SuperBots 必须先把事件持久化到本地数据库后再调用 `ack`；服务端单调推进 `consumer_cursor_seq`（上限为 `latest_seq`）。

### 4.4 写入已核实入站事件（带去重）
- `POST /api/v1/services/wechat-cs/channel/events/ingest`
- 请求体：
```json
{
  "customer_name": "林女士",
  "source_msg_id": "m_after_1",
  "dedupe_key": "",
  "msg_type": "text",
  "content_text": "订单1048想换码"
}
```
- 响应：`{ "ok": true, "created": true, "deduplicated": false, "event": { ... } }`（重复 `dedupe_key` 或 `source_msg_id` 返回 `created=false, deduplicated=true`，不会重复入库）。

### 4.5 断线重连后核对未读会话
- `POST /api/v1/services/wechat-cs/channel/reconcile`
- 说明：串行锁定绑定手机，打开微信并核对分身槽位，抓取当前未读列表并去重写入 `unread_detected` 事件，清除 `needs_unread_reconcile` 标志。若绑定手机离线则返回 `409 DEVICE_OFFLINE`。

### 4.6 幂等发送与结果核实
- `POST /api/v1/services/wechat-cs/channel/messages/send`
- 请求体：
```json
{
  "client_request_id": "sb-msg-20261220-0001",
  "customer_name": "林女士",
  "reply_text": "您好，订单 1048 支持 7 天内无理由换码，请提供新尺码~",
  "incoming_text": "订单1048想换码",
  "matched_rule_name": "SuperBots 售后",
  "expected_binding_version": 2,
  "expected_takeover_version": 0,
  "expected_last_inbound_seq": 14,
  "verify_ui": true
}
```
- 发送前与点击发送前双重校验：
  - `client_request_id` 幂等：重复请求直接返回原记录（`idempotent_replay: true`），**绝不二次点击**。
  - 校验设备在线与归属、`binding_version`、`human_takeover == false`、`takeover_version`、`last_inbound_seq <= expected_last_inbound_seq`。
  - 串行锁定设备 -> 搜索客户（重名中止）-> 校验窗口标题（缺失或不符中止并转人工）-> 输入并点击发送 -> 回读界面确认消息气泡。
- 出站状态枚举（`outbound.status` 与 `delivery_confidence`）：
  - `queued` (`pending`): 已排队，尚未执行
  - `accepted` (`accepted_only`): 接口已受理（**不代表送达**）
  - `ui_displayed` (`ui_verified`): **手机界面气泡已显示**（非客户终端送达回执）
  - `failed` (`failed`): 明确失败（如 `DEVICE_OFFLINE`、`AMBIGUOUS_CUSTOMER`、`TITLE_MISSING`、`TEXT_STILL_IN_INPUT` 等）
  - `unknown` (`unknown`): **结果未知**（如点击发送后断线/超时或发送后界面树为空），`retry_allowed = false`，**禁止盲目重发**，需人工或读屏核查
  - `cancelled_takeover` (`failed`): 人工接管取消
  - `cancelled_stale` (`failed`): 绑定版本变化或客户发来新消息导致草稿过期失效
- 响应样例：
```json
{
  "ok": true,
  "idempotent_replay": false,
  "error_code": "",
  "error_detail": "",
  "outbound": {
    "id": "wcout_123",
    "subscription_id": "svc_abc123",
    "client_request_id": "sb-msg-20261220-0001",
    "customer_name": "林女士",
    "status": "ui_displayed",
    "delivery_confidence": "ui_verified",
    "receipt_scope": "sender_ui_only",
    "recipient_delivery_status": "unknown",
    "retry_allowed": false,
    "verification": {
      "chat_title_verified": true,
      "input_ok": true,
      "tap_send_ok": true,
      "post_send_ui_verdict": "ui_displayed",
      "post_send_ui_visible": true
    }
  }
}
```

### 4.7 查询发送结果
- `GET /api/v1/services/wechat-cs/channel/messages/{client_request_id}`
- 支持按 `client_request_id` 或 `outbound.id` 查询持久化状态。

### 4.8 人工接管与释放
- 接管：`POST /api/v1/services/wechat-cs/channel/customers/{customer_name}/takeover`
  - 请求体：`{ "reason": "客户申请退款", "operator": "agent_liu" }`
  - 行为：开启 `human_takeover=true`、自增 `takeover_version`、取消该客户全部 `queued` 状态待发消息（`cancelled_takeover`）、写入 `takeover_changed` 事件与脱敏审计日志。
- 释放：`POST /api/v1/services/wechat-cs/channel/customers/{customer_name}/release`
  - 请求体：`{ "operator": "agent_liu" }`
  - 行为：恢复 `human_takeover=false`、自增 `takeover_version`、写入 `takeover_changed` 事件与脱敏审计日志。

---

## 5. 脱敏审计日志

- 审计写入与 `GET /api/v1/services/wechat-cs/logs`、`GET /api/v1/services/wechat-cs/logs/export` 自动脱敏：
  - 手机号：`138****5678`
  - 身份证号：`110101********1234`
  - 长数字卡号/单号：`6222********1234`
  - 邮箱：`al***@corp.com`
  - 密钥与 Bearer 令牌：`tl_mcp_a****` / `Bearer ***`

---

## 6. MCP 端点 (`/mcp/wechat-cs`) 增强

- 保持原有 11 个 MCP 工具名称不变，增强如下：
  - `wechat_cs_get_profile` 返回 `binding_version`、`channel_type`、`event_seq`、`consumer_cursor_seq`、`needs_unread_reconcile`。
  - `wechat_cs_check_unread` / `wechat_cs_open_and_read_chat` / `wechat_cs_send_reply` / `wechat_cs_execute_action` 全部通过真实 `DeviceWsHub.call_rpc` 调用 Android，正确解包嵌套 `observation` 并严格校验动作结果与目标窗口标题，离线不换机。
  - `wechat_cs_send_reply` 支持可选 `client_request_id`、`expected_binding_version`、`expected_takeover_version`、`expected_last_inbound_seq`，返回 `status` (`ui_displayed` / `failed` / `unknown`) 与 `delivery_confidence`。

---

## 7. 真机升级后通知监听重绑（ColorOS 16）

- 现象：在 ColorOS 16（如 OnePlus PJE110）上执行 `adb install --user 0 -r` 保留数据覆盖安装后，`OplusAppStartupManager`（`Type bsfn`）可能拦截系统对 `WeChatNotificationListenerService` 的首次自动绑定，导致设置里显示已授权但 `Live notification listeners` 中缺失该组件、`ServiceRecord` 为 `app=null`，后台通知唤醒失效。
- 处置：客户端已在 `AgentForegroundService` 中调用官方 `NotificationListenerService.requestRebind(...)`（30 秒冷却，已授权未绑定时文案显示「通知监听正在重连」）；若 ColorOS 仍未恢复绑定，升级拉起托管后需补执行一次开关重绑并回读确认：
  ```sh
  COMP="com.touchlink.android/com.touchlink.android.wechat.WeChatNotificationListenerService"
  adb shell "cmd notification disallow_listener $COMP"
  sleep 1
  adb shell "cmd notification allow_listener $COMP"
  adb shell "dumpsys notification | grep -A 20 'Live notification listeners'"
  adb shell "dumpsys activity services $COMP | grep -E 'ServiceRecord|app='"
  ```
- 验收标准：`Live notification listeners` 包含 `com.touchlink.android/.wechat.WeChatNotificationListenerService`，且 `ServiceRecord` 的 `app=ProcessRecord{...}` 非 `null`。

## 8. 主微信附件试点

SuperBots 持有素材。TouchLink 只接收本次发送所需的单件内容。通道状态中的 `attachment_supported` 表示在线主微信手机已注册 `wechat.attachment` 方法。能否在当前微信版本完成选取和核实，仍取决于实际控件及窗口证据。

使用现有通道鉴权，调用 `POST /api/v1/services/wechat-cs/channel/messages/send-attachment`。每次传一个 JSON 对象，包含以下字段。

| 字段 | 约束 |
| --- | --- |
| `client_request_id` | 同一订阅内唯一。重复请求查询原结果，替换附件或客户返回冲突 |
| `customer_ref` | 使用已核验的 stable 标识，限绑定主微信单聊 |
| `expected_binding_version`、`expected_last_inbound_seq` | 必传。已知通道接管版本时同时传 `expected_takeover_version` |
| `attachment.name` | 文件名及扩展名，禁止路径和多重扩展名 |
| `attachment.data` | 标准 Base64，解码后 1 字节至 16 MiB。代理请求体限额建议至少 23 MiB |
| `attachment.sha256` | 文件字节的 64 位小写十六进制摘要 |
| `attachment.original` | 仅 JPG、PNG 可要求勾选原图，默认关闭 |

支持 JPG、JPEG、PNG、MP4、PDF、DOCX、XLSX、PPTX、UTF-8 TXT。视频最长 5 分钟，宽高均不超过 4096。图片及视频预览需要 Android 14 或更新系统。文件头与容器检查不替代企业的内容审核。通道不接受外部下载地址、手机路径或指定坐标。

### 执行与恢复

- 设备串行锁内核验客服账号、当前客户、草稿、接管和新来信。每个传输固定同一 WebSocket 连接，按 192 KiB 原始字节分块，校验偏移与文件摘要。日志、事件与发送记录不保存 Base64。
- 手机先写私有缓存，再将本次附件写入随机独立目录。图片、视频、文件分别使用 Pictures、Movies、Download。手机通过微信「＋」内的相册或手机文件路径选取。只接受受控窗口、精确目录和单选状态。图片或视频需要在预览及提交前匹配本地采样，原图开关必须能复核。
- 准备完成后服务端重新读数据库检查，只有持有本次短期票据的提交阶段可以点击发送。中止时尝试删除副本。点击后保留 15 分钟供微信读取，接待服务每分钟清理到期副本，服务退出后在下次启动时清理。共享媒体目录可能被相册及云备份服务读取，敏感资料需先确认设备符合要求。
- 只在原单聊看到新的本人图片或文件且连续复核通过，才记为 `ui_displayed`。未核实点击结果时记为 `unknown`，用原请求号查询，禁止换号补发。对方是否实际收到需要在接收端确认。
- 当前仅支持提供必要无障碍节点、可追踪原聊天窗口的微信版本。隐藏节点、切换到外部文件管理器、选取时新窗口无法核实主用户、分身选择器、相似预览不确定、文件名被截断时暂停并人工核对。不会调用通用任务尝试再次点击。

### 验收

在 agent_server 目录运行 `python -m pytest tests/test_unified_optimal_send.py`。已安装 SuperBots 依赖时，可运行 `PYTHONPATH=. python tests/check_superbots_attachments.py /path/to/SuperBots`。跨仓程序使用本地 HTTP、隔离数据库和模拟手机。

真机仅使用两端受控账号，先关闭真实客户自动接待并确认设备独占。分别核对带 EXIF 旋转或镜像的竖拍照片、原图开关、PDF 与 Office 文件名和内容、视频播放、多图顺序、插入同名文件、客户中途改口、人工接管、断线、屏幕锁定和临时文件清理。发完后连续接收两条文字，确认无漏收、无自回复。未完成接收端验证前保持人工审核。
