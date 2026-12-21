package com.jn.harness.app.console.dto;

import com.jn.harness.llm.metering.MeteringRecord;

import java.time.Instant;
import java.util.List;

/** 单次模型调用计量明细。 */
public record LlmMeteringRecordDto(
        String id,
        String tenantId,
        String logicalModel,
        String actualModel,
        String backendId,
        long inputTokens,
        long outputTokens,
        long totalTokens,
        boolean cacheHit,
        long savedTokens,
        boolean degraded,
        double cost,
        Instant timestamp) {

    public static LlmMeteringRecordDto from(MeteringRecord record) {
        if (record == null) {
            return null;
        }
        return new LlmMeteringRecordDto(
                record.id(),
                record.tenantId(),
                record.logicalModel(),
                record.actualModel(),
                record.backendId(),
                record.inputTokens(),
                record.outputTokens(),
                record.totalTokens(),
                record.cacheHit(),
                record.savedTokens(),
                record.degraded(),
                record.cost(),
                record.timestamp());
    }

    /** 便于后续扩展时保持不可变列表语义。 */
    public static List<LlmMeteringRecordDto> fromAll(List<MeteringRecord> records) {
        return records == null ? List.of() : records.stream().map(LlmMeteringRecordDto::from).toList();
    }
}
