# SuperBots 受管事件拉取接口

B03-TL 只读微信主应用的既有事件流水。v1 的 `/channel/events`、`/channel/events/ack` 和 `consumer_cursor_seq` 保持独立。新路径默认关闭。部署 B06 定向核验后，设置 `SUPERBOTS_LOGIN_VERIFICATION=true` 和 `SUPERBOTS_ORDERED_EVENTS=true` 并重启服务。关闭后者并重启即停止新拉取，保留水位。数据库启动时只增建流和交付摘要表，不复制正文。

以下端点都用 POST，前缀为 `/api/v1/services/wechat-cs/superbots/event-streams`。使用 `Content-Type: application/json` 和受管凭据 `Authorization: Bearer <tl_sb_…>`。凭据只放请求头。示例中的字母是脱敏引用，成功均返回 200 和 `Cache-Control: no-store`。服务端独立复核授权、订阅、租户、设备所有者、主实例、登录代次和当前认证连接。不能用账号、订阅号、旧 MCP 凭据或操作员 JWT 选择来源。

## 1. 开流 /open

从 B06 的已确认核验结果取两个字段，在票据有效期内提交。

```json
{"verificationId":"V","proofRef":"P"}
```

```json
{"streamId":"S","deviceRef":"D","instanceRef":"I","accountId":"A","epoch":7,"authRev":3,"startSeq":10,"ackSeq":10}
```

`accountId` 等于核验结果的 `subjectRef`。SuperBots 必须与已有受信映射逐项核对，使用自身租户和绑定的设备引用建立收件上下文。不得依据拉取页或设备事件认领账号。首次开流在订阅写锁下截取最新序号作为已核验起点。之后的事件均从此处继续。同一授权和代次重试不重置。妥善保存 streamId 和身份，后续轮询无需携带短期核验票据。撤权、换号或认证连接变化后停止使用旧流，重新核验。旧流待核对项保留原号，不转给新流。

## 2. 增量与补收 /pull

常规轮询提交 `{"streamId":"S","limit":50}`，从 TL 已确认水位之后返回。补收提交 `{"streamId":"S","afterSeq":10,"limit":50}`。afterSeq 不含自身，只能在 startSeq 到已连续交付的最高序号之间。limit 为 1 至 100，默认 50。每流最多允许 256 条在途，填满后先确认再向后拉取。

```json
{
  "protocol":{"name":"workbench","revision":2,"platform":"wechat","workbench_actions":[]},
  "streamId":"S","deviceRef":"D","instanceRef":"I","accountId":"A","epoch":7,"authRev":3,
  "ackSeq":10,"afterSeq":10,"nextSeq":11,"latestSeq":13,"hasMore":true,"gap":true,"backfill":false,
  "events":[{"eventId":"E","streamId":"S","seq":11,"instanceRef":"I","accountId":"A","epoch":7,"authRev":3,
    "kind":"inbound","target":{"kind":"private","ref":"C"},"speakerRef":"C","payloadRef":"M","proofRef":"Q"}]
}
```

nextSeq 是本页末尾，不代表已提交。例中 12 缺失，13 暂不交付。gap 为真时暂停自动提交，从 SuperBots 已连续提交的水位重拉。缺失、身份不符或版本改变未解决前不越过缺口。显式 afterSeq 使整页 backfill 为真。新事件只能在核实证据后作为实时输入，历史私聊标为 backfill。旧通知、未核实方向、群聊与其他不支持的控制事件只返回 capabilities 占位，不暴露姓名、正文或摘要，不授予执行权。

## 3. 取当前来源的原件 /resolve

逐项原样提交同一事件的五个字段，不能拼接其他事件、其他流或旧版本的引用。

```json
{"streamId":"S","seq":11,"eventId":"E","payloadRef":"M","proofRef":"Q"}
```

返回 event（与拉取页中的完整事件相同）、readOnly、payload 和 proof。已核验的私聊示例如下。

```json
{
  "event":{"eventId":"E","streamId":"S","seq":11,"instanceRef":"I","accountId":"A","epoch":7,"authRev":3,
    "kind":"inbound","target":{"kind":"private","ref":"C"},"speakerRef":"C","payloadRef":"M","proofRef":"Q"},
  "readOnly":false,"payload":{"text":"示例消息","messageType":"text"},
  "proof":{"type":"a11y_verified_live_chat","occurredAt":"2027-01-01T00:00:00+00:00","deviceRef":"D","target":{"kind":"private","ref":"C"},"contactDigest":"H","originDigest":"O","channelInboundSeq":11}
}
```

仅在核实私聊目标后，proof 才含 contactDigest。H 为 `sha256(UTF8(streamId + ":stable:" + stable_contact_id))` 的 64 位小写十六进制结果。SuperBots 用本次 streamId 和当前账号已有的 `stable:…` 格式 customer_ref 计算摘要匹配名单。禁止跨流复用或把摘要作为授权。拉取页和未核实事件均不返回该字段。

同一次确证私聊取件的 `proof.originDigest` 为 `sha256(UTF8(streamId + ":origin:" + (source_msg_id or event_row_id)))` 的小写十六进制值。SuperBots 用同一流和同一客户下的旧 `messages.origin_ref` 计算并比对，命中时去重。缺失原始消息号时，TL 使用事件表主键并保持只读。摘要只用于关联，不授予回复权。拉取页和未确证事件不返回摘要。

