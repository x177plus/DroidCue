<div align="center">

<img src="./assets/logo.png" width="120" height="120" alt="DroidCue">

<h1>DroidCue</h1>

<p><b>会听你说话的 Android 手机助手</b> —— 看屏、决策、执行，关键操作先确认</p>

<p>
  <a href="./LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0--or--later-blue.svg" alt="License"></a>
  <img src="https://img.shields.io/badge/platform-Android%2011%2B%20%7C%20API%2030--35-3DDC84.svg?logo=android&logoColor=white" alt="Platform">
  <img src="https://img.shields.io/badge/Kotlin-2.0-7F52FF.svg?logo=kotlin&logoColor=white" alt="Kotlin">
  <img src="https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4.svg?logo=jetpackcompose&logoColor=white" alt="Jetpack Compose">
  <img src="https://img.shields.io/badge/ONNX%20Runtime-1.28-005CED.svg" alt="ONNX Runtime">
  <img src="https://img.shields.io/badge/sherpa--onnx-2.0.4-FF6B35.svg" alt="sherpa-onnx">
  <img src="https://img.shields.io/badge/MCP-JSON--RPC%202.0-162A2E.svg" alt="MCP">
  <img src="https://img.shields.io/badge/Gemini%20Live-WebSocket-8E75B2.svg?logo=google&logoColor=white" alt="Gemini Live">
</p>

<p><b>简体中文</b> | <a href="./README.md">English</a></p>

</div>

DroidCue 是一台“听你说话的 Android 手机”：用文字或语音下达任务，App 通过无障碍服务读取当前界面与截图，调用你自己配置的多模态模型完成识屏、决策与点击/输入/滑动，并在发送、支付、删除等关键动作前请你确认。手机本身即为执行端，同时提供 MCP 远程任务接口、网页控制台、实时会话（Live）与可确定性重放的自动化流程。

