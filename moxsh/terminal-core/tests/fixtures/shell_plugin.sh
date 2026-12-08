#!/bin/sh
# MFP v1 极简外部插件（POSIX sh）：只依赖 stdin/stdout + 文本 JSON。
# 证明「一个 shell 脚本 + 一个 plugin.json」即可当插件，无需编译进宿主。
# 响应 id 从宿主请求里提取，避免写死序号。

while IFS= read -r line; do
  case "$line" in
    *'"method":"initialize"'*)
      id=$(printf '%s' "$line" | sed -n 's/.*"id":\([0-9][0-9]*\).*/\1/p')
      [ -z "$id" ] && id=1
      printf '{"jsonrpc":"2.0","id":%s,"result":{"name":"sh-demo","version":"1.0.0","contributes":[{"type":"command","name":"sh-hello","title":"Shell Hello"}]}}\n' "$id"
      ;;
    *'"method":"ping"'*)
      id=$(printf '%s' "$line" | sed -n 's/.*"id":\([0-9][0-9]*\).*/\1/p')
      [ -z "$id" ] && id=1
      printf '{"jsonrpc":"2.0","id":%s,"result":"pong"}\n' "$id"
      ;;
    *'"method":"shutdown"'*|*'"method":"disabled"'*)
      break
      ;;
  esac
done
