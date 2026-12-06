// moxsh C++ JNI 桥接层（D9：C/C++ 仅做与 Android 的桥接，最小存在）。
// 本文件只把 JVM 类型翻译成 Rust 的 C-ABI（moxsh_*），不承载任何业务逻辑。
#include <jni.h>
#include <cstdint>
#include <string>
#include <vector>

extern "C" {
    void* moxsh_open_pty(const char* cmd, int cols, int rows);
    long  moxsh_pump(void* sess, uint8_t* buf, size_t len);
    long  moxsh_write(void* sess, const uint8_t* buf, size_t len);
    int   moxsh_resize(void* sess, int cols, int rows);
    void  moxsh_close(void* sess);
    int   moxsh_session_exit_status(void* sess);
    int   moxsh_screen_rows(void* sess);
    int   moxsh_screen_cols(void* sess);
    int   moxsh_total_rows(void* sess);
    int   moxsh_copy_cells(void* sess, int start_row, int count, uint8_t* buf, size_t buflen);
    int   moxsh_input_modes(void* sess);
    int   moxsh_cwd(void* sess, char* out, size_t cap);
    int   moxsh_clipboard_take(void* sess, char* out, size_t cap);
    int   moxsh_hyperlink_at(void* sess, int abs_row, int col, char* out, size_t cap);
    int   moxsh_take_mouse_event(void* sess, int* kind, int* button, int* modifiers,
                                 int* col, int* row);
    int   moxsh_shell_mark_count(void* sess);
    int   moxsh_shell_mark_at(void* sess, int index, int* kind, int* exit_code,
                              int* row, int* col);
    int   moxsh_paste_wrap(const char* text, int enabled, char* out, size_t cap);
    int   moxsh_mox_open(const char* path, void** out_handle);
    int   moxsh_mox_verify(void* handle, const char* secret);
    int   moxsh_mox_verify_ed25519(void* handle, const char* public_key_hex);
    int   moxsh_mox_extract(void* handle, const char* out_dir);
    int   moxsh_mox_list(void* handle, char* out, size_t cap);
    int   moxsh_mox_manifest(void* handle, char* out, size_t cap);
    void  moxsh_mox_close(void* handle);
    int   moxsh_cast_start(void* sess, const char* path);
    int   moxsh_cast_stop(void* sess);
    int   moxsh_cast_recording(void* sess);
    int   moxsh_inject_output(void* sess, const uint8_t* buf, size_t len);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_moxsh_core_TerminalCore_nativeOpenPty(JNIEnv* env, jobject,
                                                jstring cmd, jint cols, jint rows) {
    const char* c = env->GetStringUTFChars(cmd, nullptr);
    void* s = moxsh_open_pty(c, cols, rows);
    env->ReleaseStringUTFChars(cmd, c);
    return reinterpret_cast<jlong>(s);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativePump(JNIEnv* env, jobject,
                                            jlong sess, jbyteArray buf) {
    auto* s = reinterpret_cast<void*>(sess);
    jsize len = env->GetArrayLength(buf);
    jbyte* p = env->GetByteArrayElements(buf, nullptr);
    long n = moxsh_pump(s, reinterpret_cast<uint8_t*>(p), static_cast<size_t>(len));
    env->ReleaseByteArrayElements(buf, p, JNI_ABORT);
    return static_cast<jint>(n);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeWrite(JNIEnv* env, jobject,
                                             jlong sess, jbyteArray buf) {
    auto* s = reinterpret_cast<void*>(sess);
    jsize len = env->GetArrayLength(buf);
    jbyte* p = env->GetByteArrayElements(buf, nullptr);
    long n = moxsh_write(s, reinterpret_cast<uint8_t*>(p), static_cast<size_t>(len));
    env->ReleaseByteArrayElements(buf, p, JNI_ABORT);
    return static_cast<jint>(n);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeResize(JNIEnv*, jobject,
                                              jlong sess, jint cols, jint rows) {
    return moxsh_resize(reinterpret_cast<void*>(sess), cols, rows);
}

extern "C" JNIEXPORT void JNICALL
Java_com_moxsh_core_TerminalCore_nativeClose(JNIEnv*, jobject, jlong sess) {
    moxsh_close(reinterpret_cast<void*>(sess));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeSessionExitStatus(JNIEnv*, jobject, jlong sess) {
    return moxsh_session_exit_status(reinterpret_cast<void*>(sess));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeScreenRows(JNIEnv*, jobject, jlong sess) {
    return moxsh_screen_rows(reinterpret_cast<void*>(sess));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeScreenCols(JNIEnv*, jobject, jlong sess) {
    return moxsh_screen_cols(reinterpret_cast<void*>(sess));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeTotalRows(JNIEnv*, jobject, jlong sess) {
    return moxsh_total_rows(reinterpret_cast<void*>(sess));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeCopyCells(JNIEnv* env, jobject,
                                                 jlong sess, jint startRow,
                                                 jint count, jbyteArray buf) {
    auto* s = reinterpret_cast<void*>(sess);
    jsize len = env->GetArrayLength(buf);
    jbyte* p = env->GetByteArrayElements(buf, nullptr);
    int n = moxsh_copy_cells(s, startRow, count, reinterpret_cast<uint8_t*>(p),
                             static_cast<size_t>(len));
    env->ReleaseByteArrayElements(buf, p, 0); // 提交写入的数据
    return n;
}

// 输入模式位掩码（bit0 鼠标 / bit1 SGR / bit2 urxvt / bit3 括号粘贴 / bit4 备用屏）。
extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeInputModes(JNIEnv*, jobject, jlong sess) {
    return moxsh_input_modes(reinterpret_cast<void*>(sess));
}

// 字符串类 getter 共用：写入 UTF-8 + NUL 到 jbyteArray，返回所需字节数（含 NUL）。
static jint write_string_getter(JNIEnv* env, jbyteArray buf,
                                int (*getter)(void*, char*, size_t), void* sess) {
    jsize cap = env->GetArrayLength(buf);
    jbyte* p = env->GetByteArrayElements(buf, nullptr);
    int n = getter(sess, reinterpret_cast<char*>(p), static_cast<size_t>(cap));
    env->ReleaseByteArrayElements(buf, p, 0);
    return n;
}

// OSC 7 CWD。
extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeCwd(JNIEnv* env, jobject, jlong sess, jbyteArray buf) {
    return write_string_getter(env, buf, moxsh_cwd, reinterpret_cast<void*>(sess));
}

// OSC 52 剪贴板（取后清空）。
extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeClipboardTake(JNIEnv* env, jobject, jlong sess, jbyteArray buf) {
    return write_string_getter(env, buf, moxsh_clipboard_take, reinterpret_cast<void*>(sess));
}

// OSC 8 超链接命中（绝对行 + 0 基列），命中写 URI 到 jbyteArray。
extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeHyperlinkAt(JNIEnv* env, jobject,
                                                   jlong sess, jint absRow, jint col,
                                                   jbyteArray buf) {
    jsize cap = env->GetArrayLength(buf);
    jbyte* p = env->GetByteArrayElements(buf, nullptr);
    int n = moxsh_hyperlink_at(reinterpret_cast<void*>(sess), absRow, col,
                               reinterpret_cast<char*>(p), static_cast<size_t>(cap));
    env->ReleaseByteArrayElements(buf, p, 0);
    return n;
}

// SGR 1006 鼠标事件：内核解码入队，App 侧取走（返回 5 个 int；无事件返回 null）。
extern "C" JNIEXPORT jintArray JNICALL
Java_com_moxsh_core_TerminalCore_nativeTakeMouseEvent(JNIEnv* env, jobject, jlong sess) {
    int kind = 0, button = 0, modifiers = 0, col = 0, row = 0;
    if (moxsh_take_mouse_event(reinterpret_cast<void*>(sess), &kind, &button,
                               &modifiers, &col, &row) == 0) {
        return nullptr;
    }
    jintArray out = env->NewIntArray(5);
    if (out == nullptr) return nullptr;
    jint values[5] = {kind, button, modifiers, col, row};
    env->SetIntArrayRegion(out, 0, 5, values);
    return out;
}

// OSC 133 shell 集成标记。
extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeShellMarkCount(JNIEnv*, jobject, jlong sess) {
    return moxsh_shell_mark_count(reinterpret_cast<void*>(sess));
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_moxsh_core_TerminalCore_nativeShellMarkAt(JNIEnv* env, jobject,
                                                   jlong sess, jint index) {
    int kind = 0, exit_code = 0, row = 0, col = 0;
    if (moxsh_shell_mark_at(reinterpret_cast<void*>(sess), index, &kind,
                            &exit_code, &row, &col) == 0) {
        return nullptr;
    }
    jintArray out = env->NewIntArray(4);
    if (out == nullptr) return nullptr;
    jint values[4] = {kind, exit_code, row, col};
    env->SetIntArrayRegion(out, 0, 4, values);
    return out;
}

// 括号粘贴包裹：写入 jbyteArray，返回所需字节数（含 NUL）。
extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativePasteWrap(JNIEnv* env, jobject,
                                                 jstring text, jboolean enabled,
                                                 jbyteArray buf) {
    const char* s = env->GetStringUTFChars(text, nullptr);
    jsize cap = env->GetArrayLength(buf);
    jbyte* p = env->GetByteArrayElements(buf, nullptr);
    int n = moxsh_paste_wrap(s, enabled ? 1 : 0, reinterpret_cast<char*>(p),
                             static_cast<size_t>(cap));
    env->ReleaseByteArrayElements(buf, p, 0);
    env->ReleaseStringUTFChars(text, s);
    return n;
}

// asciinema v2 录制 / 回放注入。
extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeCastStart(JNIEnv* env, jobject, jlong sess, jstring path) {
    const char* p = env->GetStringUTFChars(path, nullptr);
    int n = moxsh_cast_start(reinterpret_cast<void*>(sess), p);
    env->ReleaseStringUTFChars(path, p);
    return n;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeCastStop(JNIEnv*, jobject, jlong sess) {
    return moxsh_cast_stop(reinterpret_cast<void*>(sess));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeCastRecording(JNIEnv*, jobject, jlong sess) {
    return moxsh_cast_recording(reinterpret_cast<void*>(sess));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_core_TerminalCore_nativeInjectOutput(JNIEnv* env, jobject,
                                                    jlong sess, jbyteArray buf) {
    jsize len = env->GetArrayLength(buf);
    jbyte* p = env->GetByteArrayElements(buf, nullptr);
    int n = moxsh_inject_output(reinterpret_cast<void*>(sess),
                                reinterpret_cast<const uint8_t*>(p), static_cast<size_t>(len));
    env->ReleaseByteArrayElements(buf, p, JNI_ABORT);
    return n;
}

// ── .mox 包：JNI 实现（此前 Kotlin 侧声明了 external 但桥接缺失，运行时一律走
//    runCatching 兜底为「内核未就绪」。这里补齐真实转发，验签能力才真正可用）──

static std::string c_string_getter(int (*getter)(void*, char*, size_t), void* handle) {
    int n = getter(handle, nullptr, 0);
    if (n <= 0) return std::string();
    std::string buf(static_cast<size_t>(n), '\0');
    int got = getter(handle, buf.data(), buf.size());
    if (got <= 0) return std::string();
    buf.resize(static_cast<size_t>(got - 1)); // 去掉 NUL
    return buf;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_moxsh_shared_MoxPackage_nativeOpen(JNIEnv* env, jclass, jstring path) {
    const char* p = env->GetStringUTFChars(path, nullptr);
    void* handle = nullptr;
    int rc = moxsh_mox_open(p, &handle);
    env->ReleaseStringUTFChars(path, p);
    return rc == 0 ? reinterpret_cast<jlong>(handle) : 0L;
}

extern "C" JNIEXPORT void JNICALL
Java_com_moxsh_shared_MoxPackage_nativeClose(JNIEnv*, jclass, jlong handle) {
    moxsh_mox_close(reinterpret_cast<void*>(handle));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_shared_MoxPackage_nativeVerify(JNIEnv* env, jclass,
                                              jlong handle, jstring secret) {
    const char* s = env->GetStringUTFChars(secret, nullptr);
    int rc = moxsh_mox_verify(reinterpret_cast<void*>(handle), s);
    env->ReleaseStringUTFChars(secret, s);
    return rc;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_moxsh_shared_MoxPackage_nativeVerifyEd25519(JNIEnv* env, jclass,
                                                     jlong handle, jstring publicKeyHex) {
    const char* s = env->GetStringUTFChars(publicKeyHex, nullptr);
    int rc = moxsh_mox_verify_ed25519(reinterpret_cast<void*>(handle), s);
    env->ReleaseStringUTFChars(publicKeyHex, s);
    return rc;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_moxsh_shared_MoxPackage_nativeExtract(JNIEnv* env, jclass,
                                               jlong handle, jstring outDir) {
    const char* p = env->GetStringUTFChars(outDir, nullptr);
    int rc = moxsh_mox_extract(reinterpret_cast<void*>(handle), p);
    env->ReleaseStringUTFChars(outDir, p);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_moxsh_shared_MoxPackage_nativeList(JNIEnv* env, jclass, jlong handle) {
    std::string text = c_string_getter(moxsh_mox_list, reinterpret_cast<void*>(handle));
    std::vector<std::string> lines;
    size_t start = 0;
    while (start <= text.size()) {
        size_t end = text.find('\n', start);
        if (end == std::string::npos) { lines.push_back(text.substr(start)); break; }
        lines.push_back(text.substr(start, end - start));
        start = end + 1;
    }
    jclass stringClass = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(lines.size()), stringClass, nullptr);
    for (size_t i = 0; i < lines.size(); ++i) {
        jstring s = env->NewStringUTF(lines[i].c_str());
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_moxsh_shared_MoxPackage_nativeManifest(JNIEnv* env, jclass, jlong handle) {
    std::string json = c_string_getter(moxsh_mox_manifest, reinterpret_cast<void*>(handle));
    return env->NewStringUTF(json.c_str());
}
