package com.jn.harness.app.console.dto;

/** SSE 连接统计：全局活跃订阅者总数与当前租户指标计数。 */
public record ProtocolSseConnectionsDto(
        String tenantId,
        String endpoint,
        int activeSubscribers,
        int tenantConnections) {
}
