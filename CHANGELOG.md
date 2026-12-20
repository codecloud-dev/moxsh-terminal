# 更新日志

<p align="center">
  <img src="https://img.shields.io/github/v/release/codecloud-dev/moxsh-terminal?label=最新版本&color=8a7bff" alt="最新版本">
  <img src="https://img.shields.io/badge/格式-Keep%20a%20Changelog-8a7bff" alt="Keep a Changelog">
  <img src="https://img.shields.io/badge/版本号-语义化-3DDC84" alt="语义化版本">
</p>

本项目的所有显著变更都记录在此文件中。

格式基于 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

## [1.3.0.0100] - 2026-12-20

### 本次升级：AI 原生终端能力 + 端侧计算矩阵（大改仓，第四段 +0100）

按「现有版本后追加第四段 4 位小数、按改动规模分级」规则，大改仓在 `1.3.0` 后追加 `.0100`，
历史版本不回退；新增 tag `v1.3.0.0100`。Android `versionName` 为自由字符串，允许四段。

### 新增文档

- **`docs/ai-native-terminal.md`**：写清终端接入本地 mox-llm-studio 引擎的完整方案——
  自然语言生成命令 / 命令解释 / 错误自修复 / 移动 AI SSH 四大能力的具体架构、端到端数据流、
  隐私离线保证与 zero-silent-fallback 原则；逐项标注已落地（Local 锚点、OpenAI 兼容传输、
  工具调用+确认门、离线知识 RAG、OSC 133 退出码、SSH 指纹校验）与规划中（引擎就绪探测、
  自修复闭环、AI SSH 编排、WES 联动），不虚报。
- **`docs/edge-compute.md`**：Android 端侧能力矩阵——ARM64/Bionic、NEON SIMD、SHA-256/Ed25519
  校验、CPU+GPU 协同（Vulkan compute）、INT8/INT4、Wake-Execute-Sleep 休眠释放、温控/电池治理、
  国内源一键配置、16KB 页兼容；12 项中 7 项已落地、5 项规划中，诚实标注。

### 版本

- Android `versionName` 1.3.0 → **1.3.0.0100**，`versionCode` 73 → 74。
  Rust crate 版本保持 1.2.4（Four-segment 带前导零不符合 Cargo semver，独立 crate 不随 APK 版本漂移）。

## [1.3.0] - 2026-12-18

### 重大改造：Bootstrap 纯自研（移除 Termux 官方仓库依赖）

这是终端运行环境的一次根本性升级，回应用户对「Termux 官方包国内下载失败、Android 10+ 私有目录 noexec、卸载残留、体积大、中文补全弱」的真实反馈。

- **纯自研核心**：新增 `scripts/bootstrap/build-bootstrap.sh`，从 busybox 1.36.1 源码用 Android NDK 交叉编译 4 个 ABI 的**静态**核心（含 ash shell + 200+ 命令：文件/文本/网络/压缩/进程/编辑）。构建配置与 bionic 兼容补丁一并入库，可完全复现，不再依赖 Termux 官方 bootstrap 产物。
- **体积缩小约 37 倍**：每 ABI 内置包从 Termux 官方 30MB+ 降到 **约 800KB**（解压后静态核心约 1.6MB）。四个包总体积从 124MB 降到约 3.3MB。
- **零网络、装上即用**：四个自研包直接入库 `app/src/main/assets/`，`fetchBootstrap` 改为 `verifyBootstrap` 构建期 SHA-256 校验；安装不再走网络下载，国内外一致，彻底消除国内下载失败。
- **ABI 无感匹配**：单一 APK 内置 4 ABI，按 `Build.SUPPORTED_ABIS` 静默选择，不向用户展示「正在匹配」等内部细节。
- **Android 10+ noexec 根治**：可执行文件走 APK nativeLibraryDir（系统 mmap 加载，不受私有目录 W^X 限制）；`$PREFIX/bin` 通过自研 `setup.sh` 建立 busybox applet 符号链接，覆盖 200+ 命令。
- **中文补全 / 国内外适配**：自研 profile 中文提示符、DNS 宿主优先（回退国内公共 DNS）、包源国内镜像（清华/中科大/阿里云）优先 + 官方源兜底、外部存储骨架一键建立。
- **fail-closed 完整性**：哈希清单 `bootstrap-sha256.json` 随包入库；校验不符立即中止，绝不静默回退到不可信来源。

### 验证

- 4 ABI 自研静态核心全部编译通过（aarch64/arm/i686/x86_64），体积 800-854KB。
- 构建期 `verifyBootstrap` 对 4 包做 SHA-256 校验。
- APK 将从最新源码重建，并在 Android x86_64 模拟器安装、启动、进入 shell、执行命令、截图核对。

### 版本

- Android `versionName` 1.3.0 / `versionCode` 73。

## [1.2.4] - 2026-12-18

### 修复

- **官方插件市场入口真可点**：分类页「插件市场」此前只有玻璃卡片外观，没有 `clickable` 修饰，也没有宿主导航，UI 树里表现为 `clickable=false`。现在分类页接入 `onOpenMarket`，点击后进入 `plugin-store` 的 `StoreScreen`；返回箭头回到分类 hub。官方市场作为唯一不可替换信任锚，必须能从主界面直接到达。
- 分类网格其余入口也补齐点击修饰，避免出现「看起来能点、实际无响应」的假交互。

