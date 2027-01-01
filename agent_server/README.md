# TouchLink Server · 灵指中枢 (`agent_server`)

多租户、多应用组手机 Agent 控制面：
- 通过 **Reverse WebSocket (JSON-RPC 2.0)** 统一调度 Android 执行节点；
- 端侧默认走 **L1 原生 Intent + L2 无障碍语义树**，受限控件/App 自动降级到 **L3 ESP32 BLE HID**；
- 内置 **微信 + 抖音定期新消息巡检 → 跨轮次去重 → AI/模板摘要 → SMTP 邮件发送** 全链路闭环。

## 1. 本地一键启动（默认 SQLite + 内存调度器）

```bash
cd agent_server
cp .env.example .env
uv sync --extra dev
uv run uvicorn app.main:app --host 0.0.0.0 --port 8000 --reload
```

首次启动会自动初始化默认演示租户、微信/抖音巡检应用组、每 10 分钟定时任务与演示设备 Token（控制台日志会打印）：
- **Tenant X-API-Key**：`tk_demo_local_dev_key`
- **Device ID**：`touchlink-demo-01`
- **Device Token**：`devtok_demo_local_dev_token`
- Swagger API 文档：`http://127.0.0.1:8000/docs`

## 2. 手机端接入步骤

1. 安装编译好的 `android_agent` APK；
2. 在手机系统设置里开启 **无障碍服务 → TouchLink · 灵指无障碍执行**（若该手机用于纯净风控池，则不开启无障碍）；
3. 连接你的 ESP32-S3 蓝牙设备 `TouchLink`（作为 L3 硬件兜底）；
4. 打开 App 右上角 **「配置」**，填入：
   - **Server WS 地址**：`ws://<你的电脑局域网IP>:8000/ws/v1/device`
   - **Device ID**：`touchlink-demo-01`
   - **Device Bearer Token**：`devtok_demo_local_dev_token`
5. 点击 **「接入 Server 托管」**，即可在线接单。

## 3. 配置真实邮件发送（SMTP）

编辑 `.env`：
```env
EMAIL_DRY_RUN=false
SMTP_HOST=smtp.qq.com        # 或 smtp.163.com / smtp.gmail.com
SMTP_PORT=465
SMTP_USE_TLS=true
SMTP_USERNAME=your_email@qq.com
SMTP_PASSWORD=your_smtp_auth_code
SMTP_FROM_EMAIL=your_email@qq.com
DEFAULT_EMAIL_TO=target@example.com
```
> 若不配置 SMTP（保持 `EMAIL_DRY_RUN=true`），发现新消息后会自动将渲染好的 HTML 邮件落盘到 `agent_server/outbox/` 供预览。

## 4. 立即手动触发一次微信+抖音巡检

```bash
# 查看定时巡检任务 ID
curl -s -H "X-API-Key: tk_demo_local_dev_key" http://127.0.0.1:8000/api/v1/schedules

# 立刻触发一次巡检（将依次巡检微信与抖音，有新消息则发邮件，无新消息不打扰）
curl -s -X POST -H "X-API-Key: tk_demo_local_dev_key" \
  http://127.0.0.1:8000/api/v1/schedules/<JOB_ID>/trigger

# 查看汇总结果与发信状态
curl -s -H "X-API-Key: tk_demo_local_dev_key" http://127.0.0.1:8000/api/v1/digests
```

## 5. 生产环境切换 PostgreSQL + Redis

```bash
uv sync --extra prod
# 在 .env 中配置：
# DATABASE_URL=postgresql+asyncpg://user:pass@pg-host:5432/agent_db
# REDIS_URL=redis://redis-host:6379/0
```

## 6. 运行自动化测试

```bash
uv run pytest -v
```

### UniHub 设备状态

