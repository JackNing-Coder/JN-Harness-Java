package com.jn.harness.sandbox.process;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** 子进程执行端口：默认由 JDK ProcessBuilder 实现，Docker 沙箱适配可通过注入替换以便测试。 */
public interface ProcessExecutor {

    /**
     * 执行子进程。
     *
     * @param command     命令行
     * @param workingDir  工作目录（受限目录）
     * @param stdin       标准输入内容，可为空
     * @param environment 环境变量：null 表示继承父进程环境，非 null 则使用最小环境集
     * @param timeout     超时时间，超时后强制终止子进程
     */
    ProcessOutcome execute(List<String> command, Path workingDir, String stdin,
                           Map<String, String> environment, Duration timeout);
}
