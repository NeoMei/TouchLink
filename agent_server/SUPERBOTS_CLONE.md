# B27 · 微信分身只读协议

服务端需 SUPERBOTS_ORDERED_EVENTS 和 SUPERBOTS_CLONE_RECEPTION。Android 编译项为 -Ptouchlink.cloneReception=true，能力 passive_wechat_clone_v1，方法 wechat.cloneObservation。只接受已授权 clone 槽的 tl_sb_ Bearer。接口均 POST，前缀 /api/v1/services/wechat-cs/superbots/clone。

| 路径 | 请求 | 成功结果 |
| --- | --- | --- |
| /verify | systemUser 为正整数 | streamId、startSeq、accountId、deviceRef、instanceRef、epoch、authRev、proofRef、capabilities |
| /pull | streamId、afterSeq ≥ startSeq | 上述上下文、latestSeq、events，至多一条，含 seq、eventId、target、kind、text、originDigest |
| /inspect | streamId | 当前已核实私聊的 target.kind=private 和 target.ref |
| /preflight | streamId、targetRef、kind 为 text 或 attachment | 原目标、能力与新证明 |
| /receipt | 同预检并带 operationId | 原账号与目标、operationId、receiptRef |
| /disable | streamId | disabled=true，可离线作废流，不影响主号 |

成功核验建立新代次，以当前平台连续水位起步。消费者在本地事务提交后再推进 afterSeq，不移动 v1 或主号游标。丢失响应重读同一序号。补收标记 backfill，禁止回复。重连或更换登录代次须重新核验。设备配置按请求下发，不保留常驻任务。capabilities.text 与 attachment 独立，execute 恒为 false，预检不能用作发送许可。

Android 接口 com.touchlink.android.net.CloneWindowSource 只读被选系统用户已经聚焦且归属可证的微信窗口。系统包 UID、用户序列号、窗口、账号、登录代次和监听必须一致。切换窗口由本人完成。换号再切回也要生成新 loginGeneration。私聊按稳定联系人生成流内摘要，已存在的回执必须来自该登录、同一目标、类型及操作。仅返回指定序号的私聊，平台保证记录不可变、连续、去重，历史补收不得标 live。无可靠记录拒绝读取。

## 设备与实证边界

服务端只调用受管设备当次认证 WS 上的观察 RPC。注册和最新心跳均需声明同一能力，设备归属、租户、令牌、连接、暂停及屏幕状态在读前和读后复核。等待设备时释放数据库行锁。Android 与登录核验和执行动作共用互斥，连续两次等值快照才回包。所有标识用 UTF-8，小写 64 位十六进制摘要。缺失或变化的证据返回 409，不发起导航、输入或发送。接口不进行授权降级。

Android 平台证据来自随 APK 编译的单一 ServiceLoader 实现。按相应接口的全名在 META-INF/services 中登记，只接受平台结构化、已获用户授权的本地记录。无实现或多个实现都不报能力。当前通用构建没有厂商 SDK，不能把通知正文、窗口名或样例当作平台实证。测试只向适配器喂合成结构化记录。生产开关保持关闭，实机证据、实收和发送权限需独立验收。
