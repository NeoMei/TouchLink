# TouchLink（灵指）任务管理与悬赏执行平台 — 深度产品设计文档（PRD & Architecture）

> **文档版本**：v1.0（基于 TouchLink v0.4.1 现状演进）  
> **适用范围**：`agent_server`（Server 控台 & 悬赏中枢）、`android_agent`（App 任务客户端 & 录制工坊）、`esp_agent`（ESP32-S3 物理可信执行硬件）  
> **前置架构基线**：[docs/system_design.md](./system_design.md)

---

## 1. 背景洞察与产品升级定位

### 1.1 当前痛点（为什么“有能力，却看不到任务”）
TouchLink 已经具备了行业领先的端云底层能力：
- **执行层**：L1 原生 Intent + L2 多窗口无障碍/SoM + L3 ESP32-S3 物理 BLE HID 拟人触控与双指手势；
- **业务能力**：已沉淀 `wechat_video_archive`（微信视频号 → 元宝分析 → AgentWiki 自动归档）、`wechat_msg_check`、`douyin_msg_check`、`general_agent` 等实战 Handler；
- **调度层**：多租户隔离、能力标签路由（`standard` vs `clean_hw`）、设备 Lease 独占锁、步间审计（`TaskStep`）。

但当前系统仍是**纯 API / 开发者驱动的“黑盒引擎”**，存在四个核心断点：
1. **不可见**：服务端没有可视化管理界面，昨日刚完成的「微信视频号归档」等任务只能靠 `curl`/API 创建与轮询，无法直观查看任务列表、运行步骤、截图证据和产出物；
2. **难生产**：新增一个任务必须写 Python `BaseAppGroupHandler` 代码，普通运营和用户无法通过“在手机上操作一遍（录制）”或“在网页上传配置”快速沉淀新任务；
3. **无交互闭环**：Android App 目前只是一个连接调试面板（连蓝牙、连 WS、看日志），用户无法在 App 内主动浏览任务、领单执行、查看并确认提交结果；
4. **缺价值激励**：TouchLink 拥有真机 + 实体硬件 HID 的天然防风控优势，非常适合承接真实移动端微任务，但缺少**悬赏发布、资金托管、验真结算与奖励金激励**闭环，无法从个人工具进化为双边众包任务网络。

### 1.2 产品新定位
将 TouchLink 升级为 **「软硬双驱的可视化任务编排与悬赏执行平台（TouchLink Task & Bounty Platform）」**，一套底座同时支撑两种使用形态：

| 使用形态 | 目标用户 | 典型场景 | 可见范围与结算 |
| :--- | :--- | :--- | :--- |
| **形态 A：私有/团队自动化任务** | 个人极客、B 端租户运营 | 微信视频号自动归档到 AgentWiki、每日微信/抖音新消息巡检、定时自测 | **私有可见（Private / Tenant）**，仅派发给自有设备，免赏金（0 元内部调度） |
| **形态 B：公开众包悬赏市场（B2C / C2C）** | 平台方、C 端发单者、C 端执行者（接单人）、录制创作者 | 公开商品比价/核价、公开社媒内容调研采集、App 兼容性真机实测、公开活动页面信息采集、自定义录制流程众包 | **公开可见（Public Marketplace）**，托管奖励金、验真后自动结算、支持录制模板分成 |

> [!IMPORTANT]
> **核心安全原则**：私有任务（如个人微信聊天/文件传输助手视频号归档）与公开悬赏任务在模型层和风控层**硬隔离**。涉及个人隐私数据的蓝图默认锁定为 `private`，禁止一键发布到公开广场；公开悬赏仅允许合规的公开信息采集、公开页面验证等任务。

---

## 2. 核心领域抽象：三层任务模型（Blueprint → Bounty → Execution）

为了同时解决“任务可视化管理”、“App 录制上传”、“Server 上传发布”、“多人悬赏抢单”与“兼容现有 `AppGroup`/`Task` 架构”，将“任务”拆解为清晰的三层对象：

```mermaid
flowchart LR
    subgraph L1["第一层：任务蓝图 (TaskBlueprint)"]
        B1["内置代码 Handler<br/>(如 wechat_video_archive)"]
        B2["App 示教录制编译<br/>(Workflow DSL v1/v2)"]
        B3["Server 上传导入<br/>(JSON/YAML 流程包)"]
        B4["自然语言自主目标<br/>(general_agent Prompt)"]
    end

    subgraph L2["第二层：任务发布单 / 悬赏单 (TaskBounty)"]
        O1["私有自用任务单<br/>(visibility=private, reward=0)"]
        O2["官方/租户悬赏单<br/>(Server 后台建立并发布)"]
        O3["C2C 用户悬赏单<br/>(App 端托管赏金发布)"]
    end

    subgraph L3["第三层：执行实例与交付 (TaskExecution -> 扩展现有 Task)"]
        E1["用户 A 认领执行 #1<br/>(Step回放 + 证据链 + 结算)"]
        E2["用户 B 认领执行 #2<br/>(Step回放 + 证据链 + 结算)"]
        E3["自有设备定时执行 #3<br/>(Push 托管模式)"]
    end

    B1 & B2 & B3 & B4 -->|绑定版本 + 参数模板| O1 & O2 & O3
    O1 & O2 & O3 -->|按配额/能力认领或派发| E1 & E2 & E3
```

### 2.1 三层对象职责边界
1. **`TaskBlueprint`（任务蓝图 / 技能配方）**：定义 **“怎么做”**
   - 回答：目标 App 是谁、执行步骤是什么、需要哪些输入参数（`input_schema`）、产出什么结构化结果（`output_schema`）、需要什么设备能力（`a11y` / `esp32_touch`）、推荐防风控等级（`natural` / `stealth`）。
   - **无缝兼容现有资产**：系统启动时，现有的内置 `AppGroup`（包括昨天的 `wechat_video_archive`、`wechat_msg_check`、`douyin_msg_check`、`general_agent`）会自动映射为 **官方内置蓝图（`source_type = builtin_handler`）**，第一时间就能在管理界面和 App 里看到、配置并运行！
2. **`TaskBounty`（任务发布单 / 悬赏单）**：定义 **“做什么、给多少钱、谁能接、怎么验”**
   - 绑定某个 `TaskBlueprint` 的固定版本，填入具体参数（如采集关键词、目标视频号/链接、Space ID 等）；
   - 定义分发模式：**`push_managed`（服务端主动派给托管设备，如定时巡检）** 或 **`pull_marketplace`（发布到任务广场，由 App 用户浏览领取）**；
   - 定义悬赏与预算：总份数 `quota_total`、单份奖励金 `reward_cents`、硬件加成 `hw_bonus_cents`（使用 ESP32 物理节点额外激励）、截止时间、验收模式（`auto_verify` / `vlm_assisted` / `manual_review`）。
3. **`TaskExecution`（认领与执行实例，直接扩展现有 `tasks` 表）**：定义 **“谁在跑、跑到哪一步、结果真不真、钱发没发”**
   - 每次认领（Claim）或服务端派发都会生成一条 `Task` 记录，关联 `bounty_id`、`claimer_user_id`、`assigned_device_id`；
   - 全程复用现有 `TaskStep` 记录每一步的 `L1/L2/L3` 通道、降级原因、耗时、UI Tree 摘要与关键帧截图，作为**不可伪造的执行证据链（Execution Attestation）**；
   - 执行完毕后生成 `TaskSubmission`（结构化交付物 + 证据摘要 + 审核结论 + 奖励金流水 ID）。

