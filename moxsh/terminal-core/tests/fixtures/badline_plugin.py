#!/usr/bin/env python3
"""MFP v1 反例插件：initialize 时输出超过 1MiB 的单行。

协议 §1：单行上限 1 MiB，超限宿主杀进程并标记 FAULTED。
"""

import sys

for raw in sys.stdin:
    if '"method":"initialize"' in raw:
        sys.stdout.write("x" * (1024 * 1024 + 16) + "\n")
        sys.stdout.flush()
