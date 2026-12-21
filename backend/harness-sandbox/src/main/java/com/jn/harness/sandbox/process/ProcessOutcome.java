package com.jn.harness.sandbox.process;

/** 子进程执行结果：退出码、标准输出/错误、是否超时与耗时。 */
public record ProcessOutcome(
        int exitCode,
        String stdout,
        String stderr,
        boolean timedOut,
        long durationMillis) {
}
