# TouchLink 微信客服「人工微信原生私聊透传」二期可行性实验说明

> 状态：草稿实验（分支 `codex/wechat-operator-relay-pilot`，基于 `origin/main` `04bc8be` / PR `#7`）。
> **默认关闭**：`channel_config_json.operator_relay.enabled = false`、`allow_simulated_identity = false`。
> 本次**未合并、未部署、未连接真实账号/手机、未向真人发消息**，亦未修改 `SuperBots` 或 `esp32` 主工作区。

---

## 1. 可行性结论（区分模拟验证与真机边界）

| 能力维度 | 当前结论 | 依据 |
| :--- | :--- | :--- |
| **短号命令模式（`接管 037` / `记录 037` / `回 037 正文` / `交还 037`）** | **服务端协议与状态机已在隔离模拟中跑通**，具备进入受控真机小流量验证的条件 | 每轮单调唯一短号，不复用、不默认最近客户、严格校验绑定/接管版本与操作员身份，仅发正文，绝不临时 `release` |
| **接管期间“只采不回” + 其他客户持续接待** | **已在模拟巡检与入站接口验证通过** | `human_takeover=True` 客户仍采集入 `WeChatCsInboundEvent` 并推送给操作员私聊记录，但严格跳过 AI/规则/外部发送；其他未接管客户正常接待 |
| **双向隔离与防回环** | **已在隔离模拟中验证通过** | 操作员私聊消息写入独立表（`wechat_cs_operator_commands` / `wechat_cs_operator_messages`），不建客户、不入客户队列、不触发 LLM；系统回执有摘要与 `source_msg_id` 回环抑制 |
| **原生微信「引用回复」自动定位客户** | **当前阻断，不可启用（真机待验）** | Android A11y / 通知栏（截断 160 字）无稳定 `quoted_msg_id`、`quoted_sender_account`、`clone_slot` 与真机身份核验证据；`check_quote_routing_guard` 强制阻断并提示改用短号 |
| **完整聊天记录** | **仅能承诺部分脱敏记录（`coverage: "partial"`）** | 无法保证抓取微信服务端全量历史；每次 `记录 037` 均显式返回 `source` 与 `gaps`（如接管前不可得、离线缺口、通知 160 字截断、非文本媒体省略） |

---

## 2. 新增数据结构与默认关闭配置

1. **实例级单操作员绑定**（`ServiceSubscription.channel_config_json["operator_relay"]`，1 实例最多绑定 1 个操作员微信）：
   - `enabled`: `false`（默认关闭）
   - `operator_id` / `operator_display_name` / `operator_wechat_id`
   - `binding_state`: `unbound` | `bound` | `revoked`
   - `identity_confidence`: `unverified` | `simulated` | `verified_device`
   - `allow_simulated_identity`: `false`（仅本地模拟演练显式打开；默认严格拒绝模拟身份用于放行）
   - `relay_binding_version`: 每次操作员或账号/设备绑定变更均自增，并作废全部 `pending_takeover` / `active_takeover` 短号。
2. **新增隔离表**（`Base.metadata.create_all` 自动建表，无破坏性迁移）：
   - `wechat_cs_relay_sessions`：每轮唯一短号句柄（`round_seq` 与 `handle_code` 按实例永久唯一，不复用）。
   - `wechat_cs_operator_commands`：操作员命令审计与幂等表（`dedupe_key` 唯一）。
   - `wechat_cs_operator_messages`：操作员私聊收发与自回环抑制表（与客户表、客户事件队列物理隔离）。

---

## 3. 实验接口契约（`/api/v1/services/wechat-cs/operator-relay/*`）

沿用 PR `#7` 通道鉴权（`tl_mcp_...` 或用户会话 JWT）；仅 JWT 允许修改绑定配置。

