<p align="center">
  <img src="docs/assets/touchlink_logo.png" width="128" alt="TouchLink · 灵指 Logo" />
</p>

<h1 align="center">TouchLink · 灵指</h1>

<p align="center">
  <strong>软硬双驱的多租户手机 Agent 平台（Hybrid Soft + Hardware HID Mobile Agent Platform）</strong>
</p>

> 85%+ 日常操作走端侧原生 **Intent / AccessibilityService 语义树**毫秒级完成；遇到禁止软件自动化、安全键盘或强风控 App 时，无缝降级至 **ESP32-S3 BLE 物理触摸屏/键盘（HID）** 兜底执行，由多租户中控 Server 统一调度、分析反馈并触发下一跳任务。

---

## 核心架构

```text
[多租户业务系统 / 定时巡检任务]
          │ REST API (X-API-Key) & HMAC Webhook / SMTP 邮件
          ▼
┌──────────────────────────────────────────────────────────┐
│            TouchLink Server · 灵指中枢 (FastAPI)          │
│  • 多租户隔离 & AppGroup 策略中心（规则状态机 / LLM / VLM）│
│  • 设备池能力路由（标准效率池 vs 纯净硬件风控池）& 独占锁  │
│  • Reverse WebSocket (JSON-RPC 2.0) 反向长连接网关        │
│  • 内置定时巡检 + 跨轮次新消息指纹去重 + 摘要邮件推送     │
└──────────────────────────▲───────────────────────────────┘
                           │ Outbound WSS (免 USB / 免公网 IP / 穿 NAT)
┌──────────────────────────▼───────────────────────────────┐
│            TouchLink Agent · 灵指节点 (Android)           │
│  HybridActionRouter 三层混合路由 + 端侧复合宏 (Batch)：   │
│   ├─ L1: Android Intent / DeepLink / 亮屏 / 剪贴板        │
│   ├─ L2: AccessibilityService 精简 UI 树 & 节点直点/直填  │
│   └─ L3: 点击失效 / 密码框 / 风控包名 -> 自动降级 ESP32   │
└──────────────────────────┬───────────────────────────────┘
                           │ BLE GATT + HID (绝对触控 + 键盘 + 急停)
                           ▼
            [ TouchLink HID · ESP32-S3 硬件节点 ]
```

详细系统设计见 [docs/system_design.md](docs/system_design.md)。

---

## 仓库目录结构

| 目录 | 角色 | 技术栈 | 说明 |
| :--- | :--- | :--- | :--- |
| [`agent_server/`](agent_server) | **TouchLink Server（灵指中枢）** | Python 3.12 · FastAPI · SQLAlchemy · Redis/Memory | 多租户控制面、设备能力调度、Reverse WS 网关、微信/抖音新消息巡检与邮件汇总 |
| [`android_agent/`](android_agent) | **TouchLink Agent（灵指节点）** | Kotlin · Jetpack Compose · AccessibilityService · OkHttp WS | 端侧三层混合执行节点（`com.touchlink.android`），支持 Server 托管与本地调试双模式 |
| [`esp_agent/`](esp_agent) | **TouchLink HID（灵指硬件）** | C · ESP-IDF · NimBLE · LVGL 9 | ESP32-S3 蓝牙复合 HID 外设（设备名 `TouchLink`，支持绝对坐标触摸屏、键盘、媒体键、屏端 Wi-Fi 配网与 `Sym+` 全符号键盘、以及「有 App 用 App，无 App 直连 Server」双模仲裁） |
| [`docs/`](docs) | **架构设计文档** | Markdown · Mermaid | 完整协议规范、领域模型、自动降级状态机与实施说明 |

---

## 核心特性

