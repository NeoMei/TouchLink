# B12 接管与交还的服务端契约

本接口只供 SuperBots 私有工作进程使用。浏览器只调用 SB 的 `handleHandoff`。TL 的 `SUPERBOTS_HANDOFF_ENABLED` 和经理通知的 `SUPERBOTS_HANDOFF_NOTICES` 独立控制，默认均关闭。写入还要求已有 B06 核验、B03 有序事件、当前设备与可用的已验证经理绑定。过程复用原有控制权、队列和经理通知通道。启动建表沿用现有 SQLAlchemy 元数据，`superbots_handoff_receipts` 仅保存原单键、归属、摘要、结果和证据引用。

## 签名与恢复

- 前缀为 `/api/v1/services/wechat-cs/superbots/handoff`。全程使用该订阅的 `tl_sb_` bearer，仅连接已批准的 TL 来源，禁跟随重定向。
- `POST /steps` 与 `POST /notices` 的请求体为最多 8192 字节的 UTF-8 JSON。沿用 B04 的 `SUPERBOTS_DISPATCH_SECRET`。`X-SB-Timestamp` 为秒级 Unix 时间，允许 60 秒偏差。`X-SB-Signature` 为 HMAC-SHA256 小写十六进制。依次用单个换行符拼接 `POST /handoff/steps`（或 `POST /handoff/notices`）、时间戳、原 bearer 值的 SHA-256、原请求体字节的 SHA-256，两个摘要均用小写十六进制。
- 执行前持久化原单键和 `canonicalDigest(request)`，提交后只执行一次。重启、断连、超时、`lookupOnly`、关闭执行后均只允许 `GET /steps/{stepId}` 或 `GET /notices/{noticeId}`，使用原授权。未知、权限变化、摘要不符都不能推断成功或补发。查单不访问设备，不再执行控制动作。

## 工作进程

启用 B35 或已登记的账号，控制和通知均须携带预约时固定的 `executionEpoch`，与 B04 共用按账号放行和回退检查。暂停或只起草期间仅核查原单。

1. 由 SB 在原授权事务中读取 `readHandoffStep`，保留七字段 `guard` 与原始 `stepId`、`handoffId`、`managerId` 和 `channel`。仅 `lookupOnly=false` 可首次提交。`deviceId` 对应绑定的设备 ID。追加 TL 经理 `operatorRef`、`relayBindingVersion` 和同一快照的 `channelSeq`（`conversations.channel_inbound_seq`，与逻辑 `lastInboundSeq` 分开）。
2. `take` 使用 SB 请求转交后递增的 `takeoverVersion`。工作台替补多次升级时，额外传 `channelTakeoverVersion`，取首次转交前固定的 TL 版本。禁止读取最新版本后改写旧指令。`return` 要求同一个接管人、同一接管单、无未决外发且有序流已连续确认。TL 交还后再次递增版本。
3. 核对 `stepId` 及 `contextDigest`，将原始步骤、`controller` 和 `proofRef` 提交给 `recordHandoffEvidence`。SB 再次检查问题、控制权和追问水位。控制单只改变接管状态，不授予新的出站权限。
4. 经理通知使用独立 `noticeId`，从上述请求移除 `stepId`、`direction`、`lookupOnly` 和 `channelTakeoverVersion`，仅 `channel=operator`。SB 先用 `recordHandoffNotice` 将通知从 queued 置为 submitted。TL 仅可向已核验的原经理发送固定通用提醒，禁止传正文和客户身份信息作为通知内容。核对通知原单及摘要后回写 `state`、`proofRef`。未知状态只查单，失败不改变接管结果。替补仅使用工作台队列。

## 隔离验证与停用

设置 `SUPERBOTS_SOURCE` 指向带 B12 与 issuesSchema 的 SB 检出目录，使用临时 PostgreSQL、回环 HTTP 与合成 WS 对端运行 `python -m pytest -q tests/test_handoff_bridge.py`。跨仓用例丢弃首次 HTTP 响应并按原单查验。停用时先关闭提醒和新控制指令，保留原单查验与未决暂停，确认人工控制状态后再处理交还。

## B12 经理对客户的原号文字回复

- 私有 B04 `POST /api/v1/services/wechat-cs/superbots/deliveries` 使用原签名，额外携带 `manager: {handoffId, managerId, proofRef}`。三个字段取自已确认的同一接管，proofRef 取 TL 返回 human 的接管凭据。禁止使用通知凭据或从 sendId 推断权限。仅单件文字。状态、丢回执恢复和冲突处理沿用 B04 原单 GET。
- `SUPERBOTS_MANAGER_REPLIES` 默认关闭。只有在开启该项、接管、B04 和 B35 自动白名单之后新确认的接管才保存回复凭据。启动建表沿用现有元数据，`superbots_manager_controls` 仅保存原控制凭据引用与授权摘要。旧接管、v14 人工控制、工作台未接手的账号不会自动获得权限。
- 预约和设备串行队列出队时都检查执行代次、原设备、登录、经理绑定、当前负责人、接管版本、稳定联系人及最后来信。执行期间保持人工控制。关闭经理回复仍可查原单，已交付结果未知时继续阻止交还。经理通知、实际客户回复和控制单独立对账。