网关只为已认证、已注册、心跳仍有效的设备上报运行状态。启用时需配置 TouchLink 独立应用 ID、官方 UniHub 地址、服务端 MONITOR_APP_SECRET 和单独随机生成的 MONITOR_INSTALLATION_SALT（至少 32 字符）。缺少配置时关闭。仅在取得设备运营授权后开启，密钥和盐均不得放入客户端。长期保存盐，轮换会改变匿名安装标识。

网关复用原有 WebSocket 注册和心跳，设备无需增加连接。首报、版本及低电量状态变化尽快发送，平时每台错峰约 5 分钟更新。断开后停止上报。低电量为 10% 及以下，恢复后清除异常。仅发送按设备独立生成的匿名 UUID、平台、版本和固定异常码。版本缺失记作 0.0-unknown。BLE 外设由手机管理时，只统计手机，独立联网的 ESP32 单独统计。

### 功能计数

在启用设备监测的网关配置 `MONITOR_FEATURE_WRITE_KEY`，值取自 TouchLink 自己的 UniHub 监测设置。留空即停用功能计数。为该应用允许以下固定事件。

- 任务成功领取并进入执行队列时记 `task_started`，任务重试或人工介入后重新调度会另计一次。数据库确认成功或进入待提交状态后记 `task_succeeded`，与业务审核或付款无关。
- 直接使用 MCP 读取屏幕、单步操作和批量操作时，按设备确认成功的调用分别记 `mobile_observed`、`mobile_action_succeeded`、`mobile_batch_succeeded`。一个批次只计一次。自动任务内的步骤不重复计入。
- 仅对已注册且仍连接的终端计数。按匿名设备、平台和版本分组，独立于运行状态标识。不会发送设备原始 ID、任务信息、屏幕内容、应用名称或动作参数。看板中的使用人数按匿名设备去重。
- 设备不增加连接。网关有事件才等待 30～45 秒合批，每次最多 20 条，全网关间隔至少 2 秒。失败退避最多重试三次。内存每组最多 100 条，全局 2,000 条，队列满或服务重启可能漏计。

### Android 启动与前台时长

在 UniHub 的 TouchLink 监测设置中允许 `app_started` 和 `app_foreground`，再在已启用功能统计的网关配置 `MONITOR_APP_USAGE=true`。默认关闭。兼容未提供生命周期数据的旧版设备。

官方远程托管模式下，已配对的 Android 主界面记录首次启动和每段前台可见整秒。切回前台和 WebSocket 重连不会记为新启动。记录仅在内存中保留至多 5 分钟、最多 20 条，搭载已有状态消息，经已注册的设备连接交给网关合批转发，不新增心跳。设备标识在网关按应用转换为化名，与该手机的功能计数共用。设备重新绑定可能产生新的激活。强制关闭、长期离线、未配对、本机自主模式和旧客户端可能没有数据。ESP32 不上传应用生命周期。

## SuperBots 定向登录核验

两个开关默认关闭。隔离环境的服务端设置 `SUPERBOTS_LOGIN_VERIFICATION=true` 后重启，Android 用 `-Ptouchlink.loginVerification=true` 构建后重新注册并上报心跳。关闭服务端开关并重启即可停止核验，连接断开会关闭手机提示。重启或换连接后须重新发现候选。使用与设备 WebSocket 同一进程的 HTTP 服务，生产环境只走 HTTPS 和 WSS。新表随现有数据库初始化创建。核验记录在到期 24 小时后随设备授权清理，撤销的授权清理时一并移除其清单版本。

### 服务端调用

使用现有设备码授权取得的单订阅 `Authorization: Bearer tl_sb_…`。禁止把令牌、证明、手机号或微信号下发到浏览器。前缀为 `/api/v1/services/wechat-cs/superbots`。两个 POST 都要带 `Idempotency-Key`，由调用方为每次不同操作生成独立的字母、数字、下划线或短横线组合，最长 128 字符。

