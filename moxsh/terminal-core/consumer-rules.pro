# JNI 入口按方法名解析，重命名/裁剪会让 native 调用直接 UnsatisfiedLinkError。
-keepclasseswithmembernames class * {
    native <methods>;
}
-keep class com.moxsh.core.TerminalCore { *; }
-keep class com.moxsh.core.TerminalCore$** { *; }
