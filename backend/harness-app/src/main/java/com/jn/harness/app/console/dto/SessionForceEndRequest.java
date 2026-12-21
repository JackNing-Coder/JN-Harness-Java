package com.jn.harness.app.console.dto;

/** 强制结束请求：可指定执行标识、会话目标终态或结束原因；均省略时选取会话内活动执行或关闭会话。 */
public record SessionForceEndRequest(String executionId, String targetSessionStatus, String reason) {
}
