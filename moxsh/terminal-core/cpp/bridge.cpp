// moxsh C++ JNI 桥接层（D9：C/C++ 仅做与 Android 的桥接，最小存在）。
// 本文件只把 JVM 类型翻译成 Rust 的 C-ABI（moxsh_*），不承载任何业务逻辑。
#include <jni.h>
#include <cstdint>
#include <string>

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
