package com.jn.harness.sandbox.model;

/** 沙箱执行结果状态：正常完成、执行失败、超时、资源超限、越权访问被阻止。 */
public enum SandboxStatus {
    COMPLETED,
    FAILED,
    TIMEOUT,
    RESOURCE_EXCEEDED,
    VIOLATION
}