### 验证

- 终端将从最新源码重新构建 APK，并在 Android x86_64 TCG 模拟器中进入分类页、点击「插件市场」、截图并核对 UI 树。

### 版本

- Android `versionName` 1.2.4 / `versionCode` 72；Rust crate `1.2.4`。

## [1.2.3] - 2026-12-11

### 修复

- **装上即用链真闭环**：`app/src/main/assets/` 下四套 ABI 的 `bootstrap-*.zip` 全部替换为 Termux 官方 `bootstrap-2026.09.20-r1+apt.android-7` 产物，逐包 SHA-256 与 `BootstrapInstaller.TERMUX_SHA256` 对齐。此前内置包摘要不匹配，阶段 0 校验失败后才会走网络下载；无 DNS / 弱网环境直接显示「运行环境安装失败」。现在首次启动可零网络解压并初始化 `$PREFIX`。
- **Android 验证脚本补强**：安装后先 `cmd package compile -m speed`，启动前清理 GMS/Settings 系统噪音并处理既有 ANR 弹窗，等待目标 Activity 成为 `topResumedActivity` 后再截图，避免把系统 UI 弹窗误判为目标应用界面。

### 验证

- 四份内置包 SHA-256 全部与源码配置一致；`aarch64/x86_64` 已按官方源复核，`arm/i686` 同步补齐。
- 终端 APK 在 Android x86_64 TCG 模拟器中进入真实 UI，点击底部「分类」可进入分类页，截图与 UI 树已归档。

### 版本

- Android `versionName` 1.2.3 / `versionCode` 71；Rust crate `1.2.3`。

## [1.2.2] - 2026-12-10

### 新增

- **dsh 式「一切皆插件」落地**：官方内置能力改为 `bundle.official` 默认 bundle，注册进与第三方插件相同的插槽表；除 `market.official` 市场信任锚外，渲染器、会话后端、推理后端、主题、命令、UI 等官方功能均可被第三方插件替换，禁用/崩溃后由撤销栈自动恢复官方实现。
- **Consumer 层接线**：Rust 新增 `resolve_slot()` / `slot_owner()` / `invoke_slot()`，C-ABI 新增 `moxsh_fabric_resolve_slot` / `moxsh_fabric_invoke_slot`，Kotlin 新增 `CapabilityRouter` 与 `FabricRuntimeRegistry`，宿主上层只认插槽 key，不再关心背后是官方 bundle 还是第三方插件。

### 变更

- `kernel.*` 不再是保留前缀；唯一不可替换的信任锚收敛为 `market.official`。MFP v1 清单校验、打包校验、插件商店策略与协议文档同步。
- `replace` 从「仅校验通过」修正为真正写入目标插槽；`FabricRuntime::with_official_bundle()` 成为生产入口，商店与宿主共享同一运行时实例。

### 验证

- Rust：152 单测 + 9 集成测全绿；Kotlin：`compileDebugKotlin` BUILD SUCCESSFUL；JVM core logic：98 通过 / 0 失败。
- 联动 `moxsh-plugins` 1.2.0：50 个插件、六套校验与 50 个 `.mox` 包校验全绿。

### 版本

- Android `versionName` 1.2.2 / `versionCode` 70；Rust crate `1.2.2`。

## [1.2.1] - 2026-12-08

### 新增

- **插件织物运行时（MFP v1）**：`terminal-core/src/fabric.rs` 实现 NDJSON + JSON-RPC 2.0 子集、1 MiB 行上限、5s 握手超时、`SlotRegistry` 与可逆撤销栈；外部进程用任意语言（Python / Shell / Node…）经 stdio 注册 `tool`/`command`/`renderer`/`inference-backend` 等 10 类插槽，崩溃自动逆序撤销。`lib.rs` 暴露 7 个 `moxsh_fabric_*` C-ABI 供 Kotlin 侧接入。
- **插件市场织物化**：商店经 `FabricRuntimeBridge` 拉起外部插件进程；`DistroPluginRegistrar` / `StorePluginRegistrar` 在 `PluginManager.init` 统一装配，玻璃卡片入口与织物插槽共用同一宿主。
- **会话保活 / 密钥保险箱 / 命令面板**：`BootKeepalive.kt`、`VaultUi.kt`、`PaletteOverlay.kt` 接入真实启动入口与设置页。
- **织物 JNI 真桥接**：`bridge.cpp` 转发 7 个 `moxsh_fabric_*` C-ABI 到 `TerminalCore`，新增 `JniFabricRuntime`（商店优先走真实内核，native 不可用时回退 `LocalFabricRuntime`）。清单注入 `packageRoot` 使相对 `entry` 解析到已安装目录，外部插件进程由 Rust 真正拉起、握手与撤销。

### 安全 / 构建

