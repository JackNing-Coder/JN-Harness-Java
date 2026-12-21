package com.jn.harness.llm.metering;

import java.time.Instant;

/** 单次模型调用计量记录：租户、逻辑/实际模型、后端、token、缓存命中、降级、费用与时间戳。 */
public record MeteringRecord(
        String id,
        String tenantId,
        String logicalModel,
        String actualModel,
        String backendId,
        long inputTokens,
        long outputTokens,
        boolean cacheHit,
        long savedTokens,
        boolean degraded,
        double cost,
        Instant timestamp) {

    public MeteringRecord {
        logicalModel = logicalModel == null ? "" : logicalModel;
        actualModel = actualModel == null ? "" : actualModel;
        backendId = backendId == null ? "" : backendId;
    }

    public long totalTokens() {
        return inputTokens + outputTokens;
    }
}