- `GET /operator-relay/config`：读取绑定配置与 `quote_routing_status`（固定标注 `blocked_pending_real_device_verification`）。
- `PUT /operator-relay/config`：更新唯一操作员微信绑定；变更会递增 `binding_version`、`relay_binding_version` 并作废旧短号。
- `GET /operator-relay/handles`：查询短号句柄状态（`pending_takeover` / `active_takeover` / `released` / `invalidated_binding` / `expired`）。
- `POST /operator-relay/handles/issue`：为指定客户签发本轮唯一短号（如 `037`）。
- `POST /operator-relay/inbound`：接收操作员私聊消息（或由 `NOTIFICATION_RECEIVED` 分流进入），执行：关闭检查 → 回环抑制 → 命令去重 → 身份校验 → 引用路由阻断 → 短号命令解析 → 句柄与版本校验 → 执行动作。
- `GET /operator-relay/commands` / `GET /operator-relay/messages`：读取脱敏命令审计与私聊回执记录。

### 发送安全保护

- **严禁临时 `release`**：`execute_idempotent_outbound_send` 仅在 `actor="human_operator_relay"` 且同时通过 `verify_operator_relay_send_guard`（锁前 + `device_exec_lock.serial_hold` 内点击发送前双重校验）时允许在 `cust.human_takeover=True` 下发送；普通 `ai` / `external_agent` 仍一律被 `HUMAN_TAKEOVER` 拦截。
- **只发正文**：对客户聊天窗口仅输入 `回 037 <正文>` 中的 `<正文>`，不透传短号、命令词或操作员名称。
- **结果分级**：沿用 `ui_displayed`（仅界面气泡可见，非客户已读）/ `failed` / `unknown`（`retry_allowed=false`，禁止盲目重发）。

---

## 4. SuperBots 需要对接的事件与字段

SuperBots 可继续通过 PR `#7` 的 `GET /api/v1/services/wechat-cs/channel/events` 增量拉取并确认（`ack`），新增/增强关注项：

1. `operator_relay_status`（`direction: "system"`）：
   - `meta.action`: `"takeover"` | `"release"`
   - `meta.handle_code`: 如 `"037"`
   - `meta.operator_id`: 绑定操作员 ID
   - `meta.takeover_version` / `meta.binding_version`
   - `meta.cancelled_queued_count`: 接管时取消的排队 AI 回复数量
   - `meta.identity_confidence` / `meta.real_device_verified`: SuperBots 必须区分模拟与真机已核验，不得把 `simulated` 当成真机确认。
2. `inbound_message`（接管期间持续采集）：
   - `meta.collected_during_takeover: true`（SuperBots 收到后仅存档展示，**不得**触发自动回复）。
3. `outbound_status`（人工代发结果同步）：
   - `meta.status`（`ui_displayed` / `failed` / `unknown`）与 `meta.delivery_confidence`，若为 `unknown` 禁止自动重试。
4. 注意：操作员私聊命令与内部回执**不会**出现在客户 `channel/events` 队列中，如需审计请另查 `/operator-relay/commands`。

---

## 5. 仍需真机实测与补充的底层能力

1. **Android 端通知与双开槽位区分**：当前 `AgentAccessibilityService.kt` 仅上报 `pkg / title / text(截断至 160 字) / ts_ms`，缺少 `userId`/`clone_slot`、稳定消息 ID 与完整正文。后续需评估 `NotificationListenerService` 读取 `StatusBarNotification.getKey()` / `userHandle` 及完整消息体。
2. **发送者唯一身份核验**：微信通知与普通 A11y 树通常只展示显示名/备注名，无法直接可靠提取不可伪造的 `wxid`。真机放行前必须验证改备注/重名防伪策略与可靠身份来源，否则应保持 `allow_simulated_identity=false` 并阻断自动放行。
3. **原生微信引用控件树稳定性**：不同微信版本/手机 ROM 对引用气泡的 A11y 节点层级不同，且易截断；需真机抓树确认是否具备稳定唯一原消息标识，未验证前维持 `QUOTE_ROUTING_BLOCKED`。
4. **重复短文本去重与长历史翻页**：接管期巡检当前按内容摘要去重（防止重复读取同一屏反复转发），但客户连续发送两条完全相同的短句（如两次“在吗”）需真机结合消息气泡位置/时间戳/ID 评估；历史翻页抓取上限与非文本媒体（图片/语音/文件）处理需真机实测。
5. **操作员私聊回执投递频率与防封风控**：测试中 `deliver_to_device=False` 验证记录与回环抑制；真机同时切换客服↔客户↔操作员私聊时的耗时、串行排队、发送气泡核实与风控表现待受控测试账号实测。
