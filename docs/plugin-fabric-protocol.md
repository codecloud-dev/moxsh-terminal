# Moxsh 插件织物协议（MFP v1）

> Moxsh Fabric Protocol。设计目标对齐 dsh（DeepSeek Harness）的「一切皆插件」，但传输层语言无关：**任何能读写 stdin/stdout 的进程都能当插件**，不受 Kotlin/Node 限制。

## 0. 三条铁律

1. **官方市场不可替换**：`market.official` 是唯一信任锚，内置于内核引导层。任何插件不得声明覆盖/替换/卸载它；运行时对保留 id 的注册、覆盖、禁用请求一律拒绝（`ERR_RESERVED_SLOT`）。
2. **其余一切皆可替换**：终端渲染、会话后端、SSH 传输、推理引擎、主题、键位、命令、AI 技能、UI 区块、模型路由——全部作为「能力插槽」注册，后加载的插件可替换先前实现（`replace: true`），卸载时按逆序恢复。
3. **极小编写门槛**：一个插件 = 一个 `plugin.json` + 一个可执行入口。入口只需对 `initialize` 回一句 JSON。Python / Node / Shell / Go / Rust / C 都能写，无需编译进宿主、无需 SDK 强制依赖。

## 1. 传输层

- 宿主以子进程启动插件入口，`stdin`/`stdout` 交换 **NDJSON**（每行一个 JSON 对象，UTF-8，`\n` 结尾）。
- `stderr` 仅作日志，不参与协议。
- 每行上限 1 MiB；超限宿主杀进程并标记插件 `FAULTED`。
- 消息为 JSON-RPC 2.0 子集，字段：`jsonrpc:"2.0"`、`id`（请求必带，通知无）、`method`、`params`、`result` / `error{code,message}`。

## 2. 生命周期

```
宿主 → {"method":"initialize","params":{...}}        （握手，带 hostInfo/capabilities/grantedPermissions）
插件 → {"id":1,"result":{"name","version","contributes":[...]}}
宿主 → {"method":"enabled"}                            （注册全部 contributes，插件进入工作态）
... 宿主调用插件注册的 tool/command/hook ...
宿主 → {"method":"disabled"}                           （插件须在 2s 内撤销自身副作用并退出，否则被 kill）
```

- `ping` / `shutdown` 为必备方法；插件不响应 `initialize` 或 5s 超时 → `FAULTED`，不注册任何能力。
- **可逆副作用**：`contributes` 里每一项注册都记入宿主的「撤销栈」；插件 `disabled` 或崩溃时逆序执行撤销（删除 tool、摘 UI slot、恢复被替换的前任实现）。宿主不依赖插件自己清理。

## 3. 能力插槽（contributes）

| 类型 | 声明示例 | 说明 |
| --- | --- | --- |
| `tool` | `{"type":"tool","name":"weather","schema":{...}}` | AI 可调用工具，宿主转发 `tool/call` |
| `skill` | `{"type":"skill","name":"code-review"}` | 任务型指令包，按需加载 |
| `command` | `{"type":"command","name":"clear","title":"清屏"}` | 命令面板条目（`!` 直通 shell 保留给内核） |
| `ui` | `{"type":"ui","slot":"settings","title":"..."}` | UI 区块，声明挂载槽位 |
| `theme` | `{"type":"theme","name":"glass"}` | 配色/字体主题包 |
| `keybinding` | `{"type":"keybinding","key":"Ctrl+K","command":"..."}` | 快捷键绑定 |
| `session-backend` | `{"type":"session-backend","name":"local-pty"}` | 会话后端，可替换（SSH / proot / 远程） |
| `inference-backend` | `{"type":"inference-backend","name":"llama.cpp"}` | 推理引擎后端，可替换（llm-studio 接此） |
| `renderer` | `{"type":"renderer","name":"gpu"}` | 终端渲染器，可替换 |
| `provider` | `{"type":"provider","name":"ollama"}` | 模型/搜索等外部提供方 |