- **修复 RUSTSEC-2026-0620**：`curve25519-dalek 4.1.3`（经 `ed25519-dalek 2.2.0` 引入）升级到 `ed25519-dalek 3.0 / curve25519-dalek 5.1`，消除 AVX-512 后端标量乘法算术错误。工具链由 1.86.0 提升到 1.93.0（补丁依赖 sha2 0.11 需 ≥1.88）；同步修复 1.93 clippy 的 9 处新 lint（`rotate_left/right`、`is_multiple_of`、`contains`、`Error::other`、`unnecessary_unwrap`）。150+ 单测 / 9 集成测 / clippy -D warnings / cargoNdkBuild arm64+x86_64 全绿。

### 版本

- Android `versionName` 1.2.1 / `versionCode` 69；Rust crate `1.2.1`（小更新按约定 patch +1，合法 semver；Cargo 不接受前导零）。

## [Unreleased]

### 新增


- **OSC 7 / 8 / 133 内核解析**：`parser.rs` 现识别 OSC 7（CWD 通知，写入 `Screen.cwd`）、OSC 8（超链接区间，`Screen` 独立表记录行/列范围与 URI——Cell 固定 16 字节不加字段）、OSC 133（shell 集成：`A`/`B`/`C` 分段标记与 `D` 退出码）。为「点击命令跳到输出开头」、超链接点击、CWD 显示提供数据基础。
- **SGR 1006 鼠标事件解码**：新增 `MouseEvent` 与 `decode_sgr_mouse()`，把 `ESC [ < Cb;Cx;Cy M/m` 解码为按键 / 坐标 / 修饰键事件（内核侧已就位，App 输入层接线续做）。
- **asciinema v2 `.cast` 录制 / 回放**：新增零依赖 `cast.rs`——`CastWriter`（输出 / 输入 / resize 事件按时间窗记录）与 `Cast`（解析、`events_until(t)`、`duration()`），为「bug 现场录一段」与教学回放打底。
- **离线知识包（APK 内置 RAG 语料）**：新增 `OfflineKnowledge.kt`（plugin-ai），把 tldr 命令速查 / 常见报错解码 / MoX 用法共 12 条内嵌为零依赖语料，提供 `search(query, limit, category)` 打分检索与 `asRetrievalContext()`；`SkillRegistry.augmentWithOfflineKnowledge()` 按用户本轮输入检索并附到 system prompt——**无网也能答、同一份语料省 AI token**。命中才追加、无命中零开销。
- **AI 请求级取消（AbortSignal）**：`OpenAiCompatTransport` 新增 `isCancelled` 探针，`AgentExecutor.cancel()` + 输入栏「■ 停止」按钮可随时中断 SSE 流、退避等待与工具循环；`isGenerating` 供 UI 态。默认参数不变，旧调用零回归。
- **内核状态上报 UI（OSC / 鼠标，full1:747/750）**：新增 3 组 C-ABI（`moxsh_input_modes` / `moxsh_cwd` / `moxsh_clipboard_take`）经 JNI 桥接 → `TerminalCore` → `ExecutionEngine` 逐层暴露。
  - **鼠标事件真正可用**：`TerminalView` 在程序开启 `?1000` 时把点按按 SGR 1006 编码（`ESC[<Cb;Cx;Cy M/m`，含 Ctrl/Alt/Shift 修饰位）发回 PTY，关闭时维持抓焦点拉键盘——解「识别了鼠标开关但事件全丢」。
  - **括号粘贴**：`ExecutionEngine.paste()` 在 `?2004` 开启时自动用 `ESC[200~…ESC[201~` 包裹，避免 vim 把粘贴误判为快捷键。
  - **OSC 7 CWD / OSC 52 剪贴板**：内核解析结果可被 UI 读取；OSC 52 现由 `TerminalView` 按帧 drain、base64 解码后写入系统剪贴板（取后清空，消费语义）。