- **三层混合执行（L1 → L2 → L3）与硬件双指多点触控**：
  - **L1（Intent / 系统 API）**：全量可启动应用发现、直接拉起目标 App、跳转 Deep Link、点亮屏幕，跳过翻桌面找图标。
  - **L2（多窗口语义感知 + 端侧离线中文 OCR 融合 + 三阶中文直填 + `read_list`）**：多窗口融合（置顶弹窗 `win=dialog`、输入法状态 `ime_visible`、加载态 `loading`、`snapshot_id` 缓存与步间 `ui_diff`）、端侧 ML Kit 离线中文 OCR + A11y 几何融合树（`<a11y+ocr>` / `<ocr>`）与 `EventTextCache` 无标签控件回填、三阶已核验中文输入链路（`ACTION_SET_TEXT` 回读校验 → Android 13+ `FLAG_INPUT_METHOD_EDITOR` 零剪贴板 `InputConnection` 直填 → `EXTRA_IS_SENSITIVE` 隐私剪贴板粘贴自动擦除）、单次 RPC 多页零惯性刹停列表采集（`action.read_list`，185ms 尾端刹停消除 `VelocityTracker` 惯性滑过）、端侧执行前安全网（坐标漂移自愈 + 突发弹窗拦截）。
  - **L3（ESP32-S3 跨平台 Android/iOS BLE HID 2 指多点触控 + `touch_stream`）**：标准 2 指并行多点触控数字化仪（含抬指尾随 `ContactCount=0` 清零帧兼容 iOS/iPadOS AssistiveTouch 状态机）、跨 OS 快捷键与媒体键映射（`set_os: android|ios`、`shortcut: paste|copy|select_all|spotlight|app_switcher`、iOS Home `0x0040` vs Android Home `0x0223`）、硬件级 `precise` 尾端驻留刹停滑动、双指 `pinch` 缩放与 `rotate` 旋转，以及 <5ms 物理急停释放。
- **高可靠服务端调度、连接韧性与安全基线**：
  - 原子条件认领杜绝并发重复派发；步骤循环采用短 DB 事务释放连接池；断线宽限期内支持按 `(task_id, step_id)` 幂等续跑，启动自动孤儿任务回收；WS 单帧异常隔离、握手/发送超时与心跳写库节流。
  - MCP 接口强制 Lease 隔离、Webhook SSRF 防护 + V2 防重放签名、`APP_ENV=prod` 强密钥自检、`/healthz` / `/readyz` / `/metrics` 监控端点；LLM 客户端支持连接池复用、并发限流、指数退避重试与 JSON 自动修复。
- **云端驱动的通用自主认知大脑（Plan → Act → Reflect → 自愈）**：
  - 全部通过轻量 HTTP 云端 API 推理（兼容 GLM / Qwen-VL / 豆包 / Gemini，**零本地大模型内存开销**）；
  - Server 端 `AgenticMobileHandler` 与 Android 本机自主模式均具备动态子目标规划、跨 App 工作记忆（Working Memory）、完整动作轨迹与步后验证反思、三阶卡死自愈（SoM 视觉升级 → ESP32 物理点击 → 回退恢复）以及可沉淀的 **App 经验技巧库（`/api/v1/skills`）**；
  - Android 本机自主模式在开启无障碍（Android 11+）后支持**免 ESP32 硬件、免录屏弹窗**直接运行任意跨 App 任务，连上 ESP32 自动无缝开启 L3 兜底。
- **标准 MCP Server 接口（`POST /mcp`）与确定性安全门禁（SafetyGate）**：
  - 内置标准 **MCP Streamable HTTP（JSON-RPC 2.0）** 端点（使用 `X-API-Key` 租户鉴权），向 Claude / Antigravity / Cursor 等外部 Agent 暴露 `mobile_list_devices`、`mobile_list_apps`、`mobile_observe`、`mobile_act`、`mobile_read_list`、`mobile_batch`、`mobile_run_task` 工具；
  - 端云双端独立于 LLM 的**确定性安全门禁（SafetyGate）**：硬拦截密码库/2FA 验证器与高危 URI Scheme，识别中英文支付/转账/不可逆删除与短滑/回车伪装点击并强制转 `human_intervention`，配合绑定 `tree_hash` 的单次 TOCTOU 防篡改审批恢复（`POST /api/v1/tasks/{id}/resume?approve_pending_action=true`）及短信验证码 OTP 自动脱敏；内置 12 款高频三方 App 按需动态导航指南。