---

## 3. 角色体系与核心生命周期状态机

### 3.1 四类产品角色
| 角色 | 入口端 | 核心诉求与权限 |
| :--- | :--- | :--- |
| **平台管理员（Admin）** | Server Web Console | 全局大盘监控、蓝图与悬赏合规审核、内置任务管理、争议仲裁、提现审批、风控黑名单配置 |
| **租户运营（Tenant Ops）** | Server Web Console | 管理本租户自有设备池与内置任务（如视频号归档）、上传工作流、批量发布任务/悬赏、验收数据结果与导出 |
| **C 端发单者（Requester）** | Android App（及 Web） | 用录制流程/模板/自然语言发悬赏、设置奖励金与份数、托管资金、查看进度、验收成果或退回剩余赏金 |
| **C 端执行者 & 创作者（Worker / Creator）** | Android App | 逛任务广场抢单、一键执行任务（支持人工介入/急停）、确认反馈结果、领取奖励金；录制并上传高质量蓝图赚取模板分成 |

### 3.2 悬赏单（`TaskBounty`）与执行交付（`TaskExecution`）状态机

```mermaid
stateDiagram-v2
    direction LR
    state "TaskBounty (任务发布单)" as Bounty {
        [*] --> draft: 新建草稿 / 上传待配
        draft --> pending_review: 提交公开悬赏(合规审核)
        draft --> published: 私有任务直接发布 / 免审发布
        pending_review --> published: 审核通过 + 资金托管冻结成功
        pending_review --> rejected_listing: 含敏感操作/驳回
        published --> paused: 发布者暂停接单
        paused --> published: 恢复接单
        published --> completed: 全部名额验收完成
        published --> expired: 到达截止时间(退回剩余冻结金)
        published --> cancelled: 手动下架(退回未占用冻结金)
    }
```

```mermaid
stateDiagram-v2
    [*] --> claimed: App 用户领取任务 / Server 派单(锁定1份名额)
    claimed --> running: 端云建立执行会话(Lease锁定设备)
    claimed --> expired_claim: 超时未启动(自动释放名额回池)
    running --> human_intervention: 遇验证码 / FLAG_SECURE / 用户暂停
    human_intervention --> running: 人工处理完成并恢复
    running --> await_submit: 执行结束(端侧展示结果与脱敏预览)
    running --> failed: 执行报错 / 用户急停(释放名额)
    await_submit --> verifying: 用户确认提交反馈(附证据链)
    await_submit --> cancelled: 用户放弃提交(释放名额)
    verifying --> approved: 自动验真 / VLM核验 / 发单者通过
    verifying --> manual_review: 需人工复核(超时24h自动通过防白嫖)
    manual_review --> approved: 发单者确认通过 / 超时自动放款
    manual_review --> rejected: 发单者驳回(须填理由)
    rejected --> disputed: 执行者发起平台申诉
    disputed --> approved: 平台仲裁支持执行者
    disputed --> rejected_final: 平台仲裁维持驳回(释放名额)
    approved --> rewarded: 托管资金解冻入账执行者钱包(幂等流水)
```

---

## 4. Server 端 Web 管理后台设计（TouchLink Console）

### 4.1 信息架构（IA）与导航设计
Server 端提供一个现代、高信息密度的 Web 管理台（建议路径 `/console`，与现有 FastAPI `/api/v1` 同源部署或独立前端工程构建为静态资源挂载），包含 **7 大核心模块**：

```text
TouchLink Console (Server 管理后台)
├── 1. 总览大盘 (Dashboard)           — 实时设备池/任务吞吐/L3降级率/资金托管概览/快捷触发
├── 2. 任务蓝图库 (Blueprints)        — 内置任务(视频号归档等)、App上传录制审核、JSON上传、可视化流程编辑器
├── 3. 任务与悬赏中心 (Tasks/Bounties)— 建立任务、配置参数/赏金/配额、发布上下架、定时巡检(Cron)
├── 4. 执行监控与回放 (Executions)    — 全部执行实例列表、步骤时间轴回放、SoM/截图对比、远程急停/人工恢复
├── 5. 成果验收与仲裁 (Reviews)       — 待审核交付物、自动验真评分、VLM证据核对、申诉仲裁台
├── 6. 设备池与风控 (Devices & Risk)  — 在线Android/ESP32设备、电量/能力标签、纯净池隔离、防作弊日志
└── 7. 钱包与账本 (Wallet & Ledger)   — 托管资金池总账、赏金流水、分成明细、提现审核、租户API Key管理
```

### 4.2 关键页面深度设计

#### 页面 1：任务蓝图库（解决“建立任务 + 上传任务 + 看见昨日视频号任务”）
- **蓝图卡片/表格视图**：
  - 顶部标签页：`全部蓝图` | `官方内置（含视频号归档）` | `App 录制上传` | `手工上传 DSL` | `待审核`。
  - 每条蓝图卡片展示：图标与名称、来源标签（`内置 Handler` / `App 录制` / `JSON 导入`）、目标 App 包名（如 `com.tencent.mm`）、所需能力徽章（`L2 无障碍` / `L3 ESP32 硬件推荐`）、最新版本（`v1.2`）、历史成功率、平均耗时、使用次数。
  - **快捷操作**：`一键试跑（Dry-Run）`、`基于此蓝图发布任务`、`编辑流程/参数`、`导出 JSON`。
- **上传任务（Import & Upload）弹窗/页面**：
  - 支持拖拽上传 `.json` / `.yaml` / `.tlpkg`（TouchLink 蓝图包，包含 `manifest.json` + `workflow.dsl.json` + 视觉锚点缩略图）；
  - 上传后自动执行 **Schema 静态校验 + 敏感包名安全扫描**（若命中银行/支付/短信验证码等高危包名且尝试设为公开，直接标红拦截）；
  - 支持查看 App 端用户录制上传的原始轨迹，一键点击 **「AI 泛化编译」**，在右侧对比原始点击序列与编译后的声明式步骤。
- **可视化蓝图编辑器（轻量节点流）**：
  - 左侧：输入参数定义器（如 `max_videos_per_run: integer`、`space_id: string`、`keyword: string`）+ 输出字段 Schema 定义器；
  - 中间：步骤时间轴卡片（每个步骤显示动作类型 `open_app` / `long_click_node` / `tap_coord` / `extract_text` / `vlm_locate`、选择器锚点、视觉截图锚点、降级策略 `auto -> esp32`、等待区间）；
  - 右侧：验收规则配置（如“必填字段非空”、“URL 匹配正则”、“VLM 核对最终截图一致性”）。

#### 页面 2：建立与发布任务向导（Task & Bounty Publisher）
管理员或运营通过 **4 步向导** 建立并发布一个任务：
1. **选择蓝图与可见性**：
   - 选蓝图（如选择「微信视频号 → 元宝 → AgentWiki 自动归档」或新上传的「商品比价采集」）；
   - 选模式：**「自有设备托管执行（Push）」**（支持立即执行或挂载 `ScheduledJob` 定时调度）或 **「发布到任务广场悬赏（Pull）」**。
