# B35 · 微信主号切换与回退

仅供受管服务。默认关闭。接口位于 /api/v1/services/wechat-cs/superbots/cutover，沿用当前主号的 tl_sb_ Bearer。分身、群和其他平台不随主号开放。

## 启用前提

- 在隔离环境先部署兼容版本。使用 PostgreSQL 14+，启用 SUPERBOTS_CUTOVER_ENABLED 后启动时安装预约写入触发器。未登记账号的旧端保持原状。切换开关开启时，新版签名发送还需该账号明确获准。
- 切换专用 SUPERBOTS_CUTOVER_SECRET 至少 32 字节，独立于发送密钥。SUPERBOTS_CUTOVER_AUTO_SUBSCRIPTIONS 是获准测试账号的 subscriptionId JSON 数组，初始为空。B06、B03 和 B04 的既有开关与授权继续独立校验。开关配置随进程重启加载，所有服务实例应一致。
- 确保 SB 已停止旧领取、核查授权和白名单、保留未决及人工状态。准备 SB 对照结果、设备监听证明和审批记录，取其可信凭据的摘要作为 evidenceRef。TL 保存该摘要，SB 持有原证据并对真实性负责。不要向 TL 上传私聊、名单、令牌或人员信息。

## 调用顺序

1. GET 返回 stage、executionEpoch、authRev、streamId、latestSeq、ackSeq、offeredSeq、legacySeq、gap、unreadPending、listenerCode、pendingHints、humanCount、inFlight、unknown、conflicts、openBatches、blockers、currentStream、autoAllowed、comparisonRef。autoAllowed 表示账号在服务器许可范围，仍须 next_auto、版本、流及每条派单的独立证明。未登记时为 legacy。
2. POST 请求体为 {stage,expectedEpoch,expectedSeq,comparisonRef,evidenceRef}，用最近观测的 executionEpoch、latestSeq、comparisonRef。凭据为小写 SHA-256 十六进制。请求头 X-SB-Timestamp 为十位 Unix 秒，时差不超过 60 秒。X-SB-Signature 取四行 UTF-8 字符串的 HMAC-SHA256 小写 hex，行间一个 LF，末尾无换行。四行依次为 `POST /cutover`、时间戳、Bearer 令牌值的 SHA-256 hex、请求原始字节的 SHA-256 hex。
3. 首次切换依次提交 draining → next_draft → next_auto。每次成功递增 executionEpoch 并返回新的观测。每次放行前重新检查。B04 的 delivery.executionEpoch 必须精确使用当前值。next_draft 只允许起草，不能派发。409 重新读取状态并人工核实，禁止重用旧许可。
4. 停用时调用 paused 或 draining，只要求 stage 和 expectedEpoch。离线、未知回执、缺口或人工接管不妨碍停止。已送到手机的操作不能撤回，按原单查证。切换只拦截新预约和后续提交检查，保留所有旧记录。API 超时先 GET，不以新操作号重发。
5. 仅在旧端能表达所有约束、有证据且 legacySeq 追平时，从 draining 进入 legacy_draft。新流也必须连续、已 ACK、监听正常且无人工及未决。无法证明则显式 paused 或保持 draining，继续 B03 收件与 B04 原单查询。不得删除表、清空控制状态、倒退游标或恢复旧自动发送。重新开放从 draining 重新核验。停用全局开关前先逐账号暂停，已登记账号即使旧进程关闭开关也不能取得旧写权。

## 验证范围

隔离测试覆盖两个进程、旧协议预约、数据库层旧写入、冲突切换、停机、撤销许可、未知回执、人工控制、游标差异和开启前后的 SB 真实 worker 到 Android JVM 模拟设备回环。未部署、未接真机、未验证平台实收。上线登记须分列版本、设备安装读回、账号开关、连续水位、对端实收、费用、回退与责任人。
