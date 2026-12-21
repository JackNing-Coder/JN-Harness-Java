package com.jn.harness.app.console.dto;

import com.jn.harness.memory.model.MemoryRecord;

import java.time.Instant;
import java.util.Map;

/** 分层记忆条目视图：暴露层级、类型、状态、内容、来源与时间等只读字段。 */
public record MemoryRecordDto(
        String memoryId,
        String tenantId,
        String sessionId,
        String domain,
        String layer,
        String type,
        String classification,
        String content,
        String source,
        String sourceSessionId,
        double confidence,
        String status,
        Instant createdAt,
        Instant updatedAt,
        Instant expiresAt,
        Map<String, Object> metadata) {

    public MemoryRecordDto {
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    public static MemoryRecordDto from(MemoryRecord record) {
        if (record == null) {
            return null;
        }
        return new MemoryRecordDto(
                record.memoryId(),
                record.tenantId(),
                record.sessionId(),
                record.domain(),
                record.layer() == null ? null : record.layer().name(),
                record.type() == null ? null : record.type().name(),
                record.classification() == null ? null : record.classification().name(),
                record.content(),
                record.source(),
                record.sourceSessionId(),
                record.confidence(),
                record.status() == null ? null : record.status().name(),
                record.createdAt(),
                record.updatedAt(),
                record.expiresAt(),
                record.metadata());
    }
}