2. **配置任务参数与批量发单**：
   - 根据蓝图的 `input_schema` 自动渲染动态表单（比如视频号归档直接显示：源会话=`wjcszs`、单次上限=`3`、目标 AgentWiki Space ID、标签=`["视频号","元宝"]`）；
   - 支持 **CSV / JSON 批量导入参数**，一次性裂变出 N 个子任务或 N 份不同参数的众包名额。
3. **设备门槛与防风控策略**：
   - 必选能力：`intent + a11y` / `clean_os + esp32_touch`；
   - 目标 App 预检：要求接单手机已安装指定包名（利用现有 `Device.installed_packages` 实时过滤）；
   - 拟人等级：`natural` / `stealth`；单设备最大领取次数 & 冷却间隔。
4. **悬赏金额与验收规则（公开悬赏时必填）**：
   - 招募总份数、单份基础赏金（如 `¥2.00`）、ESP32 硬件可信执行加成（如 `+¥0.50`）、超时自动回收时长（如领单后 15 分钟未执行释放）；
   - 验收策略：`全自动 Schema+证据校验（秒结）` / `VLM 智能复核` / `发单人人工验收（24h 超时自动通过）`；
   - 点击 **「预览并发布」**：私有任务直接入队/上架，公开悬赏原子冻结对应预算并上架至 App 任务广场。

#### 页面 3：执行监控与步骤回放器（看得清每一步发生了什么）
解决“任务跑完了不知道过程对不对、卡在哪一步”的核心页面：
- **顶部任务摘要栏**：任务 ID、关联蓝图/悬赏单、执行者 & 设备型号（含是否连 ESP32）、当前状态徽章、总耗时、通道占比条（如 `L1 20% | L2 35% | L3 ESP32 45%`）、远程操作按钮（`急停 Cancel`、`人工恢复 Resume`、`重新派发`）。
- **左侧：步骤时间轴（`TaskStep` 列表）**：
  - 逐条列出 Step 1 ~ Step N：动作摘要、请求通道 vs 实际通道（降级步骤标橙色提示 `fallback_reason`）、耗时 `ms`、状态灯。
- **中间：可视化现场回放区**：
  - 展示该步骤对应的截屏/SoM 标注图，叠加点击坐标十字准星或滑动轨迹箭头；
  - 可切换查看精简 UI 树 Diff（`ui_diff`）与 LLM/Handler 决策理由（`analysis_decision`）。
- **右侧：结构化产出物与证据面板**：
  - 美化渲染 `output_result`（例如昨日的「微信视频号归档」直接以图文卡片展示归档成功的视频封面、作者、标题、原视频链接、AgentWiki 跳转链接！）；
  - 审核操作区（如处于 `manual_review`：一键 `通过并放款` / `驳回并说明原因`）。

---

## 5. Android App 端深度产品设计（TouchLink App v2.0）

当前 `MainActivity.kt` 是一张包含设备状态、模式切换与原始日志的单页界面。升级为 **4 个主 Tab 底部导航 + 双态全局悬浮球**，兼顾“普通用户的任务/悬赏/收益体验”与“极客原有的本地调试/托管能力”。

### 5.1 App 信息架构与页面草图

```text
┌───────────────────────────────────────────────────────────┐
│ TouchLink · 灵指                       [🔔消息] [⚙️配置]  │
├───────────────────────────────────────────────────────────┤
│  Tab 1: 任务广场     Tab 2: 录制工坊     Tab 3: 发单/我的    Tab 4: 设备/钱包 │
│  (浏览/筛选/领单)    (示教录制/上传)    (悬赏发单/验收/进度) (ESP32/托管/收益) │
└───────────────────────────────────────────────────────────┘
```

### 5.2 四大核心 Tab 详细设计

#### Tab 1：任务广场（获取任务 & 一键执行）
- **顶部快捷胶囊区**：
  - 环境就绪状态条（绿灯：`L2 无障碍就绪 + L3 ESP32 硬件加成已激活`；若未开无障碍提示一键开启）；
  - 分类筛选：`推荐`、`我的私有任务`（置顶显示自己的视频号归档等私有任务！）、`极速秒结`、`ESP32 高赏金专享`、`社媒/内容`、`电商/比价`。
- **任务卡片设计（高转化、透明预期）**：
  ```text
  ┌──────────────────────────────────────────────────────┐
  │ [ESP32专享 +¥0.5]  采集某公开商品实时价格与评价    ¥3.50 │
  │ 目标App: 某电商 · 预计耗时 45秒 · 极速自动验真         │
  │ 剩余名额: 12/50  · 发单人信用 99% · 要求: A11y+ESP32  │
  │                              [查看详情]  [领取并执行] │
  └──────────────────────────────────────────────────────┘
  ```
  - **智能设备匹配预检**：App 根据本机 `capabilities`（是否连 ESP32、是否开无障碍）和 `installed_packages` 自动标记每张卡片是否可接；不满足条件时清晰告知缺什么（如“需先安装目标 App”或“需连接 ESP32 硬件”），避免盲目领单失败。
- **任务详情与知情授权页**：
  - 展示：任务目标、将打开的 App 列表、大致步骤预览、隐私承诺徽章（“不读取短信/密码，执行完自动清空剪贴板并回桌面”）、验收标准、赏金构成（基础赏金 + 硬件加成）。
  - 点击 **「领取任务」**：向 Server 请求 `POST /api/v1/bounties/{id}/claim` 锁住 1 个名额（默认保留 15 分钟有效窗口），随后弹出两个选项：**「立即在本机执行」** 或 **「稍后在我的任务中执行」**。

#### Tab 2：录制工坊（录制并上传任务 — 核心护城河）
普通用户不用写一行代码，通过 **“示范操作一遍 → AI 自动整理 → 试跑验证 → 上传发布”** 即可创造新任务：
1. **录制准备页**：
   - 输入任务名称、简短目标描述（例如“把微信文件传输助手里的视频号转发给元宝并复制总结”）、选择起始 App；
   - 选择隐私保护开关：**「自动遮罩密码与敏感输入框（强制开启）」**、**「上传前自动对头像/昵称模糊打码」**；
   - 点击 **「启动悬浮录制球」**，App 自动退到后台并拉起目标 App。
2. **悬浮录制胶囊（复用并扩展 `FloatingBallController`）**：
   - 在屏幕边缘悬浮半透明红点胶囊，避免遮挡主操作区：
     `[ 🔴 00:18 · 4步 ]  [ 📌 设为变量 ]  [ 📥 标记采集 ]  [ ⏹ 结束 ]`
   - 用户像平时一样正常点击、长按、滑动、输入文字；
   - **两个高价值人工标注热键**：
     - 点 **`📌 设为变量`**：将刚输入的一段文本（如搜索词）或刚点选的条目标记为动态参数（如 `{{keyword}}`），录制完自动生成表单输入项；
     - 点 **`📥 标记采集`**：告诉系统“这一页的文本/剪贴板/截图就是任务要提取的最终结果”，并在弹窗里给结果字段起个名（如 `summary_text`、`price`）。
