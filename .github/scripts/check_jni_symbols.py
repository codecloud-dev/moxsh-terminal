#!/usr/bin/env python3
"""JNI 符号完整性守卫（针对 Issue #121/#122「所有设备点+必崩」）。

旧版 1.1.0 (versionCode 67) 的 libmoxshcore.so 只导出 C API (moxsh_*)，
缺少 Java_com_moxsh_core_TerminalCore_nativeOpenPty 等 JNI 入口，
导致点 + 创建 PTY 时抛 UnsatisfiedLinkError 必崩。

本脚本从 Kotlin 源码自动推导所有 external fun 的完整 JNI 符号名，
逐一校验 arm64-v8a / x86_64 的 libmoxshcore.so 与最终 APK 内嵌 SO，
确保任何 ABI、任何构建产物都不会再出现「符号丢了仍能发出去」的情况。

用法：
  python3 .github/scripts/check_jni_symbols.py moxsh
  python3 .github/scripts/check_jni_symbols.py moxsh --apk path/to/app-release.apk
"""
from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

REQUIRED_ABIS = ("arm64-v8a", "x86_64")
SO_NAME = "libmoxshcore.so"

PKG_RE = re.compile(r"^\s*package\s+([A-Za-z0-9_.]+)", re.M)
CLASS_RE = re.compile(
    r"^\s*(?:(?:internal|public|private|protected|final|open|abstract|data|sealed|value)\s+)*"
    r"(?:class|object)\s+([A-Za-z0-9_]+)",
    re.M,
)
EXT_RE = re.compile(r"^\s*(?:private|public|internal|protected)?\s*external\s+fun\s+([A-Za-z0-9_]+)", re.M)


def jni_escape(name: str) -> str:
    """JNI 名字修饰：下划线 _ → _1，点 . → _，分号 ; → _2。"""
    return name.replace("_", "_1").replace(".", "_").replace(";", "_2")


def expected_symbols(root: Path) -> list[str]:
    syms: set[str] = set()
    for kt in sorted(root.rglob("*.kt")):
        text = kt.read_text(encoding="utf-8", errors="replace")
        pm = PKG_RE.search(text)
        if not pm:
            continue
        pkg = pm.group(1)
        # 逐行跟踪最近的类声明（Kotlin 文件可能含多个类、顶层 external fun 忽略）
        current_class: str | None = None
        for line in text.splitlines():
            cm = CLASS_RE.match(line)
            if cm:
                current_class = cm.group(1)
            em = EXT_RE.match(line)
            if em and current_class:
                syms.add(f"Java_{jni_escape(pkg + '.' + current_class)}_{jni_escape(em.group(1))}")
    return sorted(syms)


def defined_symbols(so_path: Path, nm_bin: str) -> set[str]:
    out = subprocess.check_output([nm_bin, "-D", "--defined-only", str(so_path)], text=True, errors="replace")
    return {line.split()[-1] for line in out.splitlines() if len(line.split()) >= 3}


def check_so(so_path: Path, expected: list[str], nm_bin: str, label: str, errors: list[str]) -> None:
    if not so_path.is_file():
        errors.append(f"[{label}] 缺少 {so_path}")
        return
    have = defined_symbols(so_path, nm_bin)
    missing = [s for s in expected if s not in have]
    if missing:
        errors.append(f"[{label}] {so_path.name} 缺失 {len(missing)} 个 JNI 符号：\n  " + "\n  ".join(missing))
    else:
        print(f"  OK {label}: {len(expected)} 个 JNI 符号全部导出（{so_path.stat().st_size} bytes）")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("root", nargs="?", default="moxsh", help="Android 工程根目录")
    ap.add_argument("--apk", help="同时校验最终 APK 内嵌的 libmoxshcore.so")
    ap.add_argument("--jni-libs", help="jniLibs 目录（默认 <root>/terminal-core/src/main/jniLibs）")
    ap.add_argument("--no-jni-libs", action="store_true",
                    help="编译前使用：jniLibs/**/*.so 被 .gitignore 忽略，CI 检出时不存在；改校验 build.rs 的 JNI 导出配置")
    args = ap.parse_args()

    root = Path(args.root)
    jni_libs = Path(args.jni_libs) if args.jni_libs else root / "terminal-core" / "src" / "main" / "jniLibs"
    expected = expected_symbols(root)
    if not expected:
        print("::error::未从 Kotlin 源码解析到任何 external fun，校验失效")
        return 1
    print(f"从 Kotlin 源码解析到 {len(expected)} 个 JNI 符号，目标 ABI: {', '.join(REQUIRED_ABIS)}")

    nm_bin = shutil.which("llvm-nm") or shutil.which("nm")
    if not nm_bin:
        print("::error::未找到 nm / llvm-nm")
        return 1

    errors: list[str] = []
    if args.no_jni_libs:
        # CI 编译前：仓库不提交 .so（由 cargo-ndk 构建生成），
        # 因此守卫构建链是否强制导出 JNI 符号，防止构建阶段重新丢符号。
        build_rs = root / "terminal-core" / "build.rs"
        try:
            src = build_rs.read_text(encoding="utf-8")
        except OSError:
            errors.append(f"[build.rs] 缺少 {build_rs}")
            src = ""
        for needle in ("--export-dynamic-symbol", "jni.version", "Java_com_moxsh_"):
            if needle not in src:
                errors.append(f"[build.rs] 缺少 JNI 导出配置 {needle!r}，可能导致 Java_* 符号丢失")
        if not errors:
            print(f"  OK build.rs: JNI 导出配置齐全（version script + --export-dynamic-symbol）")
    else:
        for abi in REQUIRED_ABIS:
            check_so(jni_libs / abi / SO_NAME, expected, nm_bin, f"jniLibs/{abi}", errors)

    if args.apk:
        apk = Path(args.apk)
        if not apk.is_file():
            errors.append(f"[APK] 不存在 {apk}")
        else:
            with zipfile.ZipFile(apk) as zf:
                names = set(zf.namelist())
                for abi in REQUIRED_ABIS:
                    entry = f"lib/{abi}/{SO_NAME}"
                    if entry not in names:
                        errors.append(f"[APK] 缺少 {entry}（ABI 库被过滤或未打包）")
                        continue
                    with tempfile.TemporaryDirectory() as td:
                        tmp = Path(td) / SO_NAME
                        tmp.write_bytes(zf.read(entry))
                        check_so(tmp, expected, nm_bin, f"APK/{abi}", errors)

    if errors:
        print("\n::error::JNI 符号守卫失败：")
        for e in errors:
            print(" -", e)
        return 1
    print("JNI 符号守卫通过：不会重现 #121/#122 的 UnsatisfiedLinkError")
    return 0


if __name__ == "__main__":
    sys.exit(main())
