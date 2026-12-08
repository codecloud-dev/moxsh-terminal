#!/usr/bin/env python3
"""MFP v1 外部插件（Python，manifest 驱动）。

initialize 不返回 contributes（合法：宿主回退到 manifest.contributes），
便于集成测试精确控制 replace 关系与前任恢复内容。
额外支持 `crash` 方法：直接退出，用于验证宿主在插件崩溃时逆序撤销贡献。
"""

import json
import sys


def send(obj):
    sys.stdout.write(json.dumps(obj, ensure_ascii=False) + "\n")
    sys.stdout.flush()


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

    method = msg.get("method")
    if method == "initialize":
        send({
            "jsonrpc": "2.0",
            "id": msg.get("id"),
            "result": {"name": "manifest-demo", "version": "1.0.0"},
        })
    elif method == "ping":
        send({"jsonrpc": "2.0", "id": msg.get("id"), "result": "pong"})
    elif method == "crash":
        # 模拟崩溃：不回响应，直接退出 → 宿主读线程遇 EOF 标记 FAULTED。
        break
    elif method in ("disabled", "shutdown"):
        break
