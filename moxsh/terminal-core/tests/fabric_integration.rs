//! MFP v1 集成测试：启动真实的外部子进程插件（Python / Shell），
//! 验证「一切皆插件」的语言无关性、握手/FAULTED/超时、可逆副作用、
//! 替换前任恢复、保留插槽守卫、权限拒绝与审计，以及 C-ABI 端到端链路。

use std::ffi::{CStr, CString};
use std::os::raw::c_char;
use std::path::{Path, PathBuf};
use std::time::Duration;

use moxshcore::fabric::{
    FabricRuntime, JsonValue, ERR_FAULTED, ERR_PERMISSION, ERR_RESERVED_SLOT, ERR_TIMEOUT,
    FABRIC_OK,
};
use moxshcore::{
    moxsh_fabric_create, moxsh_fabric_destroy, moxsh_fabric_disable, moxsh_fabric_enable,
    moxsh_fabric_invoke, moxsh_fabric_list_slots, moxsh_fabric_register_manifest,
};

fn fixture(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("tests")
        .join("fixtures")
        .join(name)
}

#[allow(clippy::too_many_arguments)]
fn manifest(id: &str, runtime: &str, entry: &Path, contributes: &str, permissions: &str) -> String {
    format!(
        r#"{{"schemaVersion":"2.0","id":"{id}","name":"{id}","version":"1.0.0","type":"plugin","runtime":"{runtime}","entry":"{}","permissions":{permissions},"contributes":{contributes}}}"#,
        entry.display()
    )
}

