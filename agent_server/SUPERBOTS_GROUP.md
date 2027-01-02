# B28 · 群消息独立入站

服务端需 SUPERBOTS_LOGIN_VERIFICATION、SUPERBOTS_ORDERED_EVENTS 和 SUPERBOTS_GROUP_RECEPTION。Android 编译项为 -Ptouchlink.loginVerification=true -Ptouchlink.groupReception=true，能力 passive_wechat_group_v1，方法 wechat.groupObservation。使用 B03 主号对应的 tl_sb_ Bearer 与既有 streamId。

- POST /api/v1/services/wechat-cs/superbots/groups/open，传 streamId。设备只核验本人已明确授权并在监听的当前群。返回 groupRef、groupStreamId、startSeq、loginRef、membershipRef、proofRef、账号及实例上下文。新群从当时最新连续水位开始。
- POST 同前缀 /pull，传 streamId、groupRef、loginRef、membershipRef、startSeq、proofRef、afterSeq。先验证授权证明，再读取该群 afterSeq+1。返回 latestSeq、events，空或单条。消费者持久化后独立推进 groupStreamId 下的游标，禁止混用私聊 ACK。重新加入、换号或重连须重新核验。
- 事件含 seq、eventId、kind、target.kind=group、target.ref、proofRef、mentionEligible。仍在群内的成员才有 speakerRef 和 text。已离群的发送人仅留只读占位。只有真实结构化点名本人的实时入站才有 mentionRef 和 help。仅 help 白名单对象可投递给求助处理，不携带正文或成员。禁止自动转私聊、注入私聊资料或跨群使用会话上下文。mentionEligible 仅供 SB 继续检查策略，execute 恒为 false。

Android 接口 com.touchlink.android.net.GroupSource 必须给出当前主账号、群稳定标识、本人及发言人的真实群成员标识、最新成员集、真实结构化提及对象和群内发言资格。使用重登必变、退出再加入必变的两种代次。撤销授权后不再返回记录。平台须提供连续、不可变的本群序号，历史补收不得标 live。

## 原件只读复核

`POST /api/v1/services/wechat-cs/superbots/groups/preflight` 还需显式打开 `SUPERBOTS_GROUP_PREFLIGHT`，默认关闭。复用原订阅的认证和读屏许可。仅由受管后端使用原收件记录构造请求。

| 来源 | 字段 |
| --- | --- |
| 原会话 | streamId、groupStreamId、groupRef、loginRef、membershipRef、startSeq、proofRef |
| 原事件 | seq、eventId、eventProofRef（事件的 proofRef，区别于会话的 proofRef） |
| 成功返回 | streamId、groupStreamId、groupRef、seq、eventId、checkRef、execute=false |

设备只收到 `wechat.groupObservation` 的 `pull`，按 `seq - 1` 复核该条原件。服务端读前读后核验当前授权、登录、监听与群成员关系，只接受最新一条、仍可发言、他人实时结构化点名且内容证明未变的群消息。成功返回单次观察摘要，不返回正文、成员、求助或发送凭据。该请求不推进游标，不打开会话、不输入、不创建发送任务。调用方仍需独立核验本地策略、接管与版本，禁止用复核结果发信或回退到主号私聊。

开关关闭返回 404，授权或成员关系失效、已有更新消息、原件不符或证据不足时拒绝复核。不能用旧结果补偿本次失败。原有开流、收件与内部求助处理均无需启用复核。

## 设备与实证边界

服务端只调用受管设备当次认证 WS 上的观察 RPC。注册和最新心跳均需声明同一能力，设备归属、租户、令牌、连接、暂停及屏幕状态在读前和读后复核。等待设备时释放数据库行锁。Android 与登录核验和执行动作共用互斥，连续两次等值快照才回包。所有标识用 UTF-8，小写 64 位十六进制摘要。缺失或变化的证据返回 409，不发起导航、输入或发送。接口不进行授权降级。

Android 平台证据来自随 APK 编译的单一 ServiceLoader 实现。按相应接口的全名在 META-INF/services 中登记，只接受平台结构化、已获用户授权的本地记录。无实现或多个实现都不报能力。当前通用构建没有厂商 SDK，不能把通知正文、窗口名或样例当作平台实证。测试只向适配器喂合成结构化记录。生产开关保持关闭，实机证据、实收和发送权限需独立验收。
