package com.jn.harness.app.console.dto;

/** LLM 网关概览：虚拟 Key 数、逻辑模型/后端数、语义缓存、配额快照与当日计量摘要。 */
public record LlmOverviewDto(
        String tenantId,
        int keyCount,
        int enabledKeyCount,
        int logicalModelCount,
        int backendCount,
        LlmCacheStatsDto cache,
        LlmQuotaDto quota,
        LlmMeteringSummaryDto metering) {
}
