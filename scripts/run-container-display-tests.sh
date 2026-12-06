#!/usr/bin/env bash
# 编译并运行「容器画面显示」配置类的 JVM 自测（零测试框架、零 Android SDK）。
# 复用 run-plugin-policy-tests.sh 的机制：Gradle 内置 Kotlin 编译器 + stdlib。
set -uo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SRC="$REPO_ROOT/moxsh/plugins/plugin-distro/src/main/java/com/moxsh/plugin/distro/ContainerDisplayConfig.kt"
TEST="$REPO_ROOT/moxsh/scripts/ContainerDisplayConfigTest.kt"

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

INFO=$(find_jars) || { echo "✗ 找不到 Kotlin 编译器 jar" >&2; exit 2; }
COMPILER=${INFO%%|*}; REST=${INFO#*|}; STDLIB=${REST%%|*}; LIBDIR=${REST##*|}
CP=$(ls -1 "$LIBDIR"/*.jar 2>/dev/null | paste -sd: -)
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

echo "=== 编译容器画面配置 + 测试 ==="
"$JAVA_BIN" -cp "$CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect -classpath "$STDLIB" \
    "$SRC" "$TEST" -d "$OUT" || { echo "✗ 编译失败" >&2; exit 1; }

echo "=== 运行 ContainerDisplayConfigTestKt ==="
"$JAVA_BIN" -cp "$OUT:$STDLIB" com.moxsh.plugin.distro.ContainerDisplayConfigTestKt