3. **录制后整理与上传页（Review & Compile）**：
   - 结束录制回到 App，展示刚录制的**步骤卡片列表**（每步带缩略图、点击红点标记、识别出的控件文本/坐标、动作耗时）；
   - 用户可**删除误触步骤**、**合并多余等待**、**勾选隐私遮罩框**；
   - 点击 **「上传并 AI 编译为标准任务」**：
     - 上传精简事件轨迹 + 关键帧局部截图到 Server；
     - 云端编译服务（VLM + LLM）自动清洗噪声、生成通用 `Workflow DSL`、自动补全容错重试与 L3 降级策略、生成人类可读说明与输入/输出 Schema；
   - **一键本机回放自检（Dry-Run）**：先在自己手机跑一遍验证 100% 跑通；
   - **三大发布去向**：
     1. **保存为我的私有任务**（仅自己可见，可随时执行或加定时）；
     2. **投稿到平台蓝图市场**（审核通过后，别人用你的蓝图发悬赏，你每单可拿 **5%~10% 创作者分成**！）；
     3. **直接用它发布悬赏任务**（跳转 Tab 3，直接设赏金找别人帮你跑）。

#### Tab 3：发单 & 我的任务（C2C 悬赏发单 + 执行与反馈结果 + 验收）
顶部双分段切换：**「我接的任务」** | **「我发的悬赏」**，右下角常驻悬浮按钮 **`+ 发布悬赏`**。

- **子页 A：我接的任务（执行 → 反馈结果 → 领奖全闭环）**
  - 分栏：`待执行/执行中` | `待确认提交` | `验收中` | `已完成/已驳回`；
  - **执行中交互**：
    - 启动任务后切入目标 App，悬浮球切换为**执行态**：`[ 🛑 停 ]  视频号归档 · 第 4/12 步  [ ◉ ]`；
    - 若遇到验证码/`FLAG_SECURE`/需人工确认，手机震动 + 悬浮球变琥珀色提示 **「需人工处理，完成后点继续」**，人工处理完点悬浮球「继续」即刻调用 `/resume` 续跑；
    - 随时点击红色「停」毫秒级物理急停（含 ESP32 释放触点）。
  - **反馈任务结果页（关键闭环页面）**：
    - 执行完成后 App 自动跳回「结果确认与反馈页」；
    - 清晰展示**本次采集到的结构化结果**（文本/表格/图片缩略图）和**即将上传的证据快照**（确保用户对上传内容知情透明，无隐私泄露）；
    - 用户可补充执行备注（如“页面加载较慢但已完整获取”），点击 **「确认提交结果」**；
    - 若任务执行失败，用户可选择「重试（消耗 1 次重跑机会）」或「反馈异常原因（如 App 改版/目标内容已删除）并放弃释放名额」；
    - 验收通过后，页面弹出清晰的**奖励到账反馈动画**（`+¥3.50 已入账钱包`）或一键点击 **「领取奖励金」**（支持“自动入账”或“手动开宝箱领取”增强仪式感，底层采用同一幂等领奖接口）。

- **子页 B：我发的悬赏（App 端发布悬赏 & 验收放款）**
  - 点击 **`+ 发布悬赏`** 进入 4 步极简发单流：
    1. **选任务来源**：`我的录制蓝图` / `官方与社区模板` / `一句话描述（AI 自主执行）`；
    2. **填任务内容**：填写参数（如关键词/链接/要求）与期望拿到的数据字段；
    3. **设奖励金与名额**：
       - 单份赏金（支持滑块/预设档位 `¥1 / ¥2 / ¥5 / 自定义`）× 招募份数；
       - 可选勾选 **「仅限 ESP32 物理硬件节点接单」**（系统自动建议合理硬件溢价，提升真实性与抗风控成功率）；
       - 验收方式：`系统自动验真（推荐，接单更快）` 或 `我亲自验收（24h 内未操作自动通过）`；
       - 实时计算明细：`悬赏总额 + 平台技术服务费 + (可选)模板作者分成 = 需冻结金额`。
    4. **确认托管并发布**：输入支付/钱包确认，冻结预算，立即上架广场（首次/高风险单进入快速机审+人审）。
  - **发单管理与成果验收**：
    - 进度卡显示：`已验收 6 / 待审核 2 / 执行中 1 / 剩余 1`；
    - 点击待审核成果卡片，查看对方提交的结构化数据 + 执行证据截图 + 机器验真得分，一键 **`通过并放款`** 或 **`驳回（须选理由）`**；
    - 支持随时 **「一键导出全部成果（JSON / CSV / 推送至 AgentWiki）」**，以及 **「提前结束并退回未用赏金」**。

#### Tab 4：设备 & 钱包（奖励金体系 + 现有节点控制融合）
- **上半区：我的钱包与奖励金**
  - 醒目展示：**可用余额（可提现/可发悬赏）**、**审核待入账**、**发单冻结中**、**累计已赚取**；
  - 快捷入口：**`领取待领奖励`**（汇总所有已验收待手动领取的赏金一键入账）、**`充值（用于发悬赏）`**、**`提现`**、**`账单流水`**；
  - **节点等级与加成卡**：展示我的执行信用分（0–100）、历史通过率、当前硬件等级（`普通软件节点 1.0x` vs `ESP32 物理认证节点 1.25x 优先派单`）。
- **下半区：TouchLink 节点与极客控制台（无缝保留现有全部功能）**
  - L2 无障碍开关与状态、L3 ESP32-S3 BLE 配对/Ping/电量；
  - **「开启后台托管自动接单」** 开关（可配置白名单任务类型、最低赏金门槛、仅充电亮屏时运行，利用闲置手机自动接单赚收益！）；
  - 保留 **「本机混合自主调试模式」** 入口与实时运行日志折叠面板，不丢失任何开发调试便利性。

---

## 6. 五大核心机制深度设计

### 6.1 机制一：示教录制与 AI 泛化编译引擎（`Record-to-Blueprint`）

在 Android 上做“录制回放”最大的坑是：**纯坐标录制换一台手机就歪，纯无障碍录制遇到微信/抖音/游戏（`node_count = 0`）就瞎**。TouchLink 的软硬双驱底座正好能根治这个问题！

#### 1. 端侧多信号录制采集（`ActionRecorder`）
在 `AgentAccessibilityService.onAccessibilityEvent` 与悬浮窗协作下，录制开启时捕获四路信号：
- **事件信号**：`TYPE_WINDOW_STATE_CHANGED`（页面切换）、`TYPE_VIEW_CLICKED`、`TYPE_VIEW_LONG_CLICKED`、`TYPE_VIEW_TEXT_CHANGED`（防抖 600ms 合并为一次最终文本输入）、`TYPE_VIEW_SCROLLED`（合并连续滚动方向与位移）；
- **无障碍盲区补充（针对微信等 `node_count=0` App）**：如果开启了 ESP32 物理外设录制或在盲区页面点击，通过**操作前后两帧低分辨率截图差分（Visual Diff）+ 关键帧记录**（或录屏事件流），由云端 VLM 反推用户点击的视觉目标（如“长按视频号卡片”、“点击转发”）；
- **三层混合定位锚点（Hybrid Locator）**：每个录制步骤同时保存：
  1. `semantic`：`res_id`、`text`、`desc`、`cls`（优先走 L2 跨分辨率最稳）；
  2. `visual_patch`：目标区域 128×128 裁剪图 + 周围语义描述（无障碍失效时由 VLM/模板匹配重新定位）；
  3. `norm_coord`：`[0..1000]` 归一化兜底坐标（同构布局直接兜底）。
- **端侧前置隐私脱敏**：
  - 检测到 `isPassword == true` 直接丢弃文本内容并标记为 `requires_human_intervention`；
  - 录制中若用户输入了手机号/邮箱/身份证正则匹配内容，端侧自动弹窗建议转为参数插槽 `{{param}}` 而非明文写死进蓝图。

