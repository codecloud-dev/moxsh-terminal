# moxsh 端侧计算能力矩阵

> 版本：1.3.0.0100 · 2026-12-20
> 本文盘点 moxsh-terminal 在 Android 端侧的能力现状，明确区分「已落地」与「规划中」。
> 标注 🟡 的条目是方向或契约，尚未交付，不冒充已实现；以源码和 CHANGELOG 验证记录为准。

端侧 AI 的胜负手不是参数量，而是**真实闭环**：CPU+GPU+NPU 异构调度、INT8/INT4 量化、
Wake-Execute-Sleep 空闲释放、温控/电池治理。用户要的是**低延迟、不烫、不掉电、离线可用**。
moxsh 的终端内核与自研运行环境为这些能力提供了底层支撑。

---

## 1. 能力总表

| # | 能力 | 状态 | 落点 / 说明 |
| --- | --- | --- | --- |
| 1 | 原生 ARM64 / Bionic | ✅ 已落地 | NDK 交叉编译，4 ABI，`arm64-v8a` 原生；对齐 Termux `$PREFIX` 约定，吃 Bionic libc |
| 2 | NEON SIMD 热路径 | 🟡 部分落地 | 架构白皮书列为方向；核心哈希/解析已向量化空间，脏区 diff / NEON 热路径优化仍规划中 |
| 3 | SHA-256 / Ed25519 校验 | ✅ 已落地 | 包验签改 Ed25519 公钥（1.2.0）；bootstrap 构建期 SHA-256 校验（1.3.0）；fail-closed |
| 4 | CPU+GPU 协同（Vulkan compute） | 🟡 规划中 | 推理引擎侧（mox-llm-studio）按设备能力 offload；终端侧提供调度与生命周期 |
| 5 | INT8 / INT4 量化推理 | 🟡 规划中（引擎侧） | 由 GGUF 量化模型与 llama.cpp 决定；终端按设备选择模型档位 |
| 6 | Wake-Execute-Sleep（WES）空闲释放 | 🟡 规划中 | 需要时唤醒引擎，完成即释放内存与设备锁，空闲不常驻 |
| 7 | 温控 / 电池治理 | 🟡 规划中 | 突发负载下限制并发、按温度/电量降档；避免持续唤醒锁 |
| 8 | 国内源一键配置 | ✅ 已落地 | 包源清华/中科大/阿里云优先 + 官方兜底；DNS 宿主优先；bootstrap 零网络装上即用 |
| 9 | 16KB 页兼容 | ✅ 已落地 | native `.so` 链接参数 `-Wl,-z,max-page-size=16384`；targetSdk 35 |
| 10 | 液态玻璃低版本回退 | ✅ 已落地 | 高版本实时模糊，低版本静态回退；无障碍降动效 |
| 11 | 本地 RAG 知识包 | ✅ 已落地 | `OfflineKnowledge` 12 条内嵌语料，离线检索增强 |
| 12 | 端侧推理引擎接入 | 🟡 规划中 | `AiProvider.Local` 锚点已就位，引擎就绪探测/一键启动待接入 |

> 统计：12 项中 **7 项已落地 / 5 项规划中（含 1 项部分落地）**。端侧计算是持续工程，
> 不在此处一次性做绝。

---

## 2. 原生 ARM64 / Bionic（✅ 已落地）

- **4 ABI 原生**：自研 bootstrap 用 Android NDK 交叉编译 aarch64 / arm / i686 / x86_64
  四个 ABI 的**静态**核心（busybox 1.36.1，ash + 200+ 命令），无仿真开销。
- **ABI 无感匹配**：单一 APK 内置四 ABI，按 `Build.SUPPORTED_ABIS` 静默选择，不暴露
  「正在匹配」等内部细节。
- **Bionic 兼容**：构建配置含 bionic 兼容补丁（`scripts/bootstrap/*.patched`），构造
  `$PREFIX` 走 Termux 约定路径；`*.deb` 原生运行。

关键约束：Android 10+ 对 app 私有目录施加 W^X/noexec。1.3.0 把可执行核心以 **native lib**
形式随 APK 打包、由系统从 APK mmap 加载（走 `nativeLibraryDir`），彻底规避「写盘后 exec」
被拒——这是端侧原生执行能成立的前提。

---

## 3. NEON SIMD 与哈希校验（✅/🟡）

- **SHA-256 / HMAC-SHA256**（✅）：`terminal-core` 自研实现，微基准实测 1 MiB 约
  **275 MB/s**、64 KiB HMAC 约 **281 MB/s**（数值随机器负载波动，非固定 SLA）。
- **Ed25519 包验签**（✅）：1.2.0 起移除 `DEV_FALLBACK_SECRET`，构建期注入公钥，
  release 构建 fail-closed，私钥不进 APK。
- **bootstrap 完整性**（✅）：四个 zip 构建期 SHA-256 校验，不符立即中止，绝不静默回退。
- **NEON 向量化 / 脏区 diff**（🟡）：架构白皮书列为性能方向；回滚环形缓冲、VT 解析等
  已有微基准，进一步 NEON 热路径优化仍在规划中，不虚报。

