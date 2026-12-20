# moxsh AI 原生终端：接入端侧推理引擎

> 版本：1.3.0.0100 · 2026-12-20
> 目标：把终端从「命令窗口」升级为「程序可驱动的界面」——在手机上用自然语言生成命令、
> 解释命令、自修复报错、驱动 AI SSH，全程可离线、可审计、零静默降级。

本文描述 moxsh-terminal 如何与本地推理引擎 [mox-llm-studio](https://github.com/codecloud-dev/mox-llm-studio)
协同，把「端侧模型」变成终端的一等能力。文中涉及的现有代码位置均给出路径；标记为
「规划中」的部分是明确的设计契约，尚未落地，不冒充已交付。

---

## 1. 为什么是「AI 原生终端」

手机终端的两个真实痛点：

1. **打字难、命令难记**：触屏输入长命令成本高，记不住 `find`/`sed`/`jq` 参数。
2. **报错看不懂**：一屏红字，复制出来搜索往往比解决问题更费时。

行业趋势是 agentic CLI——让模型生成命令、解释命令、修命令，并把 LLM 当作可调用工具
的执行循环。moxsh 的优势在于：它已经有一套完整的 **Rust 内核 + 会话 + 工具插槽**，
AI 不需要「另起炉灶」做聊天窗口，而是直接接到真实 PTY 与真实会话上。

核心判断：**端侧推理是体验拐点，不是噱头**。低延迟、不烫、不掉电、离线可用，决定
「AI 终端」是常用功能还是一次性 demo。因此推理默认走本地引擎，云端仅作可选兜底。

---

## 2. 总体架构

```
┌─────────────────────────────────────────────────────────────┐
│  界面层（Jetpack Compose · plugin-ai）                       │
│   AiChatScreen / 玻璃确认卡 / ExtraKeys 自然语言输入框         │
└────────────────────────┬────────────────────────────────────┘
                         │ 用户一句话
                         ▼
┌─────────────────────────────────────────────────────────────┐
│  编排层（AgentExecutor · ReAct 循环）                        │
│   system prompt + SkillSystem 增强 + OfflineKnowledge 检索   │
│   → 工具选择 → 确认门 → 执行 → 结果回灌（多轮）              │
└────────────────────────┬────────────────────────────────────┘
                         │ OpenAI 兼容 /v1/chat/completions（SSE）
                         ▼
┌─────────────────────────────────────────────────────────────┐
│  传输层（AiTransport · OpenAiCompatTransport）               │
│   可取消、可退避、统一错误分类；Local 不要求 apiKey           │
└────────────────────────┬────────────────────────────────────┘
                         │ 回环 HTTP 127.0.0.1:PORT（不出设备）
                         ▼
┌─────────────────────────────────────────────────────────────┐
│  推理引擎（mox-llm-studio · llama.cpp）                      │
│   GGUF / INT4·INT8 / GPU offload / 批处理 / 设备idle 释放     │
└─────────────────────────────────────────────────────────────┘
                         ▲ 工具真实副作用走这里 ↓
┌─────────────────────────────────────────────────────────────┐
│  执行层（Rust 内核 + C-ABI/JNI）                             │
│   PTY 会话 / execve / OSC 133 退出码 / Ed25519 主机校验       │
└─────────────────────────────────────────────────────────────┘
```

编排层与执行层是**现有代码**（`moxsh/plugins/plugin-ai/`、`moxsh/terminal-core/`），
推理引擎是**外部进程**，两者通过 OpenAI 兼容协议解耦。切换 Local 与云端 Provider
只改配置、不改上层代码——这是 `AiProvider` 枚举设计时就预留的契约。

---

## 3. 接入 mox-llm-studio：一条 OpenAI 兼容端点

mox-llm-studio 自带 llama.cpp HTTP server，暴露 `/v1/chat/completions`（含 SSE 流式），
因此 moxsh 侧几乎零适配成本。

### 3.1 现有配置锚点

`AiClient.kt` 中已预置：

```kotlin
Local("本地模型（端侧，M7）", "http://127.0.0.1:8080/v1", "local")
```

配置结构 `AiConfig`（`provider / baseUrl / apiKey / model / temperature`）：
- `effectiveBaseUrl`：`baseUrl` 非空优先，否则用 `provider.defaultBaseUrl`；
- `isUsable`：`provider == Local` 时**不要求 apiKey**，只校验端点非空；
- Agent 场景 `temperature` 建议 `0.3`，降低幻觉式工具调用。

### 3.2 握手与就绪探测（规划中，契约如下）

引擎未就绪时**不直接发对话请求**，先做就绪探测，避免把「连接被拒绝」误判成模型答非所问：

| 步骤 | 请求 | 期望 | 失败处理 |
| --- | --- | --- | --- |
| 1 | `GET /v1/models` | 200 + 至少一个 model id | 明确报「引擎未启动」，引导一键启动 |
| 2 | 检查返回 model | 与 `AiConfig.model` 一致 | 提示可用模型列表，不让用户盲填 |
| 3 | 首轮 `POST /v1/chat/completions` | SSE 分片 | 超时/5xx 进入退避重试（可取消） |

端口默认 `8080`，可在设置页覆盖；所有请求走 **loopback**，不绑定 `0.0.0.0`，
不经过任何代理。`OpenAiCompatTransport` 已支持：SSE 流解析、`isCancelled` 探针、
429/5xx/网络类指数退避 + ±20% 抖动、认证/协议错误不重试。

### 3.3 引擎启动方式（规划中）

- **前台服务托管**：`AiService`（现有，foreground service）持有 `AgentExecutor` 单例；
  规划中新增对引擎进程的生命周期托管——按 Wake-Execute-Sleep 拉起/释放，见
  [docs/edge-compute.md](edge-compute.md)。
- **一键启动入口**：设置页「本地引擎」卡片，点击后启动 mox-llm-studio 的后台推理
  服务并等待 `/v1/models` 就绪；失败给出明确原因（模型文件缺失 / 内存不足 / 端口占用）。

---

## 4. 四大 AI 原生能力

### 4.1 自然语言生成命令

用户输入「找出最近 3 天改过的、大于 10MB 的 log 文件」，模型**不直接执行**，而是产出
结构化工具调用：

```json
{
  "tool": "run_command",
  "args": {
    "command": "find $PREFIX/var/log -type f -mtime -3 -size +10M -name '*.log'",
    "cwd": "/",
    "risk": "LOW",
    "why": "按修改时间与大小筛选日志文件"
  }
}
```

关键点：
- `run_command` 工具的定义与风险分级在 `AgentTools.kt`（`ToolSpec.parametersJson`）；
  命令只在**用户明确要求执行**时才放行（`description` 已明确该约束）。
- 高危操作（覆盖文件、改源、卸载）标 `HIGH`，由 `AgentExecutor` 挂**玻璃确认卡**，
  用户点「确认」才执行——这是 `confirm` 挂起门，不绕过。
- 生成结果先以「拟执行命令 + 解释」预览，用户可编辑后再执行，避免不可见执行。

### 4.2 命令解释

选中一段命令或粘贴历史命令，走 `explain_error` 工具路径（现有 `AgentTools.kt` 中
`name = "explain_error"`）：
- 模型逐段拆解命令：命令名、参数、管道、重定向、环境变量；
- 结合 `OfflineKnowledge`（12 条内嵌 tldr/报错语料）做**本地检索增强**——命中才追加到
  system prompt，无命中零开销，省 token 且离线可用；
- 输出面向手机阅读的短句，不堆 man page。

### 4.3 错误自修复（核心闭环）

这是从「解释」升级为「闭环」的关键：把报错、退出码、上一条命令一起回灌给模型，
让其给出**可执行修复**而非泛泛建议。

数据来源（均为现有内核能力）：
- **OSC 133**（`parser.rs`）：`A`/`B`/`C` 分段与 `D` 退出码，经 `moxsh_kernel_identity`
  能力清单暴露；`ExecutionEngine.shellMarks` 提供分段导航。
- **PTY 原始输出**：回滚环形缓冲（`OverflowBuffer`/mmap 兜底），可取最近 N 行。
- **命令历史**：`CommandHistoryStore`（本地 JSONL，上限 1000 条）给出上一条命令。

修复循环（规划中，编排层已具备多轮 ReAct 条件）：

```
捕获失败(exit!=0 + stderr 末 N 行)
   → 构造修复 prompt(命令 + 报错 + 退出码 + 环境提示)
   → 模型产出候选修复命令(risk 分级)
   → 低危：预览后执行；高危：确认卡
   → 重新执行 → 读 OSC 133 退出码
        ├─ 0   → 成功，结束
        └─ !=0 → 最多重试 K 次(K 默认 1~2)，仍失败则如实报告并停止
```

**防死循环**：K 有硬上限，且每轮把已尝试的失败命令写入上下文，禁止模型重复同一建议。
**零静默降级**：K 次后不「假装成功」，不返回未经执行的命令当作结果。

### 4.4 移动 AI SSH

手机 SSH 的痛点是「记不住主机、参数复杂、断线难恢复」。moxsh 已有 SSH 多主机记录、
端口转发、主机密钥指纹校验、Ed25519 密钥管理（见 `docs/roadmap.md` M7 表），在此之上
叠加 AI：

| 能力 | 实现路径 | 安全约束 |
| --- | --- | --- |
| 自然语言连机 | 「连生产机 app-server」→ 解析为 `ssh -i <key> user@host -p <port>` | 主机必须先在已记录列表；不凭空拼未知主机 |
| 命令代填 | 远端命令经确认卡后写入 PTY | 只投递到已存在 SSH 会话，不新开任意执行 |
| 报错解读 | 远端 stderr + 退出码回灌修复循环 | 同上，低危预览/高危确认 |
| 断线恢复 | 结合会话保活与 `CommandHistoryStore` | 重连必须重新校验主机密钥指纹 |

**主机密钥校验绝不交给模型**：Ed25519 指纹比对是内核侧硬校验，模型只负责「选哪台已记录主机」
与「生成命令文本」，无权放行未知指纹。规划中的 AI SSH 走内核已有 IPC 入口，不暴露文件/
任意命令执行能力。

---

## 5. 端到端数据流（一次「生成并执行」）

```
① 用户点击 ExtraKeys「✨」输入自然语言
② AiChatScreen → AgentExecutor.start(userText)
③ SkillSystem.augmentWithOfflineKnowledge(systemPrompt, userText)  // 本地检索，命中才加
④ OpenAiCompatTransport 以 SSE 请求 127.0.0.1:8080/v1/chat/completions
   ├─ onDelta → 流式上屏（可中断：AbortSignal /「■ 停止」）
   └─ 工具调用 JSON → 解析为 ToolCall
⑤ AgentExecutor.executeTool：
   ├─ 风险分级 → 高危挂 GlassConfirmCard，等待用户确认
   └─ 低危 → 直接调 C-ABI/JNI → Rust 内核 execve 到 PTY
⑥ 内核输出回灌：OSC 133 退出码 + stderr + shellMarks
⑦ 失败 → 回到 ④，最多 K 轮；成功 → 输出最终答复与已执行命令
```

每一步都可取消、都有可核对的中间态，不存在「模型说了但没执行 / 执行了却不告诉用户」的黑盒。

---

## 6. 隐私与离线保证

1. **默认本地**：`AiProvider.Local` 的 baseUrl 是回环地址，请求不出设备；无网络也能用。
2. **零 Key 依赖**：Local 不要求 apiKey；云端 Provider 的 Key 仅在内存中流转，落盘经
   `AiConfigStore` 加密（EncryptedSharedPreferences / Android Keystore）。
3. **知识包离线**：`OfflineKnowledge` 的 12 条语料内嵌 APK，无网也能做 RAG 增强。
4. **可审计**：所有 AI 触发的命令都经过确认门与 `CommandHistoryStore` 本地历史，
   用户可回看「AI 到底跑了什么」。
5. **不上传**：不采集命令输出、文件路径、主机名上送模型服务；Local 模式下模型权重、
   提示词、输出全部停留在设备。
6. **云端可选**：用户显式选择云端 Provider 才产生外部请求，且切换有清晰提示，不偷偷发生。

---

## 7. zero-silent-fallback 原则（强制）

> 绝不静默降级：失败必须可见、可解释、可恢复；不得用更弱但「看起来能跑」的路径
> 悄悄替换用户选择的能力。

| 场景 | 禁止行为 | 正确行为 |
| --- | --- | --- |
| 本地引擎未启动 | 偷偷切到云端 API 继续回答 | 明确提示「本地引擎未就绪」，提供一键启动；由用户决定是否切云端 |
| 模型返回非法工具调用 | 忽略错误、按空结果「成功」返回 | 报错并展示原始返回，终止本轮 |
| 修复重试 K 次仍失败 | 把最后一条未执行命令说成「已修复」 | 如实报告失败、附报错与已尝试项，停止 |
| 端口/模型不匹配 | 换一个模型悄悄重试 | 列出可用模型，要求用户确认 |
| 主机密钥指纹不符 | 模型「放行」或跳过校验 | 内核硬拒绝，展示指纹差异，绝不连 |

这条原则与 bootstrap 的 fail-closed 一脉相承：`verifyBootstrap` 哈希不符立即中止，
绝不静默回退到不可信来源。AI 能力同样——**宁可明确失败，不可 deceptive 成功**。

---

## 8. 端侧运行约束

AI 能力直接受设备资源约束，必须与端侧治理联动（详见
[docs/edge-compute.md](edge-compute.md)）：

- **延迟**：首 token 时间（TTFT）优先于吞吐；本地模型按设备 NPU/GPU 能力选 INT4/INT8。
- **温控/电池**：推理是突发负载，采用 **Wake-Execute-Sleep（WES）**——需要时唤醒引擎，
  完成即释放内存与设备锁，空闲不常驻占用。
- **内存**：模型上下文与回滚缓冲共享内存预算；低内存设备降上下文窗口，不 OOM。
- **离线**：引导包、知识包、模型文件全部本地；无网不影响核心能力。

---

## 9. 落地状态（诚实标注）

| 能力 | 状态 | 依据 |
| --- | --- | --- |
| `AiProvider.Local` 配置锚点 | ✅ 已落地 | `AiClient.kt` 预置回环端点，Local 不要求 apiKey |
| OpenAI 兼容传输（流式/取消/退避） | ✅ 已落地 | `OpenAiCompatTransport` |
| 工具调用 + 确认门 + 多轮 ReAct | ✅ 已落地 | `AgentExecutor` / `AgentTools` / `GlassConfirmCard` |
| 离线知识 RAG 增强 | ✅ 已落地 | `OfflineKnowledge`（12 条），`SkillSystem.augmentWithOfflineKnowledge` |
| OSC 133 退出码 + 命令历史 | ✅ 已落地 | `parser.rs` / `ExecutionEngine.shellMarks` / `CommandHistoryStore` |
| SSH 多主机 + 指纹校验 + Ed25519 | ✅ 核心逻辑已落地 | `docs/roadmap.md` M7 表 |
| 引擎就绪探测 / 一键启动 | 🟡 规划中 | 本文第 3 节契约，未接入 |
| 错误自修复多轮闭环（K 上限） | 🟡 规划中 | 编排层已有多轮能力，修复策略未固化 |
| 移动 AI SSH 自然语言编排 | 🟡 规划中 | 依赖就绪探测与修复闭环 |
| 模型调用 WES / 温控联动 | 🟡 规划中 | 见 edge-compute.md |

> 🟡 = 明确的设计契约与方向，尚未交付，不承诺时间表。所有「已落地」项均可在
> 对应源码路径与 `CHANGELOG.md` 的验证记录中核对。

---

## 10. 参考

- mox-llm-studio：<https://github.com/codecloud-dev/mox-llm-studio>（本地大模型工作台，OpenAI 兼容端点）
- 端侧能力矩阵：[docs/edge-compute.md](edge-compute.md)
- 插件/工具协议：[docs/plugin-fabric-protocol.md](plugin-fabric-protocol.md)
- 命令体系：[docs/commands.md](commands.md)