DroidCue 是面向 Android 的[开源 OpenAI Skydive 替代方案](https://openai.com/index/meet-skydive)：悬浮控制条与实时交互思路受 Skydive 启发，是基于 Android 无障碍能力的独立实现，与 OpenAI 无关联。

> **实验性说明**
>
> DroidCue 目前仍处于实验性阶段。不同厂商、Android 版本、App 界面变化、模型表现以及无障碍能力限制，都可能导致操作失败、行为异常或出现 Bug。请谨慎测试，避免在无人看管的情况下执行高风险操作。遇到问题时，欢迎到 [GitHub Issues](https://github.com/x177plus/DroidCue/issues) 反馈，并附上设备型号、Android 版本、DroidCue 版本、复现步骤以及相关日志或截图。

> 文档语言：[简体中文](README.zh-CN.md) · [English](README.md)  
> 官网：[app.177.plus/DroidCue](https://app.177.plus/DroidCue/)  
> 下载：[GitHub Releases](https://github.com/x177plus/DroidCue/releases) · [gh-proxy 镜像](https://gh-proxy.com/https://github.com/x177plus/DroidCue/releases)

![DroidCue 能力一览：输入、手机端 Agent Core、输出与安全边界](./assets/diagrams/capabilities.zh.png)

![DroidCue 界面：任务首页、实时语音与创建自动化](./assets/screenshots/overview.zh.png)

## 主要能力

### 手机独立任务（模式 A）

- 极简首页：文字任务输入（含单轮语音听写）与实时指令入口；未配置实时会话时不显示 Live 入口。
- 混合感知：`AccessibilityService` 读取活动窗口与多窗口界面树并压缩为编号元素；`takeScreenshot` 截图按路径缩放（常规循环长边 768、单步视觉定位 1280、重试 1536），仅在内存中使用；`FLAG_SECURE` 页面降级为仅界面树。
- 模型接入：OpenAI-compatible Chat Completions、Anthropic Messages、Google Gemini；支持图片输入、SSE 流式输出、工具调用与思考模式。API Key 通过 Android Keystore AES-GCM 加密保存。
- Agent Loop：最多 30 步 / 10 分钟；支持单批多工具顺序执行、批内新鲜快照与 `snapshot_stale` 处理；普通步骤动作派发成功即完成，仅显式配置的后置校验（`expect`）才验证，最后一步不做回读；`LoopGuard` 拦截重复动作、无界面变化与循环模式。
- 工具集合：`tap`、`long_press`、`type`、`clear_text`、`scroll`、`swipe`、`press_key`、`launch_app`（包名或应用显示名）、`open_url`、`wait_for`、`wait`、`set_toggle`、`repeat`、`overlay_control`、`plan_routes`、`next_route`、`finish`。
- 打开应用校验：`launch_app` 与点击桌面图标后会按显式包名，或按应用标签包含关系校验前台应用（如「浏览器」匹配「华为浏览器」）；「打开第二个应用」这类未给出应用名的请求在前台切换后直接结束，不猜测、不循环重试。桌面图标优先使用真实坐标点击（部分 ROM 桌面无障碍 `ACTION_CLICK` 会返回成功但不会启动应用）。
- 复杂指令：支持顺序复合指令、按屏幕任务说明/题目规划步骤、读题后在输入框填答案；未提供步骤的签到类任务可按应用名打开，并由宿主用**探索树**边试边看（`plan_routes` 给出候选路线，`next_route` 记录死路并提示回溯到上一级界面）。不再有固定路线次数或连续无进展次数上限：每个界面节点记录已尝试动作，同一界面重复相同无效动作会在派发前被拒绝（`exploration_edge_repeat`），同一界面尝试过多不同操作会被关闭（`exploration_node_exhausted`），全部候选路线失败才以 `route_budget_exhausted` 结束；全局仍受 30 动作 / 10 分钟约束。
- 任务记忆与探索记录：成功的独立任务在产生可重放步骤后会保存一张本地记忆卡（归一化指令、目标应用、成功步骤路线、失败分支；90 天有效；不保存截图或原始页面文本）。下次遇到匹配指令时先弹窗确认是否复用已记录路线（作为参考提示注入）；拒绝或超时则正常重新探索。操作记录详情会展示探索树（成功路径与失败/无变化分支）。
- 本机应用优先：天气、闹钟、日历、计算器、备忘录、联系人、短信、音乐、导航等能用本机应用完成的需求优先使用系统/已安装应用，不默认打开浏览器搜索。
- 语言设置：默认跟随系统；可在设置中选择「跟随系统 / 简体中文 / English」；启动页、设置页与全部 Compose 界面即时切换，无需重启。
- 悬浮控制条：任务/实时指令运行时常驻顶部，显示状态与进度；支持上滑收起为屏幕边缘细条、点击展开；自身悬浮窗通过 `overlay_control` 控制，不依赖手势拖动。任务失败或终止时短暂显示简化的失败原因（完整信息保留在记录页）。
- 悬浮窗文字区手动输入：点击悬浮窗中间的文字显示区域后，悬浮条本身直接切换为内联输入框（不打开额外弹窗，也不显示占位文字）；输入期间当前任务会在步骤间暂停、实时语音输入也会暂停，发送后按实时指令语义处理（追加、切换新任务或开始新任务），实时会话进行中则直接发送给模型。

![一条任务怎么跑：混合感知、模型决策、安全网关、本机执行与回读验证](./assets/diagrams/task-flow.zh.png)

### 离线 OCR 兜底

- 本地推理：ONNX Runtime Android + PP-OCRv6 Small（约 30 MB，首次使用按需下载并校验字节数与 SHA-256）。
- 触发：界面树缺失或文本稀疏、工作流目标缺失与离线校验时，将 OCR 结果作为 `source="ocr"` 元素融合进快照；OCR 元素支持点击/长按，输入/清空与开关状态仍以界面树为准。
- 确认策略：OCR/视觉识别出的普通文字点击（含游戏等无界面树的画布页面）不再因为无法匹配界面树而强制确认；识别文本命中支付、发送、删除、安全等风险词时仍由安全网关要求确认。
- 安全边界不变：硬保护 App、敏感 App、密码/验证码页面、`FLAG_SECURE` 不截图不 OCR；截图不落盘。

### 实时指令

- 手机端双级离线中文识别（sherpa-onnx：流式草稿 + Silero VAD + Paraformer-small 定稿，模型按需下载约 104 MB）；可切换系统 `SpeechRecognizer`。
- 实时语音持续监听，判定一句说完立即理解并执行；空闲开始新任务，有活动任务时可判断追加/修正或替换任务，支持本地终止词立即取消。
- 本地规则先尝试确定性步骤（系统按键、滑动、滚动、打开应用、点击文本、收起/展开悬浮窗等），命中后零模型执行；未命中再走无截图文字规划（`TextPlanner`）与节点树优先执行；文本规划未命中再降级视觉循环或视觉定位。
- 录制片段：实时指令期间可录制成功的执行步骤，片段可按勾选确定性转为自动化草案，不调用模型。
- 输入框聚焦/输入/清空不触发确认；只有点击发送、支付、删除等关键步骤才确认。

### 实时会话（Live · Beta）

- 独立 opt-in 入口，使用 Gemini Live WebSocket（`BidiGenerateContent`）；需在「设置 → 实时会话（Live）」开启并配置 Gemini API Key 与模型名。
- 音频（16 kHz PCM16）、屏幕摘要与按节流截取的 JPEG 帧在内存中上送；支持模型工具调用复用 Agent 安全管线与确认流程。
- 硬安全边界：锁屏、微信硬保护、敏感 App、密码/验证码页与 `FLAG_SECURE` 页面不发送画面或拒绝操作。DroidCue 自身界面可像普通应用一样读取与操作，只有涉及密钥/凭据的操作会被拒绝（API Key、Bearer Token、访问码、密码/锁屏凭据的显示/隐藏/复制/刷新/输入等，相关控件会从快照中隐藏）；只有绝对危险操作（支付/删除始终确认，发送默认确认）才需要额外授权。
- 与手机/网页实时指令、普通任务、自动化与 MCP 共用执行锁，全链路互斥。

### MCP 远程任务（模式 B）

- 内嵌 Streamable HTTP JSON-RPC 2.0 服务（`POST /mcp`），Bearer Token 鉴权；默认 `127.0.0.1:28765`，可选局域网访问。
- 工具：`run_task`、`get_task`、`stop_task`、`send_instruction`；异步执行，`get_task` 支持最长 30 秒长轮询；不返回截图或界面树。
- `run_task.max_duration_ms`（默认 300000，范围 5000–1800000）贯穿直接启动、排队与命中的自动化流程；`on_busy=queue|reject`、队列上限、`idempotency_key`（持久化 24h）均已实现。
- 确认只能由手机端或已配对网页控制台完成，MCP 不能代批；任务等待确认期间，`get_task` 会在 `pending_user_action` 中返回 `type: "confirmation"` 与待确认动作说明。

### 网页控制台（电脑浏览器）

- 手机内置独立 HTTPS 服务（默认 `28766`，自签证书；需在设置开启“启用网页控制台”，局域网访问与 MCP 共用开关）。
- 浏览器访问 `https://<手机局域网 IP>:28766/` 或 USB `adb forward tcp:28766 tcp:28766` 后访问 `https://127.0.0.1:28766/`，输入 6 位访问码配对（Cookie 30 天有效）。
- 功能：文字指令、语音听写、实时指令（实时文字 + WebSocket 实时语音流）、任务进度/结果、停止任务、追加/修正指令、查看当前一帧屏幕（隐私页面自动隐藏）、最近任务、实时指令逐行状态、确认横幅（输入/语音“允许 / 拒绝”）。
- 布局：电脑优先的响应式多栏布局（左侧导航，任务输入与实时状态并排，确认与最近任务在侧栏；窄屏自动堆叠）；与手机端使用同一套暖中性浅色主题和品牌色，不受电脑深色模式影响。
- 高风险确认仍绑定一次性实例与精确短语；页面不依赖外部网络资源，禁止暴露到公网。

### 自动化（模式 C）

- Workflow 数据与草稿：编辑生成新草稿，不覆盖已保存的历史；模板与运行记录分离；流程版本号仅内部使用，界面不展示。
- 创建方式：输入自动化语句生成草案、录制手动操作生成草案、实时指令片段转自动化。
- 步骤编辑：动作类型、目标选择器、输入文本、前置等待、后置校验、超时/重试、前后等待、重复块（固定次数或直到特征出现，1–50 次，最长 300 秒），支持手动立即执行与重复执行。
- 触发选择：每天/工作日使用双列小时/分钟滚轮与常用时段快捷选项；单次触发在可左右滑动切换月份的日历上选择日期（含今天/明天/后天/下周一快捷日期）后再选时间；间隔使用步进器。触发摘要显示解析后的日期、星期与时间。
- 确定性重放（正常路径零 LLM 请求）；失败且开启 `aiFallback` 时，仅对失败步骤执行有界 AI 修复（最多 6 步，`actor=ai_repair`），不自动改写流程。
- 立即执行：全局按键（Home/Back/最近任务/通知栏）在 DroidCue 自身界面前台时也可直接执行；保存后的流程若第一步绑定的是其他 App 而当前在 DroidCue 内，会先自动拉起该 App 再继续，保存后即可直接执行。
- 调度：`AlarmManager` 精确触发（无权限降级并提示）、启动/时区/时间变更重排、触发实例持久化与原子消费、漏跑巡检与「定时流程未执行」通知（不自动补跑）。
- 锁屏执行：仅本地定时流程且显式开启 `allowLockedRun` 时可使用 Keystore 加密保存的 PIN/图案解锁；流程会点亮屏幕，从锁屏时钟/通知界面上滑进入凭据输入界面后输入，单次运行最多尝试一次；`restoreLockState` 需设备管理员权限。息屏锁屏唤醒并自动解锁后回到 DroidCue 不会误取消本次运行。
- 运行约束：仅空闲时（无障碍用户交互回溯窗口，默认 60 秒）、仅充电时、仅 Wi-Fi 时。

![自动化：一句话 / 录制 / 实时片段创建，确定性重放，失败时可选有界 AI 修复](./assets/diagrams/automation.zh.png)

### 安全与隐私

- 微信 `com.tencent.mm` 硬保护：感知、截图、动作、启动、Deep Link 全链路拦截并快速失败。
- 普通敏感 App（银行、支付、钱包、密码管理器）默认禁止读取与操作。
- 密码/验证码页面、系统权限/安装弹窗、锁屏凭据页均暂停自动化并交由用户处理；不读取不输入验证码与密码。
- 提示注入防护：屏幕文本、网页、通知均为不可信数据，不得改变规则或绕过安全边界；为完成用户明确目标可按需读题/参考屏幕说明。
- 控制确认：支付、删除始终确认；发送、修改设置、安全类操作可按设置放宽。输入框聚焦与输入本身不确认；视觉/OCR 普通点击不因缺少界面树目标而确认。
- 确认交互：确认只在顶部悬浮窗内完成，悬浮窗确认条仅保留「拒绝 / 允许」，不会自动跳转到 DroidCue，也不再用全屏通知拉起应用。
- DroidCue 自身界面：页面可像普通应用一样读取和操作（包括按钮与设置）；涉及密钥/凭据的操作（API Key、Bearer Token、网页访问码、密码/锁屏凭据的显示/复制/刷新/输入）会被拒绝并隐藏，只有绝对危险操作才需要额外确认。
- 数据最小化：不保存原始音频与默认截图；API Key、MCP Token、锁屏凭据用 Keystore AES-GCM 加密；提供一键清除本地数据。
- 停止机制：通知栏、运行页、悬浮窗、实时指令终止词、从其他应用返回 DroidCue、MCP、网页均可取消并记录来源。

### 记录、设置与自检

- 记录页：全部/已完成/已终止/需确认/失败/片段筛选、日期分组、实际步骤流、语音转写、重复块迭代路径、AI 修复标记与「另存为草稿」。
- 设置页顺序：运行前自检 → 语音与实时指令 → 模型 → 实时会话（Live）→ 界面文字识别（OCR）→ 锁屏与自动解锁 → 安全与保护 → 远程连接（MCP）→ 网页控制台 → **语言** → **版本更新** → 数据与隐私。
- 语言区块位于网页控制台下方，选项为「跟随系统 / 简体中文 / English」，默认跟随系统。
- 版本更新：从 [GitHub Releases](https://github.com/x177plus/DroidCue/releases) 获取最新版本，GitHub API 不可用或限流时自动改用 [gh-proxy](https://gh-proxy.com/) 代理的 GitHub API；显示当前版本、更新说明与安装包大小；下载到应用缓存（优先 GitHub 直链，失败或过慢时切换 gh-proxy）后校验包名、版本与签名，再打开系统安装器；Release tag `vX.Y.Z` 应与 APK 版本一致。Gitee 仅作为 ≤v0.0.3 老版本更新的过渡镜像，待老版本覆盖后退役。
- 数据与隐私：本地保存操作记录、流程草稿与历史快照、脱敏审计；不保存原始音频；可清除所有本地数据。

## 构建

需要 JDK 17+、Android SDK Platform 35 与 build-tools。

```powershell
$env:JAVA_HOME = "D:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease
```

- 仅打包 `arm64-v8a`；离线语音模型（约 104 MB）和 OCR 模型（约 30 MB）不打包进 APK，首次使用按需下载并校验。

## 安装与首次使用

1. 连接设备后安装：
   ```powershell
   adb install -r app/build/outputs/apk/release/app-release.apk
   ```
2. 打开 DroidCue，阅读首启说明；允许通知，按需授予麦克风与悬浮窗权限。
3. 在「设置 → 运行前自检」开启无障碍服务（DroidCue 屏幕操作）、悬浮窗、电池优化与精确闹钟。
4. 在「模型」中选择供应商，填写 Base URL、模型名与 API Key，测试连接后保存；按需下载离线 OCR/语音模型。
5. 在首页输入任务，或开启实时指令；配置 Live 后首页显示实时会话入口。
6. 在自动化页创建/录制流程，审阅、试运行后保存启用。

## 使用 MCP（电脑端）

1. 手机「设置 → 远程连接（MCP）」开启，复制 Bearer Token。
2. 电脑执行端口映射：`adb forward tcp:28765 tcp:28765`。
3. Host 连接 `http://127.0.0.1:28765/mcp`，携带 `Authorization: Bearer <token>` 与 `Accept: application/json, text/event-stream`。
4. 流程：`initialize` → `tools/list` → `run_task` → 轮询 `get_task` → `stop_task` / `send_instruction`。

## 使用网页控制台（电脑端）

1. 手机「设置 → 网页控制台（电脑浏览器）」开启；如需同一 Wi-Fi 访问，同时开启「允许局域网访问」。
2. 浏览器打开 `https://<手机局域网 IP>:28766/`，或先 `adb forward tcp:28766 tcp:28766` 再打开 `https://127.0.0.1:28766/`。
3. 首次提示自签证书时选择「高级 → 继续前往」，输入手机显示的 6 位访问码配对。
4. 页面支持文字/语音指令、实时指令、确认、停止、查看当前屏幕与任务状态。

## 更新应用

1. 打开「设置 → 版本更新」，点「检查更新」。
2. App 从 GitHub Releases 获取最新版本（GitHub API 不可用或限流时通过 gh-proxy 代理访问 GitHub API），与当前版本比较，并显示更新说明与安装包大小。
3. 点「下载更新」；APK 下载到应用缓存（优先 GitHub 直链，失败或太慢时切换 gh-proxy），并校验包名、版本与签名。
4. 点「安装更新」。首次安装时 Android 会要求允许 DroidCue「安装未知应用」；授权后返回 DroidCue，会自动打开系统安装器。
5. 维护者发布约定：创建 `vX.Y.Z` 格式的 GitHub Release，确保与应用 `versionName` 一致（首个版本为 `v0.0.1`），从下一个版本起附带名为 `DroidCue-vX.Y.Z-arm64.apk` 的 `.apk` 资产（上传时把构建出的 `app-release.apk` 改成该文件名；v0.0.1–v0.0.3 用的是 `app-release.apk`，应用内更新仍兼容），并递增 `versionCode`。没有 `.apk` 资产的 Release 会提示不可下载。应用内更新不再使用 Gitee，新版本只走 GitHub / gh-proxy；过渡期仍需用 `node scripts/release-gitee.mjs --tag vX.Y.Z --apk app/build/outputs/apk/release/app-release.apk --notes-file <说明>` 向 Gitee 发布只保留最新版本 APK 附件的 Release（需要 `GITEE_TOKEN`；向 Gitee `master` 推 `HEAD` 快照，Gitee 上只保留最新 Release），以兼容 ≤v0.0.3 老版本内置的 Gitee 回退；待老版本用户覆盖后再退役该脚本与 Gitee 镜像。

## 验证

```powershell
.\gradlew.bat :app:testDebugUnitTest --console=plain
```

当前工作区单元测试覆盖：Agent 多步与安全确认、动态页面与敏感扫描、截图一致性、OCR 降级、实时指令双级识别、Gemini Live 协议与工具桥、MCP 服务与队列幂等、网页控制台/WebSocket 语音流、自动化重放与 AI Fallback、触发选择策略、版本更新校验、数据清除代次屏障、UI 状态与本地化（语言设置/双语文档）。

真机边界（需在真实设备与真实模型下验证）：无障碍手势/截图/锁屏 OEM 差异、麦克风与离线模型识别效果、真实模型决策与网络异常、实际页面结构与 OCR 质量。

## 已知限制

- 微信（`com.tencent.mm`）按硬保护名单处理，不支持读取、截图、启动或操作。
- 密码/验证码、系统权限弹窗、一般锁屏与受保护 App 不会自动处理，必须由用户本人完成（唯一例外是下方显式开启的定时流程自动解锁）。
- 自动化锁屏解锁仅支持 PIN/图案（会先上滑进入凭据界面），不保证所有 OEM 机型可用，不支持指纹/人脸。
- MCP 仅提供 `POST /mcp` JSON 响应，未实现 GET SSE 流、stdio 桥接与 mDNS。
- 网页控制台仅使用自签证书，请勿暴露到公网。
- 云端流式 ASR 未接入；语音识别使用本地离线模型或系统识别。
- 模型/OCR/语音模型与页面结构依赖设备与网络环境，不承诺 100% 任务成功率。

## 社区与致谢

- [LINUX DO](https://linux.do) —— 新的理想型社区，Where possible begins。
- [OpenAI Skydive](https://openai.com/index/meet-skydive) —— DroidCue 的悬浮控制条与实时交互思路受到该桌面端操控界面的启发。DroidCue 是独立项目，与 OpenAI 无关联。

## 许可证

本项目采用 [GNU General Public License v3.0 or later (GPL-3.0-or-later)](LICENSE)。

DroidCue — Copyright (C) 2026 DroidCue contributors

This program is free software: you can redistribute it and/or modify it under the terms of the
GNU General Public License as published by the Free Software Foundation, either version 3 of the
License, or (at your option) any later version.

This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without
even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
General Public License for more details.

## Star History

[![Star History Chart](https://api.star-history.com/svg?repos=x177plus/DroidCue&type=Date)](https://star-history.com/#x177plus/DroidCue&Date)
