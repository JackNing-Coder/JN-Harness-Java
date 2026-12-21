package com.jn.harness.app.console.dto;

/** 记忆清理请求：指定 sessionId 时按会话清理，缺省时按当前租户整体清理。 */
public record MemoryCleanupRequest(String sessionId) {
}