`proof.channelInboundSeq` 是可选正整数，仅对已核验的私聊 `inbound` 返回。它记录这条原始消息写入 `customer.last_inbound_seq` 的序号。后续追问不会改变原值。升级前没有写入凭据的记录，仅当仍与该客户当前入站序号、时间和内容一致时才返回。历史、占位、本人发言、系统回显及无法核实的记录均省略字段。该字段不改变 `readOnly` 或授权。本人回复和候选出站应把此值作为 B04 的 `lastInboundSeq`，缺失时不得从页水位、事件位置或其他消息推算。出站仍须再次核对最新入站和接管版本。

引用有效期受当前授权、登录、设备连接、目标和原件版本共同限制。取件会再次核对这些条件。原件被撤下或改变后旧引用失效。占位事件只返回 `readOnly:true`、`payload:null` 和 `proof:{"type":"unconfirmed"}`。历史、首次交付时待核对未读、首次由补收取得、已确认及人工接管中的消息只读。不得把 readOnly 为假当成发送许可。

## 4. 连续提交后 /ack

SuperBots 在数据库事务外先取件并核对来源，把受控原件交给同事务投影。仅在页面无缺口、非补收、原件非只读、事件为 inbound 且自身权限有效时才可标记为实时输入。按事件持久化请求号，重试沿用同一请求号。将事件对象原样交给 receiveEvent，最外层提交后才用 streamAck 取水位。拒绝或回滚不确认。只回传连续提交值，禁止直接使用 nextSeq 或 latestSeq。

```json
{"streamId":"S","ackSeq":11}
```

成功回包 `{"streamId":"S","ackSeq":11}`。重复或迟到 ACK 返回当前水位，不倒退。丢回包可原样重试。确认前逐项复核已交付摘要和连续性，不能确认未交付或已改变的记录。401/403 停止消费，404 表示未开启或原件不可用，409 按 detail 区分核验过期、来源变化、缺口和未交付水位，422 修正参数。异常不得回退至 v1 自动消费。

## 5. 确认本次监听起点 /ready

B10-TL 独立开关默认关闭。服务端同时开启 `SUPERBOTS_LOGIN_VERIFICATION`、`SUPERBOTS_ORDERED_EVENTS`、`SUPERBOTS_LISTENER_READY` 后重启才生效。Android 编译时需同时指定 `-Ptouchlink.loginVerification=true -Ptouchlink.listenerReady=true`。未启用的手机不会声明此能力。关闭服务端最后一项并重启后，开流、拉取、取件和 ACK 仍可独立运行。

SuperBots 在整批名单和授权复核后，按受管端点发起以下请求。只传当前流、当前激活批次、业务授权版本以及本地已连续提交且 TL 已确认的序号。

```json
{"streamId":"S","activationId":"B","grantRev":2,"expectedSeq":11}
```

成功示例

```json
{"streamId":"S","activationId":"B","deviceRef":"D","instanceRef":"I","epoch":7,"authRev":3,"grantRev":2,"startSeq":11,"proofRef":"R"}
```

- `grantRev` 由 SuperBots 核验并绑定到本次批次。TL 从受管授权、主微信实例及当前设备连接独立确定来源和 `authRev`。预期水位必须同时等于 TL 的连续 ACK、最高已提供序号和当前订阅最新序号，且未读补偿已经结束。
- 手机需处于受管主微信「我」页，当前登录号清晰可读，通知监听已授权并连接，无障碍和窗口识别可用，巡检与读屏记录有效。TL 向开流的同一认证连接发送一次 `wechat.listenerReady` 随机挑战。手机只读取两次当前窗口并校验账号、实例、权限和监听状态。不导航、不启动应用、不选联系人、不回传原始微信号或页面内容。
- TL 等待手机时不占用数据库锁。收到匹配的实时证明后，再次锁定并核对授权、连接、水位和补偿代次。重复请求也要重新读屏。成功不改变水位或名单，不提供发送权。
- SuperBots 收到成功回包后，在本地事务中重新核对批次、设备、实例、登录代次、两种授权版本和连续水位，全部一致才确认该批次。仅处理 `seq > startSeq` 的新事件。超时、旧版本、拒绝、断线、身份不明或任一不一致均不得启用。409 `LISTENER_NOT_CAUGHT_UP` 先处理缺口、补偿和 ACK，其余 409 复核手机及当前授权，再发起新的确认。不能以在线状态、历史证明或 `/open` 代替。

### 隔离回归

从仓库根目录用 Bash 执行。使用临时 PostgreSQL、回环 HTTP、认证测试 WebSocket 和 JVM 合成窗口，不需要手机。

```bash
(cd android_agent && ./gradlew --offline -Ptouchlink.loginVerification=true -Ptouchlink.listenerReady=true :app:testDebugUnitTest --tests '*ListenerReadyTest' --tests '*LoginVerificationTest')
classes="$PWD/android_agent/app/build/tmp/kotlin-classes"
cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
jars=("$cache"/org.json/json/20240303/*/*.jar "$cache"/org.jetbrains.kotlin/kotlin-stdlib/2.0.21/*/*.jar)
export TOUCHLINK_READY_JVM_CLASSPATH="$classes/debug:$classes/debugUnitTest:$(IFS=:; echo "${jars[*]}")"
export TOUCHLINK_LOGIN_JVM_CLASSPATH="$TOUCHLINK_READY_JVM_CLASSPATH"
unset TEST_POSTGRES_URL
cd agent_server
python -m pytest -q tests/test_superbots_ready.py tests/test_superbots_events.py tests/test_login_verification.py
```