- **Ctrl-R 命令历史模糊搜索（full1:760）**：新增 `FuzzyHistory.kt`（子序列匹配 + 连续/词首/前缀/完全相等评分，返回高亮下标）与 `HistorySearchSheet.kt`——ExtraKeys 的 Ctrl+R 与物理键盘 Ctrl+R 都能唤起，空查询显示最近命令，↑↓ 选择、Enter 直接回填 PTY 执行、Esc 关闭，命中字符高亮。配套 `CommandHistoryStore` 新增与云同步无关的本地历史（filesDir/command_history.jsonl，上限 1000 条），解决「只在开着云同步时才有历史」的断点。
- **OSC 8 超链接点击（full1:750/839）**：新增 `moxsh_hyperlink_at` C-ABI → JNI → `ExecutionEngine.hyperlinkAt`，点击终端里的 OSC 8 链接直接走系统浏览器；只放行 `http/https/mailto/tel`，避免终端输出诱导打开 `file:` 等敏感协议。优先于鼠标模式命中。
- **会话标签页 + 水平/垂直分屏（full1:759）**：顶栏下方新增会话标签条（切换／新建／分屏／横纵切换）；分屏同时渲染两个独立 PTY 会话，点 pane 标题切换活动窗，关闭会话时自动收敛 pane。复用现有 `frameTick` 重绘与多会话泵，不动内核。
- **扩展键位行 + 长按/横滑宏（full3:203）**：`ExtraKey` 支持「点按 / 长按 / 横滑」三段序列与修饰键模式，`ExtraKeysPrefs` 本地持久化；标签栏 ⌨ 打开编辑器可逐键改序列（`\e \t \r \n`），一键恢复默认。内置 `ls` / `git` 两条常用命令宏，超宽键位行可横向滚动。
- **插件 IPC 化（full1:761）**：新增受 `com.moxsh.permission.PLUGIN_IPC`（dangerous）守卫的 AIDL 服务与 ContentProvider 双入口——外部应用可 `sendInput` / `cwd` / `listSessions`，输入上限 4096 字符，仅投递到已存在 PTY，不暴露文件或任意命令执行。AIDL 已在 app 模块启用。
- **`.cast` 录制 / 回放真正接线（full3:201）**：`TerminalSession` 在 pump/write/resize 路径记录输出 / 输入 / 尺寸事件，`moxsh_cast_start/stop/recording` 与 `moxsh_inject_output` 经 JNI 暴露；UI 标签栏 ⏺/⏹ 录制到外部文档目录的 `casts/`，⏵ 选择录制按原时间轴回放（只注入屏幕输出，不向 shell 重发输入）。
- **resize 行回流 + 组合符修正（full1:751）**：窗口变宽时自动折行段落重新拼回逻辑行，变窄时按新宽度重折；用 `ATTR_WRAP` 记录续行，显式 `\n` 不会被误合并；同时重映射 OSC 133 / OSC 8 标记的行列。组合符 / 变体选择符 / ZWJ 宽度为 0，不再多占一格挤掉后续字符。

### 范围说明

- **Sixel / Kitty 图像未实现**：当前 Cell 固定 16 字节、渲染管线只认字符格，接入位图需要改 C-ABI、Cell 布局和 Canvas 绘制整条链路。按“有的可能不对劲，你小心点”的要求，不做半成品占位；其余建议均已落地或已在先前批次落地。

### 修复

- **清理零调用死代码（还债）**：删除 `ProotNative.kt`（7 个 `external fun` 在 `bridge.cpp` / `lib.rs` 均无对应实现，属悬空声明）、`TermuxImporter.kt`、`BugReport.kt`——三者此前被记为「已交付」但全仓零调用；同步修正 `MoxshApplication` / `DistroManagerScreen` 中「委托 JNI / `moxsh_proot_*`」的误导注释，PRoot 实际走 `ProcessBuilder` shell out 到外部 CLI。
- **OSC 133 shell 标记真正接线**：`TerminalView` 按 tick 节流读取 `ExecutionEngine.shellMarks` 并提供分段导航入口，点击标记跳到对应绝对行；此前只有内核解析与 Kotlin wrapper、App 侧无人消费。
- **DECSC/DECRC 光标保存恢复丢失 SGR**：`save_cursor` / `restore_cursor` 原先只存位置，vim 等应用切回备用屏后颜色 / 粗体错乱。现同时保存 / 恢复前景色、背景色与属性位（回归 `save_restore_cursor_preserves_sgr`）。
- **AI 无退避重试 / 无 device_idle 超时澄清**：`OpenAiCompatTransport` 新增 `maxRetries`（默认 0 保持旧行为），仅对 429 / 5xx / 网络类做指数退避 + ±20% 抖动（可取消的 `delay`），认证 / 协议错误不重试；`readTimeoutMs` 注释明确即 device_idle（相邻 chunk 间隔）语义。

### 验证

- `cargo test --lib`：**86 passed / 0 failed**（升级前 79，新增 OSC 鼠标 / DECSC SGR / cast / 输入模式位掩码 / OSC7-CWD+OSC52 剪贴板共 7 项回归）；`cargo clippy --lib -- -D warnings` **EXIT=0**（顺手修掉 `decode_sgr_mouse` 里 `<< 0` 的 identity_op 警告，否则 CI rust-check 会挂）。
- `OfflineKnowledge.kt`：**EXIT=0**，16 项检索 / RAG 运行时断言全过；`SkillSystem.augmentWithOfflineKnowledge` 5 项断言全过。
- `AiClient.kt` 改造后真编译 **EXIT=0**，`AgentTools.kt`（含 shared 桩）真编译 **EXIT=0**，取消 / 退避 4 项运行时断言全过。
- CI 6 项 Kotlin 静态自检（词法 / Compose 配对 / SDK 边界 / 工具链 / 清单权限 / 密钥扫描）：**全部 EXIT=0**。
- `FuzzyHistory.kt` 真编译 **EXIT=0**，13 项子序列/评分/排序断言全过。
- 完整 Android 构建 `gradle --no-daemon compileDebugKotlin --offline`：**BUILD SUCCESSFUL（EXIT=0，183 tasks）**，全部 Kotlin 改动真机编译链通过（含新增 Ctrl-R 面板与本地历史）。
- JNI 桥接 `bridge.cpp` 以 g++ `-fsyntax-only` 验证新增 3 个 C-ABI 转发：**EXIT=0**。

## [1.2.0] - 2026-12-06

### 正式发布

