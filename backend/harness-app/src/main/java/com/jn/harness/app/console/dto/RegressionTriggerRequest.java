package com.jn.harness.app.console.dto;

/** 触发变更回归请求：缺省 changeId 与摘要由控制台生成。 */
public record RegressionTriggerRequest(
        String changeId,
        String changeType,
        String agentId,
        String summary) {
}