#[test]
fn python_plugin_lifecycle_is_language_agnostic() {
    let mut rt = FabricRuntime::new();
    let m = manifest(
        "py-demo",
        "python3",
        &fixture("python_plugin.py"),
        "[]",
        r#"["network"]"#,
    );
    rt.register_manifest_json(&m).unwrap();
    assert!(!rt.is_enabled("py-demo"));

    rt.enable("py-demo").unwrap();
    assert!(rt.is_enabled("py-demo"));
    let slots = rt.list_slots();
    assert_eq!(slots.as_array().unwrap().len(), 2);
    assert!(slots.to_string().contains("command:py-hello"));
    assert!(slots.to_string().contains("tool:py-echo"));

    assert_eq!(rt.ping("py-demo").unwrap(), JsonValue::string("pong"));
    let params = JsonValue::parse(r#"{"text":"hi"}"#).unwrap();
    assert_eq!(
        rt.invoke("py-demo", "tool/call", Some(params)).unwrap(),
        JsonValue::string("echo:hi")
    );

    let affected = rt.disable("py-demo").unwrap();
    assert_eq!(affected.len(), 2);
    assert!(rt.list_slots().as_array().unwrap().is_empty());
    assert_eq!(rt.undo_depth(), 0);
    assert!(!rt.is_enabled("py-demo"));
}

#[test]
fn shell_plugin_lifecycle_is_language_agnostic() {
    let mut rt = FabricRuntime::new();
    let m = manifest("sh-demo", "sh", &fixture("shell_plugin.sh"), "[]", "[]");
    rt.register_manifest_json(&m).unwrap();
    rt.enable("sh-demo").unwrap();
    assert_eq!(rt.ping("sh-demo").unwrap(), JsonValue::string("pong"));
    assert!(rt.list_slots().to_string().contains("command:sh-hello"));
    rt.disable("sh-demo").unwrap();
    assert!(rt.list_slots().as_array().unwrap().is_empty());
}

#[test]
fn replace_and_undo_restore_previous_owner() {
    let mut rt = FabricRuntime::new();
    let a = manifest(
        "A",
        "python3",
        &fixture("manifest_plugin.py"),
        r#"[{"type":"command","name":"shared","title":"A"}]"#,
        "[]",
    );
    let b = manifest(
        "B",
        "python3",
        &fixture("manifest_plugin.py"),
        r#"[{"type":"command","name":"shared","title":"B","replace":true}]"#,
        "[]",
    );
    rt.register_manifest_json(&a).unwrap();
    rt.register_manifest_json(&b).unwrap();

    rt.enable("A").unwrap();
    let slot = rt.slot("command:shared").unwrap();
    assert_eq!(slot.owner, "A");
    assert_eq!(slot.contribution.title.as_deref(), Some("A"));

    // 后加载的 B 替换 A。
    rt.enable("B").unwrap();
    let slot = rt.slot("command:shared").unwrap();
    assert_eq!(slot.owner, "B");
    assert_eq!(slot.contribution.title.as_deref(), Some("B"));

    // 逆序撤销 B → 恢复被替换的前任 A（不依赖插件自己清理）。
    let affected = rt.disable("B").unwrap();
    assert_eq!(affected, vec!["command:shared".to_string()]);
    let restored = rt.slot("command:shared").unwrap();
    assert_eq!(restored.owner, "A");
    assert_eq!(restored.contribution.title.as_deref(), Some("A"));
    assert!(!rt.is_enabled("B"));
    assert!(rt.is_enabled("A"));

    // 再禁用 A → 插槽彻底删除，撤销栈清空。
    rt.disable("A").unwrap();
    assert!(rt.slot("command:shared").is_none());
    assert_eq!(rt.undo_depth(), 0);
}

#[test]
fn plugin_crash_triggers_undo_without_plugin_cleanup() {
    let mut rt = FabricRuntime::new();
    let m = manifest(
        "crashy",
        "python3",
        &fixture("manifest_plugin.py"),
        r#"[{"type":"theme","name":"dark"}]"#,
        "[]",
    );
    rt.register_manifest_json(&m).unwrap();
    rt.enable("crashy").unwrap();
    assert!(rt.slot("theme:dark").is_some());

    let err = rt.invoke("crashy", "crash", None).unwrap_err();
    assert_eq!(err.code, ERR_FAULTED);
    assert!(
        rt.slot("theme:dark").is_none(),
        "崩溃后宿主必须逆序撤销贡献，不能等插件清理"
    );
    assert!(!rt.is_enabled("crashy"));
    assert!(rt.is_faulted("crashy"));
}

#[test]
fn handshake_timeout_is_faulted_and_registers_nothing() {
    let mut rt = FabricRuntime::new();
    rt.set_handshake_timeout(Duration::from_millis(200));
    // sleep 进程不读 stdin、不响应 initialize → 握手超时。
    let m = manifest("hang", "sleep", Path::new("30"), "[]", "[]");
    rt.register_manifest_json(&m).unwrap();
    let err = rt.enable("hang").unwrap_err();
    assert_eq!(err.code, ERR_TIMEOUT);
    assert!(rt.is_faulted("hang"), "握手超时必须标记 FAULTED");
    assert!(!rt.is_enabled("hang"));
    assert!(rt.list_slots().as_array().unwrap().is_empty());
    assert_eq!(rt.undo_depth(), 0);
}

#[test]
fn oversized_line_marks_faulted_and_registers_nothing() {
    let mut rt = FabricRuntime::new();
    rt.set_handshake_timeout(Duration::from_secs(3));
    let m = manifest(
        "badline",
        "python3",
        &fixture("badline_plugin.py"),
        r#"[{"type":"command","name":"bad"}]"#,
        "[]",
    );
    rt.register_manifest_json(&m).unwrap();
    let err = rt.enable("badline").unwrap_err();
    assert_eq!(err.code, ERR_FAULTED);
    assert!(rt.is_faulted("badline"), "非法协议行必须标记 FAULTED");
    assert!(rt.list_slots().as_array().unwrap().is_empty());
    assert_eq!(rt.undo_depth(), 0);
}

#[test]
fn permission_denied_is_returned_to_plugin_and_audited() {
    let mut rt = FabricRuntime::new();
    let m = manifest(
        "perm",
        "python3",
        &fixture("python_plugin.py"),
        "[]",
        r#"["network"]"#, // 未授予 run_command
    );
    rt.register_manifest_json(&m).unwrap();
    rt.enable("perm").unwrap();
    rt.clear_audit();

    assert_eq!(
        rt.invoke("perm", "probe/permission", None).unwrap(),
        JsonValue::string("probe-sent")
    );
    // 给读线程一点时间处理插件主动发起的未授权调用。
    std::thread::sleep(Duration::from_millis(100));
    // 直接核对插件实际收到的 JSON-RPC 错误码。
    assert_eq!(
        rt.invoke("perm", "last-error", None).unwrap(),
        JsonValue::string(ERR_PERMISSION)
    );

    let log = rt.audit_log();
    let denied: Vec<_> = log
        .iter()
        .filter(|e| e.method == "run_command" && !e.granted)
        .collect();
    assert_eq!(denied.len(), 1, "审计应记录一次拒绝：{log:?}");
    assert_eq!(denied[0].plugin, "perm");
    assert!(denied[0].reason.contains("run_command"));
    rt.disable("perm").unwrap();
}

#[test]
fn reserved_slots_cannot_be_registered_or_disabled() {
    let mut rt = FabricRuntime::new();
    let official = manifest(
        "market.official",
        "python3",
        &fixture("python_plugin.py"),
        "[]",
        "[]",
    );
    assert_eq!(
        rt.register_manifest_json(&official).unwrap_err().code,
        ERR_RESERVED_SLOT
    );
    let replace_official = manifest(
        "third-party",
        "python3",
        &fixture("python_plugin.py"),
        r#"[{"type":"renderer","name":"gpu","replace":"market.official"}]"#,
        "[]",
    );
    assert_eq!(
        rt.register_manifest_json(&replace_official)
            .unwrap_err()
            .code,
        ERR_RESERVED_SLOT
    );
    assert_eq!(
        rt.disable("market.official").unwrap_err().code,
        ERR_RESERVED_SLOT
    );
}

#[test]
fn cabi_end_to_end_with_real_plugin() {
    let m = manifest("cabi", "python3", &fixture("python_plugin.py"), "[]", "[]");
    unsafe {
        let rt = moxsh_fabric_create();
        assert!(!rt.is_null());
        let cmanifest = CString::new(m).unwrap();
        assert_eq!(
            moxsh_fabric_register_manifest(rt, cmanifest.as_ptr()),
            FABRIC_OK
        );
        let id = CString::new("cabi").unwrap();
        assert_eq!(moxsh_fabric_enable(rt, id.as_ptr()), FABRIC_OK);

        let method = CString::new("ping").unwrap();
        let mut buf = vec![0u8; 4096];
        let n = moxsh_fabric_invoke(
            rt,
            id.as_ptr(),
            method.as_ptr(),
            std::ptr::null(),
            buf.as_mut_ptr() as *mut c_char,
            buf.len(),
        );
        assert!(n > 1, "ping 结果应写入缓冲");
        let text = CStr::from_ptr(buf.as_ptr() as *const c_char)
            .to_str()
            .unwrap();
        assert_eq!(JsonValue::parse(text).unwrap(), JsonValue::string("pong"));

        let need = moxsh_fabric_list_slots(rt, std::ptr::null_mut(), 0);
        assert!(need > 2, "list_slots 探测应返回大于 2 的长度");
        assert_eq!(moxsh_fabric_disable(rt, id.as_ptr()), FABRIC_OK);
        moxsh_fabric_destroy(rt);
    }
}
