#!/usr/bin/env python3
"""MFP v1 外部插件（Python）：证明任何语言进程都能当插件。

只读 stdin / 写 stdout 的 NDJSON，不依赖宿主 SDK。
演示 initialize 握手（返回 contributes）、ping、tool/call，
以及插件主动调用宿主能力（probe/permission 用于验证权限拒绝 + 审计）。
"""

import json
import sys


def send(obj):
    sys.stdout.write(json.dumps(obj, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def reply(msg, result):
    send({"jsonrpc": "2.0", "id": msg.get("id"), "result": result})


# 记录插件主动调用宿主能力后收到的错误码（用于集成测试验证 ERR_PERMISSION 确实回传）。
last_error_code = None

for raw in sys.stdin:
    raw = raw.strip()
    if not raw:
        continue
    try:
        msg = json.loads(raw)
    except (ValueError, TypeError):
        continue
    if not isinstance(msg, dict):
        continue

    if "error" in msg:
        if msg.get("id") == 9001:
            last_error_code = (msg["error"] or {}).get("code")
        continue

    method = msg.get("method")
    if method == "initialize":
        reply(msg, {
            "name": "python-demo",
            "version": "1.0.0",
            "contributes": [
                {"type": "command", "name": "py-hello", "title": "Python Hello"},
                {
                    "type": "tool",
                    "name": "py-echo",
                    "schema": {
                        "type": "object",
                        "properties": {"text": {"type": "string"}},
                    },
                },
            ],
        })
    elif method == "ping":
        reply(msg, "pong")
    elif method == "tool/call":
        params = msg.get("params") or {}
        text = params.get("text", "") if isinstance(params, dict) else ""
        reply(msg, "echo:" + str(text))
    elif method == "probe/permission":
        # 插件主动调用宿主的 run_command（manifest 未授予）→ 宿主应回 ERR_PERMISSION。
        send({
            "jsonrpc": "2.0",
            "id": 9001,
            "method": "run_command",
            "params": {"cmd": "echo hi"},
        })
        reply(msg, "probe-sent")
    elif method == "last-error":
        reply(msg, last_error_code or "none")
    elif method == "enabled":
        pass
    elif method in ("disabled", "shutdown"):
        break