#### 2. 声明式任务蓝图 DSL（`Workflow DSL v1`）
云端编译器将原始录制事件清洗、去重、泛化为标准 JSON DSL，**`BlueprintRunnerHandler`（新增通用 Handler）** 可以直接解释执行它，而无需写新 Python 代码！

```json
{
  "dsl_version": "1.0",
  "meta": {
    "name": "微信视频号转发元宝提取摘要",
    "target_packages": ["com.tencent.mm"],
    "humanize": "stealth",
    "default_executor": "auto",
    "fallback": "esp32"
  },
  "input_schema": {
    "source_chat_query": { "type": "string", "title": "目标会话拼音", "default": "wjcszs" },
    "max_items": { "type": "integer", "title": "最多处理条数", "default": 3, "min": 1, "max": 10 }
  },
  "output_schema": {
    "items": {
      "type": "array",
      "items": {
        "title": "string",
        "author": "string",
        "video_url": "string",
        "analysis_text": "string"
      }
    }
  },
  "steps": [
    {
      "id": "s1",
      "name": "打开微信",
      "op": "open_app",
      "params": { "pkg": "com.tencent.mm" },
      "wait_after_ms": [1600, 2400]
    },
    {
      "id": "s2",
      "name": "点击搜索并进入目标会话",
      "op": "tap",
      "locator": {
        "semantic": { "desc": "搜索" },
        "visual_prompt": "微信首页右上角放大镜搜索图标",
        "fallback_coord": [830, 78]
      },
      "wait_after_ms": [900, 1400]
    },
    {
      "id": "s3",
      "name": "输入会话检索词",
      "op": "set_text",
      "params": { "text": "{{input.source_chat_query}}" },
      "locator": { "semantic": { "cls": "EditText" }, "fallback_coord": [460, 88] }
    },
    {
      "id": "s4",
      "name": "视觉提取页面卡片并存入上下文",
      "op": "vlm_extract",
      "params": {
        "prompt": "提取当前可见视频卡片的作者与标题",
        "save_to": "ctx.detected_cards"
      }
    }
  ],
  "verification": {
    "mode": "auto_then_vlm",
    "required_fields": ["items"],
    "min_array_len": { "items": 1 },
    "require_evidence_screenshot": true
  }
}
```

> [!TIP]
> **四类执行引擎统一收口**：
> - 高复杂度固定状态机（如昨日的 `wechat_video_archive`）：`source_type = builtin_handler`，直接调用原 Python Handler；
> - 录制/上传的流程：`source_type = recorded_dsl` / `uploaded_dsl`，由新增的 `WorkflowDslHandler` 解释执行（每步支持语义定位 → 视觉定位 → ESP32 降级）；
> - 开放式自然语言悬赏：`source_type = agentic_prompt`，直接复用现有 `AgenticMobileHandler`。
> 四者在管理后台和 App 广场上呈现为**完全统一的任务卡片**！

---

### 6.2 机制二：任务分发双模式（Push 托管 + Pull 主动抢单）与断线续跑

现有 `TaskDispatcher` 仅支持 **Push 模式**（Server 轮询 `queued` 任务并自动挑空闲在线设备派发）。升级后支持双模式共存：

| 维度 | Push 托管模式（现有，保留增强） | Pull 主动领单模式（新增，用于 App 广场与悬赏） |
| :--- | :--- | :--- |
| **触发方式** | Server 后台建立私有任务 / Cron 定时任务 / 开启自动接单的托管机 | 用户在 App 广场浏览，主动点击「领取并执行」 |
| **设备绑定** | 调度器按能力标签选空闲设备并加 Redis/Memory Lease | 用户认领时 `assigned_device_id = 当前手机`，进入 `claimed`，点击启动后加 Lease 并通过已连的 Reverse WS 立即开始编排 |
| **结果提交** | 自动完成并触发 Webhook / 邮件 / AgentWiki 入库 | 默认进入 `await_submit`：App 展示提取出的结构化结果与脱敏证据，用户确认后点「提交反馈」（托管自动接单模式可设为自动提交） |
| **超时回收** | 断线宽限期 + 启动孤儿任务回收 | 领单后 `claim_ttl_seconds`（默认 15 分钟）内未完成/未启动自动过期释放名额回广场，防止占坑不干 |

---

### 6.3 机制三：UniHub 统一账户与充值 + TouchLink 悬赏托管复式账本

TouchLink **不重复造用户系统和收银台**，而是将**身份认证与真金白银充值全面接入 UniHub**，同时在 TouchLink Server 内维护高并发、强事务的**悬赏托管与奖励金复式账本（Escrow & Double-Entry Ledger）**：

```mermaid
flowchart LR
    subgraph Auth["1. UniHub 统一身份"]
        WebUser["Web 管理台<br/>GET /login -> POST /api/apps/login/exchange"]
        AppUser["Android App<br/>POST /api/device/native/* -> Device Bearer"]
    end

    subgraph UniHubBilling["2. UniHub 统一收银台与充值"]
        WebHandoff["Web 充值/购买<br/>GET /handoff?action=recharge|checkout"]
        AppTopup["App 原生扫码充值<br/>POST /api/device/topups (微信/支付宝)"]
        AppCheckout["App 购买悬赏预算包<br/>POST /api/device/checkout"]
    end

    subgraph TouchLinkLedger["3. TouchLink 复式托管账本 (幂等同步)"]
        Sync["订单/充值核验入账<br/>(按 unihub_order_id / topup_id 幂等)"]
        Avail["available_cents<br/>(可用余额)"]
        Escrow["frozen_escrow_cents<br/>(发单冻结托管金)"]
        Claim["pending_claim_cents<br/>(执行者待领奖励金)"]
    end

    WebUser & AppUser --> Sync
    WebHandoff & AppTopup & AppCheckout --> Sync
    Sync -->|入账| Avail
    Avail -->|发悬赏冻结| Escrow
    Escrow -->|验收通过放款| Claim
    Claim -->|点击领取奖励金| Avail
    Escrow -->|撤单/过期退回| Avail
```

#### 1. UniHub 统一用户接入规范（严格遵循 UniHub 应用接入协议）
- **Server Web 管理后台（授权码交接模式）**：
  1. 浏览器跳转 `GET {UNIHUB_ORIGIN}/login?app_id={UNIHUB_APP_ID}&redirect_uri={CALLBACK}&state={STATE}`（注册走 `/register`，支持 `?ref=` 分销码透传）；
  2. 回调核验 `state` 后，TouchLink 后端用 `HTTP Basic (appId:clientSecret)` 调用 `POST {UNIHUB_ORIGIN}/api/apps/login/exchange` 换取唯一稳定的 `unihub_user_id`；
  3. 后端自动 upsert 本地 `users` 表并签发 TouchLink 会话 JWT（本地开发未配置 `UNIHUB_ORIGIN` 时，自动提供快捷开发登录便于离线联调）。
