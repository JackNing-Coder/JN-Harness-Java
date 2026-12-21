package com.jn.harness.sandbox.port;

import com.jn.harness.sandbox.model.SandboxRequest;
import com.jn.harness.sandbox.model.SandboxResult;

/** 沙箱执行端口：local 受限子进程与 prod Docker 沙箱均实现此端口。 */
public interface SandboxPort {

    /** 适配模式标识：local 或 docker。 */
    String mode();

    SandboxResult execute(SandboxRequest request);
}
