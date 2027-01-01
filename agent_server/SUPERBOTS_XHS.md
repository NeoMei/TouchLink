# B29 · 小红书私信

前缀 /api/v1/services/xhs/superbots，均 POST JSON。服务端 SUPERBOTS_XHS_RECEPTION、Android -Ptouchlink.xhsReception=true 默认关闭。能力 passive_xhs_private_v1，方法 xiaohongshu.privateObservation。无需微信、微信订阅、MCP 或主动任务。

## 设备所有者

使用 TouchLink 会话 Bearer。手机上也要明确同意私信访问，服务端和 Android 复核当前账号、设备、登录代次和监听。

- /authorize 传 {deviceId,confirmPrivateOnly:true}，返回一次性展示的 token（tl_xhs_）、proofRef 和下述流上下文。每台设备限一个有效授权，起点为授权时的最新连续水位，禁止取早期历史。
- /status 传 {deviceId}，返回 {streamId}，未授权时为 null。丢失授权响应可取回撤销句柄，不能重读令牌。
- /revoke 传 {streamId}，返回 {revoked:true}。离线也可撤销。换号需撤销再核验，新流重新分配，旧记录保留。

## SuperBots 受管端

使用 tl_xhs_ Bearer。流上下文含 streamId、deviceRef、instanceRef、accountId、epoch、authRev、startSeq、ackSeq、latestSeq、execute=false。账号、对象和原件都只有摘要。

| 路径 | 请求 | 回包 |
| --- | --- | --- |
| /pull | streamId、afterSeq（等于已确认 ackSeq） | 流上下文和 events，空或下一条 |
| /ack | streamId、ackSeq | streamId、ackSeq，只接受已提供的下一条或同水位重试 |
| /control | streamId、targetRef、expectedRev、action | 流上下文、targetRef、controlRev、state、afterSeq |
| /control-status | streamId、targetRef | 重新核对当前设备、登录代次和原私信后，只读返回与 /control 相同的状态字段。控制结果丢失时使用，不能据此重发命令或扩大授权 |
| /receipt | streamId、targetRef、eventId、operationId | 流上下文、原请求和 receiptRef，四项须对应原账号的同一原私信及已存在的回复记录 |

事件含 seq、eventId、proofRef、originDigest、target.kind=private、target.ref、text、kind（inbound / own / backfill）、state、controlRev、draftEligible。控制从 unassigned 版本 0 开始，assign → assigned，takeover → human，release → assigned，unassign → unassigned。每次核验原会话及 expectedRev，成功后版本递增，只对返回水位之后的实时来信开放草稿。本人发言使接待转人工。交还验证失败保留人工。禁止使用草稿资格执行发送。

SB 原子提交后 ACK。响应丢失重试同一 ACK。断线重连且设备凭证和登录代次均未变时继续使用原流，重读相同 afterSeq；原件变化、跳号或授权变更都拒绝推进。TL 仅持久化位置、控制状态和不可逆摘要，正文由设备按序重读。401 表示授权失效，409 不得当作已确认。

Android 接口 com.touchlink.android.net.XhsSource 须提供 com.xingin.xhs 的本人当前账号、重登必变的授权代次、只含私信的不可变连续序列、当前私信对端及原生回执。不得用主页、评论、昵称或普通通知替代平台记录。

## 设备与实证边界

服务端只调用受管设备当次认证 WS 上的观察 RPC。注册和最新心跳均需声明同一能力，设备归属、租户、令牌、连接、暂停及屏幕状态在读前和读后复核。等待设备时释放数据库行锁。Android 与登录核验和执行动作共用互斥，连续两次等值快照才回包。所有标识用 UTF-8，小写 64 位十六进制摘要。缺失或变化的证据返回 409，不发起导航、输入或发送。接口不进行授权降级。

Android 平台证据来自随 APK 编译的单一 ServiceLoader 实现。按相应接口的全名在 META-INF/services 中登记，只接受平台结构化、已获用户授权的本地记录。无实现或多个实现都不报能力。当前通用构建没有厂商 SDK，不能把通知正文、窗口名或样例当作平台实证。测试只向适配器喂合成结构化记录。生产开关保持关闭，实机证据、实收和发送权限需独立验收。
