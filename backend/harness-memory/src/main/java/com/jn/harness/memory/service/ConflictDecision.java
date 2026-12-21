package com.jn.harness.memory.service;

/**
 * 冲突判决结果：包含动作、目标旧记忆（REMOVE/SKIP 时）、置信度、判决依据，
 * 以及来源（MODEL/FALLBACK）、退化原因与原始模型输出，保证判决过程可追溯。
 */
public record ConflictDecision(
        ConflictAction action,
        String targetMemoryId,
        double confidence,
        String rationale,
        DecisionSource source,
        String fallbackReason,
        String rawModelOutput) {

    public ConflictDecision {
        if (action == null) {
            throw new IllegalArgumentException("冲突判决动作不能为空");
        }
        targetMemoryId = targetMemoryId == null || targetMemoryId.isBlank() ? null : targetMemoryId.trim();
        confidence = Double.isNaN(confidence) ? 0d : Math.max(0d, Math.min(1d, confidence));
        rationale = rationale == null || rationale.isBlank() ? "未提供判决依据" : rationale.trim();
        source = source == null ? DecisionSource.FALLBACK : source;
        fallbackReason = fallbackReason == null || fallbackReason.isBlank() ? null : fallbackReason.trim();
        rawModelOutput = rawModelOutput == null ? null : rawModelOutput;
    }

    public static ConflictDecision model(ConflictAction action, String targetMemoryId, double confidence,
                                         String rationale, String rawModelOutput) {
        return new ConflictDecision(action, targetMemoryId, confidence, rationale,
                DecisionSource.MODEL, null, rawModelOutput);
    }

    public static ConflictDecision fallback(ConflictAction action, String targetMemoryId, double confidence,
                                            String rationale, String fallbackReason, String rawModelOutput) {
        return new ConflictDecision(action, targetMemoryId, confidence, rationale,
                DecisionSource.FALLBACK, fallbackReason, rawModelOutput);
    }
}
