//! 终端内核身份与能力清单（自研 clean-room 声明）。
//!
//! 终端渲染内核（VT 解析 / 屏幕 / 回滚 / 渲染 / PTY）全部在本 crate 内实现，
//! 不链接、不衍生 Termux 的 `terminal-emulator` 源码；Termux 只在两处出现：
//!   1) 运行环境 bootstrap ZIP（用户态 rootfs，磁盘契约兼容，非终端内核）；
//!   2) 插件 Intent 兼容契约（自有实现，共享协议不共享代码）。
//! 本模块把"内核是什么、实现了什么"收敛成单一事实源，供 JNI 侧核对与展示。
//!
//! 能力清单是静态数据，不含任何内部地址、部署结构或运营信息。

/// 内核实现标识。JNI 侧可断言此值为 `moxsh-clean-room`，防止误把兼容层当内核。
pub const IMPLEMENTATION: &str = "moxsh-clean-room";
/// 内核版本号（与 Cargo.toml package.version 语义一致）。
pub const KERNEL_VERSION: &str = "1.2.0";

/// 终端仿真能力项。每一项都是本 crate 内真实实现的能力，不是计划项。
pub const CAPABILITIES: &[&str] = &[
    "vt100-ansi-xterm", // parser.rs：CSI / OSC / DECSET / DECRST 状态机
    "alt-screen",       // screen.rs：主/备用缓冲区
    "scrollback-ring",  // ring.rs：有界回滚
    "256-color",        // renderer.rs：6x6x6 色立方 + 灰阶
    "wide-char",        // screen.rs：CJK 宽字符占位
    "osc7-cwd",         // 终端当前目录上报
    "osc52-clipboard",  // 剪贴板写入
    "osc8-hyperlink",   // 超链接
    "pty-session",      // pty.rs：伪终端会话
    "cast-replay",      // cast.rs：asciinema v2 离线回放
    "c-abi",            // lib.rs：C-ABI 句柄边界
];

/// 自研内核身份描述（供 JNI 展示 / 诊断，纯静态文本）。
pub fn identity() -> String {
    format!(
        "moxsh-kernel {} ({}) · {} capabilities · clean-room (no termux terminal-emulator code)",
        KERNEL_VERSION,
        IMPLEMENTATION,
        CAPABILITIES.len()
    )
}

/// 某能力是否已实现（按精确名匹配）。
pub fn has_capability(name: &str) -> bool {
    CAPABILITIES.iter().any(|c| *c == name)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn implementation_is_clean_room() {
        assert_eq!(IMPLEMENTATION, "moxsh-clean-room");
    }

    #[test]
    fn identity_declares_no_termux_terminal_code() {
        let s = identity();
        assert!(s.contains(KERNEL_VERSION), "identity 应含版本号: {s}");
        assert!(s.contains("clean-room"), "identity 应声明 clean-room: {s}");
        assert!(
            s.contains("no termux terminal-emulator code"),
            "应明确不衍生 Termux 终端代码: {s}"
        );
    }

    #[test]
    fn capability_list_has_no_duplicates() {
        let mut seen = std::collections::BTreeSet::new();
        for c in CAPABILITIES {
            assert!(seen.insert(*c), "能力项重复: {c}");
        }
    }

    #[test]
    fn core_capabilities_are_declared() {
        for c in [
            "vt100-ansi-xterm",
            "alt-screen",
            "scrollback-ring",
            "pty-session",
            "cast-replay",
        ] {
            assert!(has_capability(c), "缺少核心能力: {c}");
        }
        assert!(
            !has_capability("not-implemented"),
            "未知能力不得误报为已实现"
        );
    }
}