- **内核身份可核对（kernel.rs）**：`moxsh-kernel 1.2.0` 身份模块转为正式版本，向 JNI 暴露 `moxsh_kernel_identity`（自研 clean-room 声明，明确"不衍生 Termux terminal-emulator 源码"）与 `moxsh_kernel_has_capability`（11 项能力清单）。终端仿真内核（VT 解析/屏幕/回滚/渲染/PTY）全部自研；Termux 只出现在用户态 bootstrap rootfs 与插件 Intent 协议两处磁盘/协议契约中，均非终端内核。`IMPLEMENTATION = "moxsh-clean-room"` 保持不变。
- **版本对齐**：Android `versionName` 1.2.0 / `versionCode` 68；Rust crate 1.2.0；SECURITY 支持线 1.2.x。

### 新增

- **鼠标事件透传 App**：内核解析 `CSI < Cb;Cx;Cy M/m`（SGR 1006），不再把鼠标上报当滚动或文本写进屏幕，而是解码入队经 C-ABI/JNI 暴露给 Kotlin（`TerminalCore.MouseEvent`、`ExecutionEngine.takeMouseEvent`）。点击意图完全由 App 输入层决定。
- **括号粘贴 Writer 套壳**：内核新增 `BracketedPasteWriter<W: Write>` 与 `paste::wrap_paste`，Kotlin 粘贴入口复用同一实现；粘贴文本中的 ESC 被剔除，避免夹带结束标记或控制序列。
- **OSC 7/8/133 的 App 侧接口**：C-ABI/JNI 增补 OSC 133 shell 标记读取（`TerminalCore.ShellMark`）；OSC 7 CWD 与 OSC 8 超链接命中已有接口一并纳入版本能力核对。
- **save_cursor / restore_cursor 属性补全**：DECSC/DECRC 除位置与 SGR 外，同时保存/恢复自动换行模式（DECAWM），备用屏进出同样还原。
- **插件/包验签改非对称**：`DEV_FALLBACK_SECRET` 移除，改为构建期注入 Ed25519 公钥；验签走 `MoxPackage.verifyWithPublicKey`，私钥不进入 APK；release 构建保持 fail-closed。

### 维护

- release 构建 `isMinifyEnabled = true` 保持开启，补齐组件与 IPC 接口的 R8 keep 规则。
- 滚动 tag `terminal-latest` 的 workflow 在刷新 Release 时同步移动 tag 引用。
- 各模块 `compileSdk` / `targetSdk` 与 `minSdk` 声明对齐文档。
- 路线图收口到 M7；端云协同 AI 标注暂缓。

## [1.1.0] - 2026-12-03

### 新增（重大升级）

- **离线 cast 屏幕回放**：`Cast::replay()` 把 asciinema v2 `.cast` 的输出/尺寸事件喂给纯逻辑 Screen + Parser，不启动 PTY、不依赖 Android 环境即可重建当时的屏幕——bug 现场录一段带回来就能离线重现。配套 C-ABI `moxsh_cast_replay` / `moxsh_cast_replay_close`，产出的 Screen 句柄复用现有 `moxsh_copy_cells` 读取。`width/height` 做上限保护，恶意 cast 不会撑爆内存。
- 版本对齐：Rust 内核 1.1.0、Android versionName 1.1.0 / versionCode 67。测试 96 通过、clippy 全绿。

## [1.0.3] - 2026-11-21

### 修复

- **插件商店不再诱导无效点击**：`planned` / `yanked` 条目直接显示「暂不可安装」并禁用按钮，点击也会给出明确原因；只有 `packageStatus=available` 才展示「一键安装」。
- **体积显示改为真实量级**：按 MiB 四舍五入，不再一律 `+1 MB` 把 2 MB 包显示成 3 MB。
## [1.0.2] - 2026-11-19

Rust 内核可靠性深度加固 + 首次引入可复现的真实基准。不改公开 C-ABI、不破坏现有 API。

### 修复（均由真跑 / 回归测试实证，非纸面推演）

- **P0：`moxsh_resize` 尺寸钳制遗漏可致整个 App SIGABRT**。同文件的 `moxsh_open_pty_impl` 明确做了 `cols.clamp(2,500)/rows.clamp(1,200)` 并注释「rows=0 会引发 Screen 内部 rows-1 下溢/除零、负数 as u32 会爆分配」，但 `moxsh_resize_impl` 直接 `cols as u32 / rows as u32`，漏了同一道钳制。真跑回归：向 `moxsh_resize(sess, 80, 0)` 传入 rows=0 → `Screen::resize` 的 `rows - 1` usize 下溢 → 测试进程 **SIGABRT（signal 6）**，而非常规错误码。
  - 修法：提取 `clamp_dims()` 供 open/resize 两个 C-ABI 入口共用；`Screen::new` / `Screen::resize` 再补 `.max(1)` 纵深防御（pub API 防内部误用）。
  - 回归：`resize_zero_rows_is_clamped`、`resize_negative_dims_are_clamped`。