- **Android App 端（原生 JSON 设备认证流，APK 零内置 `clientSecret`）**：
  1. 动态读取登录方式：`GET /api/device/native/methods?appId={UNIHUB_APP_ID}`；
  2. 支持密码登录（`POST /api/device/native/login`）、短信/邮箱验证码登录与注册（`/code/send` + `/code/verify`，含 `referralCode` 选填与可选邮箱/手机互绑）、MFA（`/mfa`）、多账户付款主体选择（`/authorize`）；
  3. 取得 UniHub 8 小时 `accessToken`（Device Bearer）后，App 调用 TouchLink `POST /api/v1/auth/unihub/device-exchange`：
     - TouchLink Server 携带该 Bearer 实时向 UniHub `GET /api/device/session` 核验身份，获取 `user.id`、`name`、`email`、`phone`、`accountId`、`accessTier`；
     - 自动创建/更新本地 `users`，并**自动为当前 Android 手机签发绑定 `device_id + device_token`**，彻底免去手工配置 Token！
  - 注：需在 UniHub 服务端将 TouchLink 的 `appId` 登记并加入 `UNIHUB_NATIVE_APP_IDS` 白名单。

#### 2. UniHub 充值与 TouchLink 悬赏复式账本衔接
- **资金流入（全走 UniHub 通道，天然享受微信/支付宝/Stripe 收款、发票对账与 10% 全生态分销返佣）**：
  - **App 端扫码充值**：直接调用 UniHub `POST /api/device/topups`（`provider: "wechat" | "alipay"`, `amountMinor`, `idempotencyKey`）渲染原生收款二维码，并轮询 `GET /api/device/topups/:id` 等待 `status == "paid"`；随后可调用 `POST /api/device/checkout` 购买 TouchLink 应用在 UniHub 上架的「悬赏预算包」SKU，或由 TouchLink Server 调用 `POST /api/v1/wallet/sync-unihub` 拉取 `GET /api/device/store` 核验已支付充值单/已完成订单并按 `unihub_ref_id` 幂等记入 `available_cents`。
  - **Web 管理台充值**：跳转 UniHub `GET {UNIHUB_ORIGIN}/handoff?app_id=...&redirect_uri=...&action=recharge|checkout&state=...` 完成充值/购买后携原 `state` 返回控制台并自动同步余额。
- **TouchLink 内部强事务复式记账（三类子余额 + 唯一 `idempotency_key` 防双花）**：
  - `available_cents`：可用余额（可用于发悬赏、或按规则申请提现）；
  - `frozen_escrow_cents`：发单冻结托管金（仅能流向验收通过的执行者，或撤单/过期退回发单者）；
  - `pending_claim_cents`：已验收通过、等待执行者点击「领取奖励金」入账的待领赏金。
- **标准分录（单事务原子落库）**：
  - **UniHub 充值同步入账**：`External(UniHub) → User.available (+Amount)`；
  - **发布悬赏冻结**：`Requester.available (-Total) → Requester.frozen_escrow (+Total)`；
  - **验收通过放款**：`Requester.frozen_escrow (-UnitTotal) → Worker.pending_claim (+BaseReward + HwBonus) + Creator.available (+BlueprintRoyalty) + Platform.fee (+PlatformFee)`；
  - **用户点击领取奖励金**：`Worker.pending_claim (-Amount) → Worker.available (+Amount)`；
  - **撤单/过期退回**：`Requester.frozen_escrow (-Remain) → Requester.available (+Remain)`。

---

### 6.4 机制四：结果验真、硬件可信溢价与反作弊体系

众包任务最容易被羊毛党“写个脚本伪造接口 JSON 刷赏金”。TouchLink 拥有天然优势——**任务是在我们的端云闭环引擎里真实一步步跑出来的**：

1. **防线 1：执行证明链（Execution Attestation，杜绝裸调接口刷单）**
   - `POST /api/v1/executions/{task_id}/submit` **不接受凭空提交的孤立数据**；
   - 服务端强制校验：该 `task_id` 必须有完整的 `TaskStep` 执行轨迹（经过真实 Reverse WS 会话）、步骤数与耗时在合理人类分布区间内、且至少包含 1 帧由端侧 `AgentAccessibilityService`/`ScreenCaptureManager` 实时上传并计算 SHA-256 签名的关键帧截图证据。
2. **防线 2：三层渐进式验收（降本提速 + 防恶意拒付）**
   - **L1 规则自动验真（耗时 < 50ms，0 成本）**：校验 `output_result` 是否满足蓝图 `output_schema`、必填字段非空、链接/正则合法、未命中本悬赏单内重复指纹（防一稿多投）；
   - **L2 云端 VLM 证据交叉核验（按配置触发或抽检）**：把提交的结构化文本与最后一步的现场截图一起送轻量 VLM 判断“截图内容是否真实支撑提交的结果”，输出 `0~100` 置信分（≥85 自动通过，<50 自动驳回，50~85 转人工）；
   - **L3 人工复核 + 超时保护**：发单方人工复核时必须查看证据链；若 24h/48h 未处理且 L1+L2 均通过，**系统自动通过并放款**，保护执行者不被恶意白嫖；若被驳回，执行者可在 48h 内发起申诉由平台仲裁。
3. **防线 3：ESP32-S3 硬件可信分层（把硬件优势变成商业壁垒）**
   - 设备连接并认证过 `TouchLink` ESP32-S3 BLE HID 外设时，在注册握手中校验硬件芯片唯一 MAC/设备指纹并标记 `trust_tier = hardware_verified`；
   - 发单者可指定“仅硬件可信节点可接”并配置硬件溢价赏金，既大幅降低目标 App 风控封号风险，又反过来拉动 ESP32-S3 硬件的复购与留存！
4. **防线 4：信誉分与防刷风控**
   - 同一用户 / 同一设备指纹在同一悬赏单默认限领 1 份（可配置冷却期）；
   - 连续领单后超时不执行（占坑）或提交伪造数据触发信誉分扣除、冷却封禁。

---

### 6.5 机制五：隐私隔离与合规红线

1. **三档可见性硬隔离**：
   - `private`（仅本人/本机可见，如微信个人聊天/视频号归档）；
   - `tenant`（仅同企业/租户内设备与成员可见）；
   - `public`（公开悬赏广场，必须通过蓝图安全扫描与内容审核）。
2. **公开悬赏敏感红线清单（硬拦截）**：
   - 禁止公开悬赏操作以下包名/场景：银行与支付类 App、短信/验证码读取、通讯录导出、系统设置改密码、无授权的他人私密聊天抓取、以及任何违反平台条款的恶意刷量行为（刷假赞/假评论/水军）。
3. **端侧执行后强制清场**：
   - 复用现有 `env.reset` RPC，任务完成或中止后自动清空剪贴板、释放 ESP32 HID 按键、返回桌面，确保任务数据零残留。

---

## 7. 数据模型与接口演进设计（平滑扩展现有 `agent_server`）

### 7.1 增量 ER 实体关系图

```mermaid
erDiagram
    USER ||--|| WALLET : "owns"
    USER ||--o{ DEVICE : "binds (nullable)"
    USER ||--o{ TASK_BLUEPRINT : "creates"
    USER ||--o{ TASK_BOUNTY : "publishes"
    USER ||--o{ TASK : "claims_as_worker"

    TENANT ||--o{ TASK_BLUEPRINT : "owns (nullable)"
    TENANT ||--o{ TASK_BOUNTY : "publishes (nullable)"
    APP_GROUP ||--o| TASK_BLUEPRINT : "maps_builtin"

    TASK_BLUEPRINT ||--o{ TASK_BOUNTY : "instantiates"
    TASK_BOUNTY ||--o{ TASK : "spawns_executions"
    TASK ||--o{ TASK_STEP : "audit_trail"
    TASK ||--o| TASK_SUBMISSION : "produces"
    TASK_SUBMISSION ||--o| DISPUTE : "may_raise"
    WALLET ||--o{ LEDGER_ENTRY : "records"
```

