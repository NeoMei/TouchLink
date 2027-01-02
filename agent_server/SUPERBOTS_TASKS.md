# SuperBots 受管任务宿主接线（B26 / B30–B34）

## 默认关闭与开关

- `SUPERBOTS_TASK_ENABLED` 默认 `false`：未开启时不导入 `sb_proactive_orders` / `sb_task_source_versions` 表，也不挂载 `/api/v1/services/wechat-cs/superbots/task-deliveries`。
- `SUPERBOTS_TASK_SUBMIT_ACTIONS` 默认 `[]`：即使开启宿主，所有六类动作的 `POST /task-deliveries` 仍返回 `404 TASK_DISABLED`；仅显式列入白名单的动作可受理提交，且停用后 `GET /task-deliveries/{operationId}` 仍允许已授权 `readActions` 凭证查单。
- 需要 PostgreSQL、`SUPERBOTS_TASK_SECRET`（>=32 字节）、`SUPERBOTS_TASK_ISSUER_SECRET`（>=32 字节且与请求签名密钥分离）、以及权限为 `0600` 的绝对路径签名快照文件 `SUPERBOTS_TASK_SOURCES_FILE`。

## 独立来源与设备门禁

- 权限只来自服务端本地 `TaskSources` 签名文件（`TL_TASK_SOURCES_V1`），从不信任 SB POST 携带的权限字段。
- 每次提交、查单与落账前独立提交高水位 `sb_task_source_versions`，阻止旧签名文件回滚（`TASK_SOURCE_ROLLBACK`）或将凭证迁移到其他账号/设备（`TASK_CHANNEL_CHANGED`）。
- 物理设备路由只使用签名来源中的 `userId`、`phoneId` 与 `phoneDigest = sha256(device_id:token_hash)`，不使用 SB 可见 `deviceId`。
- 设备必须在 `device.register` 与最新心跳同时声明 `superbots_task_<action>_v1` 能力与 `superbots.taskPerform` / `superbots.taskLookup` 方法，且为非模拟、已解锁、亮屏、开启无障碍的自有手机（Android API >= 29）。
- `wechat.followup` 额外要求 `TaskSources` 中的 `phoneId` / `userId` 与 B04/B06 `WeChatCsChannelGrant` 绑定设备及用户一致，并复用 B04/B35 的原账号互斥与切流校验。
- `superbots.taskLookup` 绝不向设备发送 `manual` 正文、标题或可执行内容；回执必须原样回显随机 `challenge`、`operation`、`context`，并在 `settle()` 中按预期摘要严格核验。
