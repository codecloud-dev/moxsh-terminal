package com.moxsh.plugin;

/**
 * MoX 终端对外插件接口（对标 Termux:API）。
 * 调用方必须持有 com.moxsh.permission.PLUGIN_IPC 权限，由系统在安装/运行时授予。
 * 只暴露输入写入与只读状态，不提供文件/凭证访问。
 */
interface IMoxshPluginApi {
    /** 向指定会话写入输入；返回 0 成功，-1 参数非法，-2 会话不存在。 */
    int sendInput(long sessionId, String data);

    /** 读取 OSC 7 上报的 CWD；无会话或无上报返回空串。 */
    String cwd(long sessionId);

    /** 当前活动会话 id 列表（升序）。 */
    long[] listSessions();
}