- **残缺 UTF-8 前缀被控制符 / ESC 打断后污染后续字符**。`Parser::ground` 在 utf8 序列未累积完成时遇到 C0 控制符或 ESC 直接切状态，残留前缀与下一个多字节字符首字节拼接 → `utf8_complete` 失败 → 整段被静默丢弃（屏幕出现空白/U+FFFD）。真跑回归：喂 `[E4,B8]` + LF + 完整「中」，`cell.code=0x0`（期望 `0x4e2d`），FAILED。
  - 修法：遇到非续字节（`!(0x80..0xC0).contains(b)`）时先吐出 U+FFFD 并清空 utf8 缓冲。
  - 回归：`utf8_prefix_broken_by_c0_does_not_poison_next_char`、`utf8_prefix_broken_by_escape_does_not_poison_next_char`。
- **`Pty::read` 未处理 EINTR**。同文件的 `write()` 与 `crypto::random_bytes()` 都对 Interrupted 重试，唯独 `read()` 把 EINTR 当致命 IO 错误抛给上层；`moxsh_resize` 向子进程发 SIGWINCH 时读取线程可能被信号打断，导致泵把 EINTR 误判成会话结束。修法：`read()` 改为循环重试 EINTR，EIO→干净 EOF 语义保持不变。

### 性能与真实基准

- 新增 `moxsh/terminal-core/examples/benchmark.rs`：零外部依赖（仅 `std::time::Instant` + `black_box`），真跑六条热路径，可复现命令：`cargo run --release --example benchmark -- 20`。
- 本机实测（release + LTO；数值随机器负载波动，非固定 SLA；以下为主流程最终复核 `cargo run --release --example benchmark -- 20` 输出）：SHA-256 1 MiB **274.90 MB/s**；HMAC-SHA256 64 KiB **281.16 MB/s**；VT 解析（混合 ASCII/UTF-8/CSI）2 MiB **101.71 MB/s**；wcwidth **245725 K ops/s**；RingBuffer push+get **222157 K ops/s**；OverflowBuffer 写 40 MiB（含首次 spill 与多次 mmap 扩容）**853.85 MB/s**、尾部回读 4096B 用时 20ns。

### 版本对齐

- 本版仓库 tag / Release 统一为 `v1.0.2`：`moxsh/terminal-core/Cargo.toml` 与锁文件从 `1.0.0` 升到 `1.0.2`；Android `versionCode` 64 → 65、`versionName` 1.0.1 → 1.0.2；`SECURITY.md` 当前发布线同步为 1.0.2，避免 tag、Rust crate、APK 三处版本各说各话。

### 测试与验证（退出码均单独取，非管道假绿）

- `cargo test --lib`：**74 passed / 0 failed / EXIT=0**（升级前基线 70 passed，新增 4 条回归测试）。
- `cargo clippy --all-targets -- -D warnings`：**EXIT=0**（含新 example；修复一处 `manual_range_contains` 提示）。
- CI 的 7 个 Python 静态自检（Kotlin 词法/配对/SDK 边界/工具链/清单权限/secret 自测与扫描）：**全部 EXIT=0**。
- `cargo audit`：本机未安装 cargo-audit（AUDIT_EXIT=101，工具缺失，非代码问题）；CI 仍由 `taiki-e/install-action` 独立执行。

## [1.0.1] - 2026-11-14

维护与文档合规更新（全家桶依赖体检 / 文档与路线图复核）。不含功能性变更。

### 维护

- **版本号与文档一致性对齐**：README 版本徽章由遗留的 `1.0.0` 更正为 `1.0.1`，与 `moxsh/app/build.gradle.kts` 中已提交的 `versionName 1.0.1` / `versionCode 64` 及 SECURITY 支持矩阵保持一致（此前徽章滞后于代码）。
- **全家桶依赖体检推进**：MoX 全家桶各仓库开展依赖体检与文档合规核查；破坏性依赖变更已按 2026-11-11 审计要求纳入 ignore 守门。

### 文档

- 更新 [docs/roadmap.md](docs/roadmap.md) 至 2026-11-14，新增「近期生态进展」小节，如实记录：MoX 全家桶 npm 包（`@codecloud-dev/agent-core`、`@codecloud-dev/moxwebgpu`）已发布到 `@codecloud-dev` 组织；官网 mox-site 完成安全加固（全响应统一安全头、Functions 漏头修复并上线）；各仓库依赖体检 / 文档合规推进中。
- README「大版本进度」表更正：moxwebgpu 由「npm 待发布」更新为「已发布（npm）」，moxsh-terminal 标记为已发布。
- 修正 README 中过时的版本徽章与里程碑描述。

## [Unreleased]

### 计划中

- 性能打磨：120Hz 渲染、glyph atlas 离屏缓存、syscall 热路径优化
- 本地小模型接入（llama.cpp 端侧）
- 插件售卖支付流程（manifest 中 author/price/purchased 字段已预留）

## [1.0.0] - 2026-10-07

首个大版本里程碑（MoX 全家桶 1.0.0 同步发布）。本版本以**门面统一与里程碑**为主，不含功能性的「做绝」，为后续迭代留出空间。

### 门面 / 里程碑