### 7.2 核心新增数据表与现有表扩展

#### 新增表清单（`agent_server/app/db/models.py`）
1. **`users`（UniHub 映射用户账号表）**
   - `id` (`usr_xxx`), `unihub_user_id` (UK, nullable for local dev), `unihub_account_id`, `unihub_access_tier` (`paid|free`), `username`, `display_name`, `email`, `phone`, `role` (`user|tenant_ops|admin`), `tenant_id`（关联默认/企业租户）, `reputation_score` (默认 100), `status`, `created_at`
2. **`task_blueprints`（任务蓝图 / 模板库）**
   - `id` (`bp_xxx`), `tenant_id`, `creator_user_id`, `code`, `name`, `description`, `category`, `version`
   - `source_type` (`builtin_handler` | `recorded_dsl` | `uploaded_dsl` | `agentic_prompt`)
   - `app_group_code`（若为内置 Handler，直接关联现有 `AppGroup.code`，如 `wechat_video_archive`）
   - `target_packages` (JSON), `required_capabilities` (JSON), `policy_json` (JSON)
   - `dsl_json` (JSON，录制/上传的步骤定义), `raw_recording_ref` (原始录制存储路径)
   - `input_schema_json`, `output_schema_json`, `verification_policy_json`
   - `visibility` (`private` | `tenant` | `public`), `royalty_bps`（创作者分成基点，如 500 = 5%）
   - `review_status` (`draft` | `pending` | `approved` | `rejected`), `run_count`, `success_rate`, `created_at`, `updated_at`
3. **`task_bounties`（任务发布单 / 悬赏单）**
   - `id` (`bnt_xxx`), `blueprint_id`, `blueprint_version`, `tenant_id`, `publisher_user_id`
   - `title`, `description`, `visibility` (`private` | `tenant` | `public`), `dispatch_mode` (`push_managed` | `pull_marketplace`)
   - `input_payload` (JSON), `required_capabilities` (JSON), `required_packages` (JSON), `min_reputation`
   - `quota_total`, `quota_claimed`, `quota_completed`
   - `reward_cents`（单份基础赏金）, `hw_bonus_cents`（ESP32 硬件加成）, `fee_cents_per_unit`, `royalty_cents_per_unit`, `escrow_total_cents`, `escrow_remaining_cents`
   - `claim_ttl_seconds` (默认 900), `verify_mode` (`auto` | `vlm_assisted` | `manual`), `auto_approve_hours` (默认 24)
   - `status` (`draft` | `pending_review` | `published` | `paused` | `completed` | `expired` | `cancelled`)
   - `expires_at`, `created_at`, `published_at`
4. **`task_submissions`（结果反馈与验收表）**
   - `id` (`sub_xxx`), `task_id` (FK -> `tasks.id`, UK), `bounty_id`, `worker_user_id`
   - `result_payload` (JSON), `worker_note` (Text), `evidence_summary_json` (含步数、通道分布、关键帧截图 URLs、attestation_hash)
   - `auto_verify_score` (0–100), `auto_verify_detail` (JSON)
   - `review_status` (`pending` | `approved` | `rejected` | `disputed`), `reviewer_user_id`, `review_comment`, `reviewed_at`
   - `reward_status` (`unearned` | `claimable` | `claimed`), `reward_amount_cents`, `reward_claimed_at`
   - `submitted_at`
5. **`wallets` & `ledger_entries`（钱包与复式记账流水）**
   - `wallets`: `id`, `user_id` (UK), `available_cents`, `frozen_escrow_cents`, `pending_claim_cents`, `total_earned_cents`, `total_spent_cents`, `updated_at`
   - `ledger_entries`: `id`, `idempotency_key` (UK), `wallet_id`, `entry_type` (`topup|escrow_freeze|escrow_refund|reward_grant|reward_claim|royalty_earn|platform_fee|withdraw`), `amount_cents` (正负), `balance_bucket` (`available|frozen_escrow|pending_claim`), `ref_type`, `ref_id`, `memo`, `created_at`
6. **`disputes`（申诉仲裁表）**
   - `id`, `submission_id`, `raised_by_user_id`, `reason`, `evidence_urls`, `status` (`open|resolved_worker|resolved_publisher`), `admin_note`, `resolved_at`

#### 现有表最小增量字段（向后 100% 兼容）
- **`devices` 新增**：`owner_user_id` (nullable), `trust_tier` (`standard|hardware_verified`), `esp32_hw_fingerprint`, `auto_accept_bounties` (bool), `auto_accept_config_json`
- **`tasks` 新增**：`bounty_id` (nullable FK), `blueprint_id` (nullable FK), `worker_user_id` (nullable FK), `claim_expires_at` (nullable), `attestation_hash`

### 7.3 核心新增 API 与 WS 协议清单

#### A. UniHub 认证与钱包（`/api/v1/auth`, `/api/v1/wallet`）
- `GET /api/v1/auth/unihub/config`：返回前端/App 所需的公开 UniHub 配置（`origin`, `app_id`, `enabled`, `dev_login_enabled`）
- `GET /api/v1/auth/unihub/login-url` / `GET /api/v1/auth/unihub/callback`：Web 管理台 UniHub 授权码交接登录（Basic Auth 兑换 `userId` 并签发 TouchLink JWT）
- `POST /api/v1/auth/unihub/device-exchange`：Android App 提交 UniHub Device Bearer（来自 `/api/device/native/*`），后端实时调用 UniHub `GET /api/device/session` 核验身份，签发 TouchLink JWT 并**自动签发/绑定当前手机的 Device Token**
- `POST /api/v1/auth/dev-login`：仅开发模式可用的快捷演示账号登录（未配置 UniHub 时一键进入）
- `GET /api/v1/auth/me`：返回当前登录用户信息、角色、绑定设备与钱包摘要
- `GET /api/v1/wallet`：查看可用余额、待领奖励、发单冻结金、UniHub 同步状态与最近流水
- `POST /api/v1/wallet/unihub/handoff-url`：生成 Web 端跳往 UniHub `/handoff?action=recharge|checkout` 的安全交接 URL
- `POST /api/v1/wallet/unihub/sync`：携带 UniHub Device Bearer 核验 `GET /api/device/store` 中已支付充值单/已完成订单，按 `unihub_ref_id` 幂等同步入账至 TouchLink 可用余额
- `POST /api/v1/wallet/claim-rewards`：一键领取指定或全部 `claimable` 奖励金（幂等入账 `pending_claim -> available`）
- `POST /api/v1/wallet/dev-topup`（仅开发模式测试）/ `POST /api/v1/wallet/withdraw`（提现申请）

#### B. 任务蓝图与录制上传（`/api/v1/blueprints`）
- `GET /api/v1/blueprints`：分页查询蓝图库（含内置 `wechat_video_archive`、自录、上传、公开模板）
- `POST /api/v1/blueprints/upload`：Server 后台上传 JSON/YAML 蓝图包
- `POST /api/v1/blueprints/recordings`：App 上传原始示教录制轨迹 + 脱敏关键帧截图，返回 `blueprint_id` 与异步/同步 AI 编译后的 `Workflow DSL`
- `POST /api/v1/blueprints/{id}/compile`：重新触发云端 VLM/LLM 泛化编译
- `PUT /api/v1/blueprints/{id}`：在 Web 编辑器更新步骤、参数 Schema、验收规则
- `POST /api/v1/blueprints/{id}/dry-run`：指定设备一键试跑验证

