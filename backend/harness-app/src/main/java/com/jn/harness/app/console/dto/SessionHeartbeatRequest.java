package com.jn.harness.app.console.dto;

/** 会话心跳请求：executionId 可选，省略时选取会话内 RUNNING 执行。 */
public record SessionHeartbeatRequest(String executionId) {
}