---

## 4. CPU+GPU 协同与量化推理（🟡 规划中）

端侧推理是 moxsh 的**外部引擎能力**，由 mox-llm-studio 提供，终端侧负责驱动与生命周期：

- **异构调度**（🟡）：按设备 NPU/GPU 能力把 GGUF 模型的部分层 offload 到 GPU（Vulkan
  compute / llama.cpp backend），CPU 承担调度与轻量算子。终端不绑定具体后端，只通过
  OpenAI 兼容端点通信。
- **INT8 / INT4**（🟡）：由模型量化档位决定；终端按设备内存与性能选档（低档设备 INT4、
  高档 INT8），目标是 TTFT 优先而非吞吐。
- **CPU+GPU 协同**（🟡）：模型加载、KV cache、prefill/decode 分阶段调度，避免 GPU 与
  渲染线程抢带宽导致界面掉帧。

> 这些能力**规划中**，依赖引擎侧进度；moxsh 侧先固化接口契约（见
> [docs/ai-native-terminal.md](ai-native-terminal.md)），不提前宣称已交付。

---

## 5. Wake-Execute-Sleep（WES）空闲释放（🟡 规划中）

推理是突发负载，常驻引擎会持续耗电、发热。WES 策略：

```
空闲：引擎进程退出，模型权重从内存释放，不持唤醒锁
  ↓ 用户发起 AI 请求 / 定时触发
唤醒：拉起引擎 → 加载模型 → 就绪探测（/v1/models）
  ↓
执行：完成本轮推理（含多轮工具循环）
  ↓ 空闲计时器到期（如 60s 无新请求）
休眠：释放 KV cache / 模型内存 / 唤醒锁，回到空闲
```

- **收益**：空闲零占用；避免「后台常驻 AI」掉电。
- **护栏**：休眠不影响正在进行的 SSE 流；`AiService`（foreground service）与 WES 协调，
  杀后台可断流但可恢复会话（`sharedExecutor`）。
- **状态**：🟡 规划中，未接入。

---

## 6. 温控 / 电池治理（🟡 规划中）

- **温度/电量感知**：突发推理时读取 `BatteryStatus`（termux-battery-status 等价能力，
  `docs/commands.md` 有盘点），高温或低电量时降并发、降上下文窗口、推迟非紧急任务。
- **唤醒锁纪律**：不为 AI 长时间持 `WakeLock`；WES 唤醒期间持锁，完成即释放。
- **后台克制**：遵循 Android Doze/后台限制，不靠常驻服务绕限制。
- **状态**：🟡 规划中。

---

## 7. 国内源一键配置（✅ 已落地）

针对「Termux 官方包国内下载失败」的真实反馈，1.3.0 做成了装上即用：

- **零网络安装**：四个自研 bootstrap 包直接入库 `app/src/main/assets/`，首启零网络解压
  并初始化 `$PREFIX`，国内外一致，彻底消除国内下载失败。
- **包源国内优先**：`change_repo` 工具与自研 profile 做清华/中科大/阿里云镜像优先 +
  官方源兜底（见 `AgentTools.kt` 的 `change_repo`）。
- **DNS 宿主优先**：回退国内公共 DNS，弱网可用性更好。
- **一键外部存储骨架**：`termux-setup-storage` 等价能力一键建立 `~/storage`。

---

## 8. 安全与完整性（横跨各能力）

- **fail-closed**：bootstrap 哈希不符 → 中止；包验签公钥不符 → 拒绝；引擎未就绪 →
  明确报错，不静默切云端（见 [ai-native-terminal.md §7](ai-native-terminal.md) 的
  zero-silent-fallback 原则）。
- **加固 IPC**：挑战-响应 + HMAC-SHA256 鉴权；插件 IPC 受 `PLUGIN_IPC` 权限守卫；
  AIDL 输入上限 4096 字符，只投递到已存在 PTY，不暴露文件或任意命令执行。
- **最小权限**：主机密钥指纹校验、Ed25519 私钥不出设备；SSHD 命令不越权。

---

## 9. 验证与复现

端侧能力的可复现验证入口（节选自 README / CHANGELOG）：

```bash
# Rust 内核质量门（含哈希/VT/回滚基准）
cd moxsh/terminal-core
cargo test --lib
cargo clippy --all-targets -- -D warnings
cargo run --release --example benchmark -- 20   # 六条热路径真实微基准

# 纯 Kotlin 核心逻辑自测（零框架 JVM）
bash scripts/run-core-logic-tests.sh

# APK 构建（需要 Android SDK/NDK）
cd moxsh && ./gradlew --no-daemon assembleDebug
```

bootstrap 四个包与 SHA-256 清单逐包可核对（`bootstrap-sha256.json`）；构建期
`verifyBootstrap` 任务强制校验，缺失/损坏直接失败。

---

## 10. 参考

- AI 原生终端架构：[docs/ai-native-terminal.md](ai-native-terminal.md)
- 架构白皮书：[docs/architecture.md](architecture.md)
- 命令体系：[docs/commands.md](commands.md)
- 路线图：[docs/roadmap.md](roadmap.md)