| 方法和相对路径 | 行为 |
| --- | --- |
| `GET /login-candidates` | 返回 `{items,viewRev}`，可按 `app`、`deviceRef` 过滤。每份授权最多一个候选。由 SB 合并其有权使用的订阅。仅在 `capabilities` 包含 `verify` 且 `blockers` 为空时发起。 |
| `POST /login-verifications` | 下例为首次绑定的请求体。换绑改用 `purpose=rebind` 并提供 `expectedAccountId` 和正数 `expectedGrantRev`。202 返回原单，重复提交同键同载荷不会再唤起手机。 |
| `GET /login-verifications/{verificationId}` | 轮询原单。已确认时会通过原连接实时复核，手机应保持主微信「我」页可见。调用方应给复核留出网络时间。 |
| `POST /login-verifications/{verificationId}/cancel` | 无请求体。取消后立即作废，包括确认后的未消费证明。 |

```json
{
  "candidateId": "use_the_value_from_items",
  "inventoryRev": 1,
  "agentId": "agent_a",
  "agentRev": 1,
  "expectedGrantRev": 0,
  "purpose": "bind"
}
```

- 候选的 `maskedIdentity` 来自授权时选择的账号，始终需要核验当前登录。候选没有正式账号 ID。只支持本人独占、单用户环境下可可靠定位的主微信，分身、旧端、共享池、无法读出完整身份的窗口均不允许通过。检测到登录切换、锁屏、设备转移或连接变化须重试。
- 单据包含 `verificationId, state, seq, expiresAt, candidateId, inventoryRev, deviceRef, instanceRef, maskedIdentity, epoch, authRev`。状态按 `created/0 → acknowledged/1 → acknowledged/2 → confirmed/3` 递进，序号 2 表示正在回传。终止状态为 `cancelled, expired, rejected`，失败可附 `reason`。服务端自首次发起计时 120 秒，重复查询、确认及复核均不续期。409 时重新读清单并按需换新请求号，401、403、404 均停止使用原证明。
- 仅确认且复核成功时提供 `subjectRef, proofRef`。前者用于同团队内按应用匹配实际账号，后者绑定原始请求及会话。清单变化会推进该候选的 `epoch`，`authRev` 对应 TL 绑定版本。两者均须与原候选及原单共同校验。引用由服务端密钥派生，轮换密钥前应安排重新核验。
- SB 负责限制发起人与团队范围，保存原请求和原单映射。绑定前重读同一单据，核对证明、版本和剩余时间。SB 应在同一事务内校验 Agent、归属及交接状态，串行处理取消和一次消费。消费后禁止重用该单号。TL 不知道 SB 事务是否已提交，结束手机提示不会改变既有绑定。此接口不创建绑定、名单或接待权限。
- 手机通过既有设备 WebSocket 接收 `wechat.loginVerification` 的 `verify/cancel/recheck`，按序回传 `wechat.loginVerificationEvent`。仅手机本地读取可见账号。初次确认与后续复核使用不同挑战。未收到匹配的实时证据时，原单失效。

### 隔离回归

在本仓根目录执行以下命令。需要本机 PostgreSQL 工具链、JDK 17、Android SDK 和已安装开发依赖的 Python 环境。Kotlin 跨进程用例使用合成无障碍节点，运行编译后的解析、检测与回执代码。测试只连接临时 PostgreSQL 和回环地址上的服务，不需要手机。

```bash
(cd android_agent && ./gradlew -Ptouchlink.loginVerification=true :app:testDebugUnitTest --tests '*LoginVerificationTest')
classes="$PWD/android_agent/app/build/tmp/kotlin-classes"
cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
jars=("$cache"/org.json/json/20240303/*/*.jar "$cache"/org.jetbrains.kotlin/kotlin-stdlib/2.0.21/*/*.jar)
export TOUCHLINK_LOGIN_JVM_CLASSPATH="$classes/debug:$classes/debugUnitTest:$(IFS=:; echo "${jars[*]}")"
unset TEST_POSTGRES_URL
cd agent_server
python -m pytest -q tests/test_login_verification.py
```
