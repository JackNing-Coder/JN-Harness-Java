package com.jn.harness.protocol.support;

import java.time.Duration;

/**
 * 协议适配层统一超时配置：MCP/A2A/AG-UI 各协议调用超时与人工审批等待超时。
 * 缺省值用于 local 演示，生产可通过配置覆盖；A2A 默认值需容纳单节点真实模型调用（含工具循环），
 * 并大于链节点单节点执行超时（180s）。
 */
public record ProtocolTimeoutConfig(
        Duration mcpTimeout,
        Duration a2aTimeout,
        Duration aguiTimeout,
        Duration approvalWaitTimeout) {

    public static final Duration DEFAULT_MCP_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_A2A_TIMEOUT = Duration.ofSeconds(240);
    public static final Duration DEFAULT_AGUI_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_APPROVAL_WAIT_TIMEOUT = Duration.ofSeconds(30);

    public ProtocolTimeoutConfig {
        mcpTimeout = normalize(mcpTimeout, DEFAULT_MCP_TIMEOUT);
        a2aTimeout = normalize(a2aTimeout, DEFAULT_A2A_TIMEOUT);
        aguiTimeout = normalize(aguiTimeout, DEFAULT_AGUI_TIMEOUT);
        approvalWaitTimeout = normalize(approvalWaitTimeout, DEFAULT_APPROVAL_WAIT_TIMEOUT);
    }

    public static ProtocolTimeoutConfig defaults() {
        return new ProtocolTimeoutConfig(DEFAULT_MCP_TIMEOUT, DEFAULT_A2A_TIMEOUT,
                DEFAULT_AGUI_TIMEOUT, DEFAULT_APPROVAL_WAIT_TIMEOUT);
    }

    public static ProtocolTimeoutConfig of(long mcpMillis, long a2aMillis, long aguiMillis, long approvalMillis) {
        return new ProtocolTimeoutConfig(Duration.ofMillis(mcpMillis), Duration.ofMillis(a2aMillis),
                Duration.ofMillis(aguiMillis), Duration.ofMillis(approvalMillis));
    }

    public ProtocolTimeoutConfig withMcpTimeout(Duration value) {
        return new ProtocolTimeoutConfig(value, a2aTimeout, aguiTimeout, approvalWaitTimeout);
    }

    public ProtocolTimeoutConfig withA2aTimeout(Duration value) {
        return new ProtocolTimeoutConfig(mcpTimeout, value, aguiTimeout, approvalWaitTimeout);
    }

    public ProtocolTimeoutConfig withAguiTimeout(Duration value) {
        return new ProtocolTimeoutConfig(mcpTimeout, a2aTimeout, value, approvalWaitTimeout);
    }

    public ProtocolTimeoutConfig withApprovalWaitTimeout(Duration value) {
        return new ProtocolTimeoutConfig(mcpTimeout, a2aTimeout, aguiTimeout, value);
    }

    private static Duration normalize(Duration value, Duration fallback) {
        if (value == null || value.isZero() || value.isNegative()) {
            return fallback;
        }
        return value;
    }
}
