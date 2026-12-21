package com.jn.harness.app.console.dto;

/** 提交会话命令请求：input 必填，commandId/agentId/userId 可选。 */
public record SessionCommandSubmitRequest(String input, String commandId, String agentId, String userId) {
}