#### C. 任务发布单与悬赏广场（`/api/v1/bounties`）
- `POST /api/v1/bounties`：建立任务单/悬赏单（支持 Server Web 与 App 端共用，发布公开悬赏自动冻结钱包余额）
- `GET /api/v1/bounties`：任务广场查询（支持按可见性、分类、赏金、本机 `capabilities` & `installed_packages` 智能过滤）
- `GET /api/v1/bounties/{id}`：查看悬赏详情、配额进度与验收标准
- `POST /api/v1/bounties/{id}/publish` / `pause` / `cancel`：上下架与撤单退回剩余托管金
- `POST /api/v1/bounties/{id}/claim`：App 用户抢单领取，返回新建的 `task_id` 与 `claim_expires_at`

#### D. 执行、反馈结果与验收（`/api/v1/executions`, `/api/v1/submissions`）
- `POST /api/v1/executions/{task_id}/start`：App 确认在本机启动已领取的任务（触发 `TaskDispatcher` 通过 WS 立即编排，或下发端侧 Blueprint）
- `POST /api/v1/executions/{task_id}/submit`：App 用户确认并提交结果反馈（附 `worker_note`，校验 `TaskStep` 证据链后触发自动/VLM 验真）
- `POST /api/v1/executions/{task_id}/abandon`：执行失败/放弃，释放名额并记录反馈原因
- `GET /api/v1/bounties/{id}/submissions`：发单者/管理员查看某悬赏单的所有提交成果
- `POST /api/v1/submissions/{id}/review`：发单者/管理员审核（`approve` 触发自动放款 / `reject` 退回名额）
- `POST /api/v1/submissions/{id}/dispute`：执行者发起申诉

#### E. Reverse WebSocket 新增事件（增量兼容）
- `Server → Device`：`bounty.offer`（向开启自动接单的设备推送匹配悬赏）、`task.progress`（向 App 悬浮球实时同步步骤名与进度 `step 4/12`）、`task.await_submit`（通知 App 弹出「结果确认与反馈页」展示提取数据）
- `Device → Server`：`recording.chunk`（可选流式上传大录制关键帧）

---

## 8. 分阶段落地路线图（先解燃眉之急，再建完整生态）

为了避免大而全迟迟不可用，建议分 **4 个清晰可验收的阶段** 渐进交付：

### Phase 1：可视化控制面 + 任务看得见、建得出、跑得动（解决当前最迫切痛点）
- **核心目标**：让昨日做的「微信视频号归档」及所有内置任务在 Server Web 后台和 App 上**立即可见、可建、可触发、可回放**。
- **交付物**：
  1. Server 数据层新增 `TaskBlueprint`、`TaskBounty`、`User`，并在启动 `bootstrap` 时自动将现有 `wechat_video_archive`、`wechat_msg_check`、`douyin_msg_check`、`general_agent` 注册为可见的官方蓝图与默认私有任务单；
  2. Server 端上线 **TouchLink Web 管理台 MVP**（React + Vite + Tailwind 或轻量化前后端一体）：总览大盘、蓝图库（含 JSON 上传任务）、发布任务向导、执行监控与 **TaskStep 时间轴+截图回放器**；
  3. Android App 升级底部导航，上线 **「任务列表（获取私有/已发布任务）→ 一键本机执行 → 结果预览与确认反馈」** 基础闭环。
- **验收标准**：在浏览器打开 Server 管理台即可看到「微信视频号归档」任务，能上传一个 JSON 任务并发布，在手机 App 上直接看到任务列表、点领取执行，并在网页上实时回放每一步截图与归档结果。

### Phase 2：App 端示教录制 + 云端 AI 编译（打通“录制并上传任务”）
- **核心目标**：任何人不用写代码，在手机上操作一遍就能生产可复用的跨机型任务。
- **交付物**：
  1. Android 端实现 `ActionRecorder`（无障碍事件 + 归一化坐标 + 关键帧截图 + 隐私遮罩）与悬浮录制胶囊（含「设为变量」「标记采集」热键）；
  2. Server 端实现 `RecordingCompilerService`（VLM/LLM 清洗泛化为 `Workflow DSL v1`）与 `WorkflowDslHandler` 通用执行引擎；
  3. Web 管理台支持审核、可视化微调与一键试跑用户上传的录制蓝图。
- **验收标准**：在手机上现场录制一段 5~8 步的操作，一键上传编译，并在另一台不同分辨率的 Android 手机上成功回放执行并回传结构化结果。

### Phase 3：C2C/B2C 悬赏广场 + 托管钱包 + 奖励金结算闭环
- **核心目标**：完整跑通“App/Server 发布悬赏设赏金 → 他人抢单执行 → 提交反馈与证据 → 验真放款 → 领取奖励金”。
- **交付物**：
  1. 完整 `Wallet` + `LedgerEntry` 复式记账与托管冻结/放款/退回引擎（先以平台赏金点/内测余额跑通）；
  2. App 端上线完整 **「悬赏广场」**、**「4 步发悬赏向导」**、**「成果验收台」**、**「我的钱包与一键领奖」**；
  3. 三层验真引擎（Schema 校验 + VLM 截图证据比对 + 人工复核 24h 超时自动放款）与申诉仲裁台。
- **验收标准**：用户 A 在 App 用刚录制的任务发布 1 份 `¥5.00` 悬赏（托管冻结）→ 用户 B 在另一台手机抢单执行并提交结果 → 验真通过后用户 B 成功领取奖励金，双边账本零误差。

### Phase 4：硬件可信溢价、自动托管接单与商业化加固
- **交付物**：
  - ESP32-S3 硬件指纹认证与 `hardware_verified` 专享高赏金通道；
  - 闲置手机“后台自动托管接单赚收益”策略引擎；
  - 蓝图创作者分成市场与真实支付/分账通道对接；
  - 完善反作弊风控模型与合规内容审核流水线。

---

## 9. 已确认的产品与技术决策（2026-12-17 定稿）

1. **Server Web 管理后台技术栈**：采用 **`React + TypeScript + Vite + Tailwind CSS`**（独立 `web_console/` 工程，构建产物由 `agent_server` FastAPI 挂载在 `/console`）。
2. **用户体系与充值结算**：全面接入 **UniHub**（Web 管理台走 `/login` + `/api/apps/login/exchange` + `/handoff`；Android App 走原生 `/api/device/native/*` + `/api/device/topups` 微信/支付宝扫码充值 + `/api/device/checkout`；TouchLink Server 维护悬赏冻结/放款/领奖复式托管账本，并与 UniHub 订单/充值幂等同步；本地无 UniHub 环境时自动提供开发模式平滑联调）。
3. **App 端自动设备绑定**：用户通过 UniHub 登录后，后端自动为手机签发绑定 `device_id + device_token`，免去手工配置。
4. **交付节奏**：按 **Phase 1（Server 管理台 + UniHub 登录/充值衔接 + 蓝图/悬赏/执行/反馈/钱包闭环 + App 4-Tab 升级）→ Phase 2（App 示教录制 + AI 编译 Workflow DSL）→ Phase 3/4（硬件可信溢价 + 规模化风控与分成）** 稳步交付。
