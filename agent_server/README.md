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
