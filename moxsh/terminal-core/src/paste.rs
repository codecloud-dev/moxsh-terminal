//! 括号粘贴（DECSET 2004）写入器套壳。
//!
//! App 侧粘贴时把文本包在 `ESC[200~ ... ESC[201~` 之间，避免 vim/less 把
//! 粘贴内容逐字符当成快捷键。此前这段拼接散落在 Kotlin 调用点，容易出现
//! 「不同入口包裹规则不一致」「粘贴文本自身携带结束序列提前退出括号粘贴」
//! 两类问题。这里把包裹逻辑收敛成 Writer 装饰器：任何 `Write` 套上本类型
//! 即获得括号粘贴语义，内核 C-ABI 也复用它作为唯一实现。

use std::io::{self, Write};

const START: &[u8] = b"\x1b[200~";
const END: &[u8] = b"\x1b[201~";

/// 把一段文本按当前模式包裹为可直接写入 PTY 的字节。
/// 文本中的 ESC 会被剔除——粘贴内容是数据，不允许夹带终端控制序列（含
/// 伪造的 `ESC[201~` 结束标记），否则可借粘贴注入命令。
pub fn wrap_paste(text: &str, enabled: bool) -> Vec<u8> {
    if !enabled {
        return text.as_bytes().to_vec();
    }
    let mut out = Vec::with_capacity(text.len() + START.len() + END.len());
    out.extend_from_slice(START);
    out.extend(sanitize(text.as_bytes()));
    out.extend_from_slice(END);
    out
}

/// 去除可打断括号粘贴的 ESC 字节；不改动其他内容（含 UTF-8 与换行）。
pub fn sanitize(data: &[u8]) -> Vec<u8> {
    data.iter().copied().filter(|&b| b != 0x1b).collect()
}

/// 给任意 `Write` 套上括号粘贴语义的装饰器。
///
/// `enabled=false` 时退化为透明转发；运行中切换开关会先结束当前包裹段，
/// 保证成对出现。调用方在粘贴结束时显式 [`finish`](Self::finish)，
/// `Drop` 会做 best-effort 收尾（错误在 Drop 中无法返回，故不掩盖写入错误）。
pub struct BracketedPasteWriter<W: Write> {
    inner: W,
    enabled: bool,
    started: bool,
}

impl<W: Write> BracketedPasteWriter<W> {
    pub fn new(inner: W, enabled: bool) -> Self {
        Self {
            inner,
            enabled,
            started: false,
        }
    }

    /// 切换模式；若当前有未结束的包裹段，先写入结束标记。
    pub fn set_enabled(&mut self, enabled: bool) -> io::Result<()> {
        if self.enabled != enabled {
            self.close_segment()?;
            self.enabled = enabled;
        }
        Ok(())
    }

    pub fn is_enabled(&self) -> bool {
        self.enabled
    }

    /// 结束当前包裹段（幂等）。
    pub fn finish(&mut self) -> io::Result<()> {
        self.close_segment()
    }

    fn close_segment(&mut self) -> io::Result<()> {
        if self.started {
            self.inner.write_all(END)?;
            self.started = false;
        }
        Ok(())
    }

    pub fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }

    pub fn into_inner(mut self) -> io::Result<W> {
        self.close_segment()?;
        // 类型实现 Drop，不能直接 move 字段；用 ManuallyDrop 抑制 Drop 后按位取出。
        let this = std::mem::ManuallyDrop::new(self);
        Ok(unsafe { std::ptr::read(&this.inner) })
    }
}

impl<W: Write> Write for BracketedPasteWriter<W> {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if !self.enabled {
            return self.inner.write(buf);
        }
        if !self.started {
            self.inner.write_all(START)?;
            self.started = true;
        }
        let clean = sanitize(buf);
        self.inner.write_all(&clean)?;
        // 对调用方报告原始长度（含被剔除的 ESC），满足 Write 契约并让 write_all 推进。
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}

impl<W: Write> Drop for BracketedPasteWriter<W> {
    fn drop(&mut self) {
        let _ = self.close_segment();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn disabled_is_transparent() {
        assert_eq!(wrap_paste("hello", false), b"hello");
    }

    #[test]
    fn enabled_wraps_with_start_end() {
        let out = wrap_paste("hello", true);
        assert_eq!(&out[..START.len()], START);
        assert_eq!(&out[out.len() - END.len()..], END);
        assert_eq!(&out[START.len()..out.len() - END.len()], b"hello");
    }

    #[test]
    fn embedded_escape_cannot_break_out() {
        let out = wrap_paste("a\x1b[201~b", true);
        assert_eq!(
            out.iter().filter(|&&b| b == 0x1b).count(),
            2,
            "只剩包裹自身的两个 ESC"
        );
        let interior = &out[START.len()..out.len() - END.len()];
        assert!(!interior.windows(END.len()).any(|w| w == END));
    }

    #[test]
    fn utf8_passthrough() {
        let out = wrap_paste("中文", true);
        assert_eq!(&out[START.len()..out.len() - END.len()], "中文".as_bytes());
    }

    #[test]
    fn writer_emits_one_pair_across_chunks() {
        let mut w = BracketedPasteWriter::new(Vec::new(), true);
        w.write_all(b"abc").unwrap();
        w.write_all(b"def").unwrap();
        w.finish().unwrap();
        let out = w.into_inner().unwrap();
        assert_eq!(out, wrap_paste("abcdef", true));
    }

    #[test]
    fn writer_finish_is_idempotent() {
        let mut w = BracketedPasteWriter::new(Vec::new(), true);
        w.write_all(b"x").unwrap();
        w.finish().unwrap();
        w.finish().unwrap();
        let out = w.into_inner().unwrap();
        assert_eq!(out.iter().filter(|&&b| b == 0x1b).count(), 2);
    }

    #[test]
    fn writer_toggle_closes_previous_segment() {
        let mut w = BracketedPasteWriter::new(Vec::new(), true);
        w.write_all(b"a").unwrap();
        w.set_enabled(false).unwrap();
        w.write_all(b"b").unwrap();
        w.set_enabled(true).unwrap();
        w.write_all(b"c").unwrap();
        w.finish().unwrap();
        let out = w.into_inner().unwrap();
        assert_eq!(out, [START, b"a", END, b"b", START, b"c", END].concat());
    }
}
