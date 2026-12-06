#!/usr/bin/env bash
# 编译并运行 M7 P0/P1/P2 核心逻辑的 JVM 自测（零框架、零 Android SDK）。
#
# 与 run-plugin-policy-tests.sh 同思路：用 Gradle 内置的 Kotlin 编译器
# （K2JVMCompiler embeddable）+ kotlin-stdlib 直接把纯 Kotlin 核心类与测试
# 编成 class，再 java 运行。这样不依赖 NDK / assemble，离线可重复。
#
# 用法：bash scripts/run-core-logic-tests.sh
#   可用环境变量覆盖：KOTLIN_HOME、JAVA_HOME。
set -uo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SRC="$REPO_ROOT/moxsh/shared/src/main/java/com/moxsh/shared/core"
TEST="$REPO_ROOT/moxsh/shared/src/test/java/com/moxsh/shared/core/CoreLogicTest.kt"

find_jars() {
    local base
    for base in "${KOTLIN_HOME:-}" \
        "$HOME/.sdkman/candidates/gradle/current/lib" \
        /root/.sdkman/candidates/gradle/current/lib \
        "$HOME/.gradle"; do
        [ -n "$base" ] && [ -d "$base" ] || continue
        local compiler stdlib
        compiler=$(ls -1 "$base"/kotlin-compiler-embeddable-*.jar 2>/dev/null | head -1)
        stdlib=$(ls -1 "$base"/kotlin-stdlib-*.jar 2>/dev/null | head -1)
        if [ -z "$compiler" ] || [ -z "$stdlib" ]; then
            compiler=$(find "$base" -name 'kotlin-compiler-embeddable-*.jar' 2>/dev/null | head -1)
            stdlib=$(find "$base" -name 'kotlin-stdlib-*.jar' 2>/dev/null | head -1)
        fi
        if [ -n "$compiler" ] && [ -n "$stdlib" ]; then
            echo "$compiler|$stdlib|$(dirname "$compiler")"
            return 0
        fi
    done
    return 1
}

INFO=$(find_jars) || {
    echo "✗ 找不到 kotlin-compiler-embeddable / kotlin-stdlib jar。" >&2
    echo "  请设置 KOTLIN_HOME 指向含这两个 jar 的目录（如 Gradle 的 lib/）。" >&2
    exit 2
}
COMPILER=${INFO%%|*}; REST=${INFO#*|}; STDLIB=${REST%%|*}; LIBDIR=${REST##*|}
CP=$(ls -1 "$LIBDIR"/*.jar 2>/dev/null | paste -sd: -)
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

echo "=== 编译 P0/P1/P2 核心类 + 测试（K2JVMCompiler）==="
"$JAVA_BIN" -cp "$CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect -classpath "$STDLIB" \
    "$SRC" "$TEST" -d "$OUT" || { echo "✗ 编译失败" >&2; exit 1; }

echo "=== 运行 com.moxsh.shared.core.CoreLogicTestKt ==="
"$JAVA_BIN" -cp "$OUT:$STDLIB" com.moxsh.shared.core.CoreLogicTestKt