- **应用图标统一品牌**：自适应图标前景由旧 `> _` 字形替换为仓库 `assets/logo.svg` 的 moxsh「M」终端字形（前景描边沿用近黑 `#0b0e1a`），青→靛→粉渐变背景层保留，App 与官方门户门面一致
- **版本号升 1.0.0**：`versionName` `0.6.2` → `1.0.0`，`versionCode` `62` → `63`
- **路线图板块文档化**：性能打磨（120Hz 渲染 / glyph atlas 离屏缓存 / NEON 向量化）、AI 端侧（llama.cpp）、`.mox` 生态等方向在 [docs/roadmap.md](docs/roadmap.md) 中显式记为「规划中 / 待定」，不在本次一次性实现

### 文档

- README 新增「大版本进度（MoX 全家桶 1.0.0）」对照表，标注 6 个公开仓库的 1.0.0 状态

[1.0.0]: https://mox-site.pages.dev/go?r=moxsh-terminal&p=releases/tag/v1.0.0

## [0.6.2] - 2026-10-06

### 新增

- **邮箱 + 密码独立账号(不再强制 GitHub 登录)**:`LoginActivity` 改为 GitHub / 邮箱双 Tab 登录页;邮箱 + 密码自注册(`EmailSignUpCard`,PBKDF2-HMAC-SHA256 + 随机盐);新增统一账号门面 `MoxAccount` 与登录态持久化 `EmailSessionStore`;GitHub 已验证邮箱可一键绑定,密码为可选项。

### 修复

- **版本号回归**:`versionName` 由遗留的 `0.5.0` 修正为 `0.6.2`(此前 v0.6.0 发布包内 APK 仍显示 0.5.0)。
- **4 处编译错误**:`KeyboardOptions` 导入修正为 `androidx.compose.foundation.text`(`GlassWidgets` / `EmailSignUpCard` / `TerminalView` —— 本项目所用 Compose 版本中 `KeyboardOptions` 位于 `foundation.text`,而非 `ui.text.input`);`SettingsScreen` 补 `stringResource` 与 `com.moxsh.R` 导入;`EmailSignUpCard` 注册成功回调改用局部非空 `val`,规避委托属性(自定义 getter)的智能转型失败。

[0.6.2]: https://mox-site.pages.dev/go?r=moxsh-terminal&p=releases/tag/v0.6.2

## [0.6.1] - 2026-09-30

### 修复

打通 release 全链路：main 分支 `Build moxsh APK` 由连续 5 次失败转为成功。

- **Gradle Kotlin DSL 脚本编译失败**：`app/build.gradle.kts` 里裸写 `java.util.Properties` / `java.net.URL`，部分 Gradle 版本的脚本编译环境无法解析根标识符 `java`，报 `Unresolved reference: util / net`；改为显式 `import`
- **自适应图标资源非法**：`ic_launcher_background.xml` 用了 VectorDrawable 不支持的 `<defs>` / `linearGradient android:id` 引用与 `<rect android:rx>`，且 `android:width/height` 缺 dp 单位；重写为合规写法（`<path>` + `<aapt:attr>` + `<gradient>`）
- **Compose 1.6.8 API 不匹配**：`Brush.linearGradient` 没有接收 `List<Pair>` 的重载，改传 vararg `Pair`；补 `Spring` / `animateFloatAsState` 导入；`MoxshTokens.XL2/XL` 修正为 `MoxshTokens.Spacing.XL2/XL`
- **Kotlin 变量先声明后使用**：`BootstrapInstaller.kt` 中 `lastError` 的声明晚于阶段 0 的 `catch`，导致 4 处 `Unresolved reference`
- **缺失导入**：补 `MainActivity.kt` 的 `java.io.File` / `java.io.FileOutputStream`，以及 `LoginActivity.kt` 的 `com.moxsh.R`（R 生成在 `applicationId` 包，子包文件不会自动解析）
- **R8 中止打包**：`androidx.security:security-crypto` 传递依赖 Tink，引用 `com.google.errorprone.annotations.*` 与 `javax.annotation.*` 两组仅编译期可见的注解，release classpath 中没有它们，R8 视为硬错误；按 R8 生成的 `missing_rules.txt` 建议以 `-dontwarn` 精确抑制

### 变更

- `.gitignore` 补充 `node_modules/` 与本地仓库副本目录，避免 `git add -A` 将其以 gitlink(160000) 形式误纳入索引

[0.6.1]: https://mox-site.pages.dev/go?r=moxsh-terminal&p=releases/tag/v0.6.1

## [0.6.0] - 2026-09-28

### 新增

- **PTY 内核四项强化**：`Pty::write` 处理 `EAGAIN`（非阻塞 master 写满重试）、`ptsname_r` 可重入（消除并发开会话竞态）、`read` 折叠 `EIO` 为干净 `EOF`、新增 `exitStatus` 收割 API（宿主 4 项测试覆盖退出码/运行中等路径）
- **液态玻璃设计系统增强**：`LocalGlassAccent` CompositionLocal 实现主题色流动、`glassPress` 弹性按压动效、`glassSheen` 高光渐变、`GlassSurface` 渐变描边、`GlassFAB` 主题色染色；修复 `isSpecified` 扩展属性导入
- **命令云同步 MVP**：`CommandHistoryStore` 本地 JSONL 离线队列、`SyncClient` 对接云端同步后端（`POST /sync/push`、`GET /sync/pull`，last-write-wins）、`ExecutionEngine.inputRecorder` 喂入钩子、`SettingsScreen`「账号与云同步」卡片（登录/退出 + 开关 + 立即同步）
- **登录入口接线**：主界面 👤 按钮跳转 `LoginActivity`，深链 `moxsh://auth.callback` 回跳解析 token 存入 `SessionStore`

