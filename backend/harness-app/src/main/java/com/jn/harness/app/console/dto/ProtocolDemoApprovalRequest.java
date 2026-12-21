package com.jn.harness.app.console.dto;

/** AG-UI 审批演示触发请求：可选 Agent、输入内容与执行标识，缺省时使用控制台审批演示 Agent 与内置审批输入。 */
public record ProtocolDemoApprovalRequest(
        String agentId,
        String input,
        String executionId) {
}
