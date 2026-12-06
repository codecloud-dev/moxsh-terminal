package com.moxsh.plugin.distro

import kotlin.system.exitProcess

/** ContainerDisplayConfig 的零框架 JVM 自测。 */
private var pass = 0
private var fail = 0

private fun check(name: String, actual: Any?, expected: Any?) {
    if (actual == expected) {
        pass++
    } else {
        fail++
        System.err.println("✗ $name: 期望=$expected 实际=$actual")
    }
}

private fun checkTrue(name: String, cond: Boolean) {
    if (cond) pass++ else { fail++; System.err.println("✗ $name: 期望 true") }
}

fun main() {
    val C = ContainerDisplayConfig

    // 默认端口与回环
    check("默认端口", C.DEFAULT_NOVNC_PORT, 36080)
    check("默认 URL", C.buildUrl(null, null, 0),
        "http://127.0.0.1:36080/vnc.html?autoconnect=1&resize=remote&scale=0")

    // 端口归一
    check("端口 0 非法回落", C.normalizePort(0), 36080)
    check("端口 65536 非法回落", C.normalizePort(65536), 36080)
    check("端口 -1 非法回落", C.normalizePort(-1), 36080)
    check("端口合法", C.normalizePort(12345), 12345)
    check("字符串端口合法", C.parsePort("36081"), 36081)
    check("字符串端口非法回落", C.parsePort("abc"), 36080)
    check("字符串端口空回落", C.parsePort(null), 36080)
    check("字符串端口越界回落", C.parsePort("99999"), 36080)

    // 缩放参数非法回落 0（buildUrl 原样写入，UI 层负责归一；这里验证 0/1/2 都合法）
    checkTrue("scale=1 在 URL", C.buildUrl(null, null, 1).contains("scale=1"))
    checkTrue("scale=2 在 URL", C.buildUrl(null, null, 2).contains("scale=2"))

    // 密码编码：不出现明文特殊字符，URL 仍指向回环
    val withPwd = C.buildUrl(36080, "a&b=c?#% ，", 0)
    checkTrue("密码不明文 &", !withPwd.contains("a&b=c"))
    checkTrue("密码编码 %26", withPwd.contains("password=a%26b%3Dc%3F%23%25"))
    checkTrue("中文编码", withPwd.contains("%EF%BC%8C"))
    checkTrue("空格编码 +", withPwd.contains("+"))

    // 空密码不带 password 参数
    checkTrue("空密码无参数", !C.buildUrl(null, "", 0).contains("password="))

    // 回环断言
    checkTrue("回环 URL", C.isLoopBackUrl(C.buildUrl(null, null, 0)))
    checkTrue("外链被拒", !C.isLoopBackUrl("http://example.com:36080/vnc.html"))

    // display 映射
    check("display 默认", C.vncPortOfDisplay(null), 5902)
    check("display 2", C.vncPortOfDisplay(2), 5902)
    check("display 10", C.vncPortOfDisplay(10), 5910)
    check("display 越界回落", C.vncPortOfDisplay(100), 5902)

    println("ContainerDisplayConfig: $pass 通过 / $fail 失败")
    if (fail > 0) exitProcess(1)
}