- **多租户与双设备池风控隔离**：
  - 支持租户专属机与公共共享池隔离、设备级独占 Lease 锁、任务结束自动 `env.reset` 清理剪贴板与现场。
  - 标准池（`intent + a11y + esp32`）负责高效率日常应用；纯净硬件池（`clean_os + esp32_touch`，不开无障碍）专门承接强风控 App。
- **开箱即用的实战场景（微信 + 抖音定期新消息巡检 & 邮件汇总）**：
  - 定时按序巡检微信与抖音，自动适配 ColorOS/MIUI 微信双开弹窗选择主微信；若微信屏蔽无障碍节点树（`node_count == 0`），自动按需触发 1 次零弹窗截屏走 VLM 提取未读；跨轮次持久化去重，**仅在发现真正新消息时**通过 LLM 或内置 HTML 模板整理并发一封汇总邮件（无新消息绝不打扰）。
- **ESP32-S3 双模自治与屏端配网**：
  - 支持在 1.83 寸触摸屏上直接扫描连接 2.4GHz Wi-Fi（内置 `Sym+` 完整 ASCII 符号键盘与 SNTP 自动校时），并实现「Android App 已连则走蓝牙本地托管，未连 App 则自动直连 TouchLink Server（`clean_hw` 纯净池）」双模仲裁。
- **安全与人工兜底**：
  - 手机悬浮球一键物理急停实时上报 `HUMAN_STOP_TRIGGERED` 并同步释放 ESP32 所有按键/触点；
  - 检测到 `FLAG_SECURE` 受保护界面自动转 `human_intervention` 挂起并回调通知人工接管。

---

## 快速开始

### 1. 启动多租户中控 Server

```bash
cd agent_server
cp .env.example .env
uv sync --extra dev
uv run uvicorn app.main:app --host 0.0.0.0 --port 8000 --reload
```

- 首次启动会自动初始化默认租户（`X-API-Key: tk_demo_local_dev_key`）、微信/抖音巡检应用组、每 10 分钟定时任务与演示设备（`touchlink-demo-01` / `devtok_demo_local_dev_token`）。
- 完整 API 文档：`http://127.0.0.1:8000/docs`
- 邮件配置及手动触发命令见 [`agent_server/README.md`](agent_server/README.md)。

### 2. 编译安装 Android 节点

```bash
cd android_agent
./gradlew assembleDebug
# 安装 app/build/outputs/apk/debug/app-debug.apk 到 Android 手机
```

#### 可选：启用本机 PP-OCRv4 第二识别器（试点构建）

普通构建不包含任何 ONNX Runtime 依赖或识别权重（APK 依赖与体积保持不变）。若需为试点构建启用同帧低分二次核实（Maven Central `com.microsoft.onnxruntime:onnxruntime-android:1.32.0` + 离线 PP-OCRv4 rec），从 `rapidocr-onnxruntime==1.4.4` 获取 `ch_PP-OCRv4_rec_infer.onnx` 后，通过显式 Gradle 属性传入本地路径（构建时会自动校验 SHA-256 为 `48fc40f24f6d2a207a2b1091d3437eb3cc3eb6b676dc3ef9c37384005483683b`，并仅将该文件写入构建期生成的 asset 目录）：

```bash
cd android_agent
./gradlew assembleDebug -Ptouchlink.ppocrRecModelPath=/path/to/ch_PP-OCRv4_rec_infer.onnx
```

在手机上开启 **无障碍服务 → TouchLink · 灵指无障碍执行**，蓝牙配对 `TouchLink`（ESP32-S3），在 App 右上角「配置」中填入 Server WS 地址、Device ID 与 Token，点击 **「接入 Server 托管」** 即可。

### 3. 烧录 ESP32-S3 硬件固件（可选，开启 L3 硬件兜底）

```bash
cd esp_agent
idf.py set-target esp32s3
idf.py build flash monitor
```

硬件默认适配 Waveshare ESP32-S3-Touch-LCD-1.83（带触摸状态屏与急停按钮），上电后广播蓝牙设备 **`TouchLink`**。

---

## 运行自动化测试

```bash
cd agent_server
uv run pytest -v
```

## License

[MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)