每条 contribution 可带 `replace: "<slot-id>"`（替换指定现有实现）或 `replace: true`（替换同 name 默认实现）。**替换目标为 `market.official` 时拒绝**。

## 4. 权限

沿用 manifest 的 `permissions` 集合（`manage_sessions` / `read_screen` / `run_command` / `network` / `storage` / `subscribe_events` / `register_skill` / `clipboard` / `post_notification` / `vibrate`）。宿主在 `initialize` 时把已授予权限传给插件；插件调用未授权能力 → 宿主回 `ERR_PERMISSION` 并记审计。

## 5. 插件清单 plugin.json（v2，向后兼容 v1）

在 v1 的 `id/name/version/type` 必填基础上新增可选字段：

```json
{
  "schemaVersion": "2.0",
  "id": "weather.py",
  "name": "天气工具",
  "version": "1.0.0",
  "type": "plugin",
  "runtime": "python3",                 // 解释器等；缺省表示原生可执行文件
  "entry": "main.py",                   // 相对包根的可执行入口
  "contributes": [ ... ],               // 见 §3
  "replaceable": true,                  // 本插件自身是否允许被替换（官方市场 const false）
  "permissions": ["network"],
  "minPluginApi": "1.0"
}
```

- 保留 id 前缀 `market.` / `kernel.` 为官方专用，第三方 manifest 使用即校验失败（`ERR_RESERVED_SLOT`）。
- v1 清单（无 `schemaVersion:2.0` 或无 `contributes`）按旧路径加载，行为不变。

## 6. 最小插件示例（完整可运行，无 SDK 依赖）

Python：

```python
import sys, json
for line in sys.stdin:
    m = json.loads(line)
    if m.get("method") == "initialize":
        print(json.dumps({"id": m["id"], "result": {
            "name": "hello", "version": "1.0.0",
            "contributes": [{"type":"command","name":"hello","title":"Hello"}]
        }}), flush=True)
    elif m.get("method") == "ping":
        print(json.dumps({"id": m["id"], "result": "pong"}), flush=True)
    elif m.get("method") == "shutdown":
        break
```

Shell（只需 `ping`，演示极简）：

```sh
while IFS= read -r line; do
  case "$line" in
    *'"method":"initialize"'*) printf '%s\n' '{"id":1,"result":{"name":"sh-demo","version":"1.0.0","contributes":[]}}' ;;
    *'"method":"shutdown"'*) break ;;
  esac
done
```

## 7. 错误码

| 码 | 含义 |
| --- | --- |
| `ERR_RESERVED_SLOT` | 试图替换/覆盖官方市场或内核保留插槽 |
| `ERR_PERMISSION` | 调用未授权能力 |
| `ERR_TIMEOUT` | 插件握手/调用超时 |
| `ERR_FAULTED` | 插件崩溃或输出非法协议 |
| `ERR_BAD_MANIFEST` | 清单校验失败 |

## 8. 版本规则（用户定）

破坏性变更走大版本跳号；**小更新走 patch +1**（如 `1.2.0 → 1.2.1`），保持合法 semver。注意：Cargo / npm 不接受前导零（如 `1.2.001` 会被 `cargo metadata` 以 `invalid leading zero in patch version number` 拒绝），故小更新不能用补零写法。本轮涉及：terminal 内核 `1.2.0→1.2.1`、moxsh-plugins `1.1.0→1.1.1`、mox-llm-studio `0.1.0→0.1.1`、moxsh-proot `0.10.0→0.10.1`。

## 9. 权威来源

- dsh 理念：https://dsh.hicyou.com/zh/docs/getting-started/introduction （Cordis 可逆副作用、一切皆插件、profile 叠加）
- 插件市场治理：https://dshpluginhub.ai/zh/plugins/w2112515-dsh-plugin-marketplace （静态 catalog、完整性校验、LKG 缓存、只读不回传）
- 本规范为 Moxsh 自有协议，与 dsh/Cordis 不共享代码或签名。
