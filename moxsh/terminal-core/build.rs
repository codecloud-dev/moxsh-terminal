// build.rs —— 把 C++ JNI 桥接与 NEON 汇编经 NDK clang 编译，链入 libmoxshcore.so
// cargo-ndk 已设置好 CC_aarch64_linux_android / AR / 链接标志等环境变量，
// cc crate 会自动采用对应工具链，无需手写路径。
fn main() {
    // 告知 rustc 检查自定义 cfg，消除 unexpected_cfgs 警告
    println!("cargo:rustc-check-cfg=cfg(has_neon_asm)");

    let target = std::env::var("TARGET").unwrap_or_default();
    let is_android = target.contains("android");
    let out_dir = std::path::PathBuf::from(std::env::var("OUT_DIR").expect("OUT_DIR 必须存在"));
    let keep_rs = out_dir.join("jni_keep.rs");

    if !is_android {
        // 本机 cargo test 不编 JNI（无 jni.h），include! 仍需一个有内容的文件。
        std::fs::write(&keep_rs, "// host build: JNI bridge not linked\n").unwrap();
        return;
    }

    // ── 16KB page size 兼容（Google Play 自 2025-11-01 对 targetSdk 35+ 强制）──
    println!("cargo:rustc-cdylib-link-arg=-Wl,-z,max-page-size=16384");
    println!("cargo:rustc-cdylib-link-arg=-Wl,-z,common-page-size=16384");
    println!("cargo:rustc-link-arg=-Wl,-z,max-page-size=16384");
    println!("cargo:rustc-link-arg=-Wl,-z,common-page-size=16384");

    // 重要：JNI 入口不能只放进静态库后指望链接器自动抽取。Rust 侧没有
    // 直接引用这些 Java_* 符号，ld 会以「archive 成员未被引用」或
    // --gc-sections 为由把它们丢掉，APK 里只剩 moxsh_* C-ABI，运行时报
    // UnsatisfiedLinkError。这里把 .o 显式交给链接器，并生成一份 Rust
    // `#[used]` 引用表，强制所有 JNI 入口进入 .dynsym。
    let bridge_objs = cc::Build::new()
        .cpp(true)
        .file("cpp/bridge.cpp")
        .flag("-std=c++17")
        // 不能开 -fvisibility=hidden：JNIEXPORT 在不同 NDK/clang 版本下
        // 对 default visibility 的处理并不一致，hidden 会让符号从 .dynsym 消失。
        .flag("-Wno-unused-command-line-argument")
        .compile_intermediates();
    for obj in &bridge_objs {
        println!("cargo:rustc-link-arg={}", obj.display());
    }

    let bridge_src = std::fs::read_to_string("cpp/bridge.cpp")
        .expect("bridge.cpp 必须可读，否则无法生成 JNI 导出根");
    let mut symbols: Vec<String> = Vec::new();
    for token in bridge_src.split(|c: char| !(c.is_ascii_alphanumeric() || c == '_')) {
        if token.starts_with("Java_com_moxsh_") && !symbols.iter().any(|s| s == token) {
            symbols.push(token.to_string());
        }
    }
    symbols.sort();

    // 双保险：显式把这些名字加入链接器的 undefined 集，确保 linker GC 不会回收
    // bridge.o 中未被 Rust 调用的 Java_* 函数段；--export-dynamic-symbol 再把它们
    // 放回到 .dynsym，JNI 的 RegisterNatives/按名查找才能命中。
    for symbol in &symbols {
        println!("cargo:rustc-link-arg=-Wl,--undefined={symbol}");
        println!("cargo:rustc-link-arg=-Wl,--export-dynamic-symbol={symbol}");
    }

    // rustc 为 cdylib 自动生成的 version script 只导出 Rust `#[no_mangle]`
    // 的 moxsh_* 符号，末尾 `local: *` 会把 C++ JNI 入口全部降为 local，导致
    // APK 能编译但运行时 UnsatisfiedLinkError。这里用自定义 version script
    // 同时放行 moxsh_* 与 Java_com_moxsh_*；该 link-arg 在 rustc 自带脚本之后
    // 传给链接器，作为最终生效的导出白名单。
    let version_script = out_dir.join("jni.version");
    std::fs::write(
        &version_script,
        "{\n  global:\n    moxsh_*;\n    Java_com_moxsh_*;\n  local:\n    *;\n};\n",
    )
    .expect("写入 JNI version script 失败");
    println!(
        "cargo:rustc-link-arg=-Wl,--version-script={}",
        version_script.display()
    );

    // bridge.cpp 使用 std::string / 异常，Android 的 C++ ABI 符号由 NDK libc++
    // 提供。cargo-ndk 默认用 clang 而非 clang++ 链接，不会自动加 libc++，
    // 于是 APK 能装上但 dlopen 阶段因 _ZTISt12length_error 等符号缺失直接崩。
    // 这里静态链接 libc++ / libc++abi，避免额外分发 libc++_shared.so。
    println!("cargo:rustc-link-arg=-lc++_static");
    println!("cargo:rustc-link-arg=-lc++abi");

    let mut code = String::from("// 自动生成：强制保留 C++ JNI 入口，避免 release strip/GC 删除。\n");
    code.push_str("extern \"C\" {\n");
    for (i, symbol) in symbols.iter().enumerate() {
        code.push_str(&format!(
            "    #[link_name = \"{symbol}\"]\n    fn moxsh_jni_keep_{i}();\n"
        ));
    }
    code.push_str("}\n#[used]\nstatic MOXSH_JNI_KEEP: [unsafe extern \"C\" fn(); ");
    code.push_str(&symbols.len().to_string());
    code.push_str("] = [\n");
    for i in 0..symbols.len() {
        code.push_str(&format!("    moxsh_jni_keep_{i},\n"));
    }
    code.push_str("];\n");
    std::fs::write(&keep_rs, code).expect("写入 jni_keep.rs 失败");

    // NEON 汇编热路径：仅在 arm64-android 编译；其余架构由 Rust 回退实现。
    if target == "aarch64-linux-android" {
        cc::Build::new()
            .file("arch/neon.s")
            .flag("-target")
            .flag("aarch64-linux-android")
            .flag("-Wno-unused-command-line-argument")
            .compile("moxsh_neon");
        println!("cargo:rustc-cfg=has_neon_asm");
    }

    println!("cargo:rerun-if-changed=cpp/bridge.cpp");
    println!("cargo:rerun-if-changed=arch/neon.s");
}
