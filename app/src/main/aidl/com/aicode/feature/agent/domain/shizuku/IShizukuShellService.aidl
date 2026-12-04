// Shizuku UserService 接口：运行在 Root（uid 0）或 shell（uid 2000）进程。
// 返回 Bundle：output(String) 命令输出、exitCode(int) 退出码（超时/异常为负值）。
package com.aicode.feature.agent.domain.shizuku;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;

interface IShizukuShellService {
    // Shizuku 保留的销毁入口：事务号固定（aidl 写 16777114，服务端实际按 16777115 调用），
    // unbindUserService(remove=true) 时触发，实现里应结束进程。不可改动。
    void destroy() = 16777114;

    Bundle exec(String command, int timeoutMs, int expectedUid) = 1;

    Bundle execPlugin(String command, int timeoutMs, int expectedUid,
        in ParcelFileDescriptor outputFd, in ParcelFileDescriptor cancelFd) = 2;
}
