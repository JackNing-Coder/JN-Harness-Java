package com.jn.harness.memory.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.HashUtils;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 夜间记忆提炼候选：由 L1 日速记抽取出的 L2 原子记忆候选，
 * 携带来源日速记、置信度、可选的显式替代目标与内容指纹（用于确定性退化判决）。
 */
public record MemoryCandidate(
        String tenantId,
        String sessionId,
        String domain,
        MemoryType type,
        MemoryClassification classification,
        String content,
        double confidence,
        String replacementOf,
        String sourceNoteId,
        Map<String, Object> metadata) {

    public MemoryCandidate {
        tenantId = tenantId == null ? "" : tenantId.trim();
        if (tenantId.isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "候选记忆缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        sessionId = blankToNull(sessionId);
        domain = domain == null || domain.isBlank() ? "general" : domain.trim();
        if (content == null || content.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "候选记忆缺少内容",
                    Map.<String, Object>of("field", "content"));
        }
        content = content.trim();
        type = type == null ? MemoryType.FACT : type;
        if (!type.atomic()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                    "候选记忆类型必须为 L2 原子记忆类型: " + type,
                    Map.<String, Object>of("field", "type", "layer", type.layer().name()));
        }
        classification = classification == null ? MemoryClassification.INTERNAL : classification;
        rawConfidence(confidence);
        confidence = Double.isNaN(confidence) ? 0d : Math.max(0d, Math.min(1d, confidence));
        replacementOf = blankToNull(replacementOf);
        sourceNoteId = blankToNull(sourceNoteId);
        metadata = immutableMetadata(metadata);
    }

    /** 显式替代目标：优先取 replacementOf，其次 metadata.replaces。 */
    public String replacementTarget() {
        if (replacementOf != null) {
            return replacementOf;
        }
        Object replaced = metadata.get("replaces");
        if (replaced != null) {
            String text = String.valueOf(replaced).trim();
            return text.isEmpty() ? null : text;
        }
        return null;
    }

    /** 内容指纹：归一化文本（小写、压缩空白、去除首尾标点）的 SHA-256。 */
    public String fingerprint() {
        return fingerprintOf(content);
    }

    public static String fingerprintOf(String content) {
        String normalized = normalizeContent(content);
        return HashUtils.sha256Hex(normalized);
    }

    public static String normalizeContent(String content) {
        if (content == null) {
            return "";
        }
        String collapsed = content.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        return collapsed.replaceAll("^[\\p{Punct}\\p{P}\\s]+|[\\p{Punct}\\p{P}\\s]+$", "");
    }

    public static Builder builder() {
        return new Builder();
    }

    private static void rawConfidence(double confidence) {
        if (Double.isInfinite(confidence)) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "候选记忆置信度非法",
                    Map.<String, Object>of("field", "confidence"));
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static Map<String, Object> immutableMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        metadata.forEach((key, value) -> {
            if (key != null && value != null) {
                copy.put(key, value);
            }
        });
        return Collections.unmodifiableMap(copy);
    }

    public static final class Builder {
        private String tenantId;
        private String sessionId;
        private String domain;
        private MemoryType type;
        private MemoryClassification classification;
        private String content;
        private double confidence = 0.7d;
        private String replacementOf;
        private String sourceNoteId;
        private Map<String, Object> metadata = Map.of();

        public Builder tenantId(String v) { this.tenantId = v; return this; }
        public Builder sessionId(String v) { this.sessionId = v; return this; }
        public Builder domain(String v) { this.domain = v; return this; }
        public Builder type(MemoryType v) { this.type = v; return this; }
        public Builder classification(MemoryClassification v) { this.classification = v; return this; }
        public Builder content(String v) { this.content = v; return this; }
        public Builder confidence(double v) { this.confidence = v; return this; }
        public Builder replacementOf(String v) { this.replacementOf = v; return this; }
        public Builder sourceNoteId(String v) { this.sourceNoteId = v; return this; }
        public Builder metadata(Map<String, Object> v) { this.metadata = v; return this; }

        public MemoryCandidate build() {
            return new MemoryCandidate(tenantId, sessionId, domain, type, classification, content,
                    confidence, replacementOf, sourceNoteId, metadata);
        }
    }
}