### 修复

- **CI 持续构建失败的真正根因**：`CommandHistoryStore` 的 KDoc 中写了 `与同步端点 /sync/* 一致`，其中的 `/*` 被 Kotlin 词法器当作（嵌套的）块注释起始符，导致该文件第 28 行起的所有声明被整段吞成注释，表现为 `25:40 Missing '}'` + `103:1 Unclosed comment`，并级联出 5 处 `Unresolved reference`。编辑器里肉眼完全看不出来，只有编译器才会炸
- **CI 防回归**：新增 `.github/scripts/check_kotlin_lexer.py` 源码静态自检（按嵌套块注释语义扫描，另查 BOM / CRLF / 裸控制字符），在编译前执行，早失败早定位

### 变更

- GitHub 用户名更名为 `codecloud-dev`（全量替换 + 官网 base64）
- 全套文档（README/CHANGELOG/CONTRIBUTING/SECURITY/CODE_OF_CONDUCT/SETUP/验收）统一液态玻璃视觉装饰

[0.6.0]: https://mox-site.pages.dev/go?r=moxsh-terminal&p=releases/tag/v0.6.0

## [0.5.1] - 2026-09-28

### 新增

- **GitHub 账号登录**：OAuth 全流程（App 深链 `moxsh://auth.callback` 回跳 + 后端换发 JWT），`EncryptedSharedPreferences` 加密存取 token
- **轻量同步后端**：Cloudflare Workers + D1（边缘 SQLite），schema 预留会员 / 云同步 / 付费插件市场
- **官网三板块**：路线图、Mox 系列愿景、社区（Discussions）+ 登录入口

### 修复

- `LoginActivity` 缺失 `setContent` 导入导致 compileReleaseKotlin 失败（登录模块首个真实编译通过版本）
- CI 构建加重试与失败诊断（自动建 issue 暴露尾部日志）

[0.5.1]: https://mox-site.pages.dev/go?r=moxsh-terminal&p=releases/tag/v0.5.1

## [0.5.0] - 2026-09-27

首个以 GitHub Actions 流水线构建 APK 的版本：终端内核到图形化管理全家桶全链路落地；真机长测与打磨持续进行中。

### 新增

- **Rust 终端内核**（terminal-core）：PTY 会话引擎、VT/xterm 转义序列解析、滚动回滚缓冲（超 10000 行自动落盘 mmap 兜底，防 OOM）
- **PRoot 容器引擎**（纯 Rust 自研，融合上游 proot 6.1+ 行为特性）：路径翻译规则引擎、ptrace 系统调用拦截改写（覆盖 open/stat/execve/chdir 等高频集）、`proot` / `proot-distro` 等价 CLI 兼容层
- **发行版管理**：Ubuntu / Debian / Kali / Alpine 一键安装（国内镜像优先 + sha256 校验 + 官方回退），支持自定义 rootfs tar、备份与恢复
- **液态玻璃 UI**：基于 Jetpack Compose 的全套玻璃质感界面，覆盖终端、管理器、商店、AI 对话
- **图形化管理四件套**：发行版管理器、图形包管理器（双源：.mox 自有格式 + apt）、资源监控面板、小白引导向导
- **.mox 插件包格式**：tar 容器 + manifest.json + HMAC-SHA256 签名，统一承载插件 / AI 技能 / 主题 / rootfs 四种类型，含权限声明模型
- **插件商店**：浏览、一键安装、卸载、启停、更新、本地上传 .mox、云端源接口（内置目录兜底）
- **AI 助手**：OpenAI 兼容接口（自定义 base URL）+ 国内预置（DeepSeek / 智谱 / 通义 / Kimi），自然语言直达图形化操作（装发行版 / 装包 / 换源 / 跑命令 / 解释报错），高危操作弹玻璃确认卡
- **Bootstrap 安装流程**：首次启动自动下载 bootstrap rootfs 并初始化 `$PREFIX`
- **持续集成**：GitHub Actions 自动构建 Release APK，以 Artifact 形式发布

### 说明

- 项目为 100% clean-room 实现：包层面兼容 Termux 生态，代码层面零复用
- 与 Termux 的关系详见 [README](README.md#和-termux-是什么关系)

[Unreleased]: https://mox-site.pages.dev/go?r=moxsh-terminal&p=compare/v1.0.2...HEAD
[1.0.2]: https://mox-site.pages.dev/go?r=moxsh-terminal&p=releases/tag/v1.0.2
[1.0.1]: https://mox-site.pages.dev/go?r=moxsh-terminal&p=releases/tag/v1.0.1
[0.5.0]: https://mox-site.pages.dev/go?r=moxsh-terminal&p=releases/tag/v0.5.0
