package com.jn.harness.app.console.dto;

import com.jn.harness.knowledge.retrieval.EvidenceReference;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 统一检索证据：来源类型、来源标识、片段、定位以及相似度（向量）或置信度（图谱/指标）。 */
public record KnowledgeEvidenceDto(
        String evidenceId,
        String type,
        String source,
        String snippet,
        String locator,
        Double similarity,
        Double confidence,
        Map<String, Object> metadata) {

    public KnowledgeEvidenceDto {
        metadata = immutable(metadata);
    }

    public static KnowledgeEvidenceDto from(EvidenceReference evidence) {
        if (evidence == null) {
            return null;
        }
        return new KnowledgeEvidenceDto(evidence.evidenceId(), evidence.type(), evidence.source(),
                evidence.snippet(), evidence.locator(), evidence.similarity(), evidence.confidence(),
                evidence.metadata());
    }

    private static Map<String, Object> immutable(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
