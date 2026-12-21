package com.jn.harness.memory.service;

import com.jn.harness.memory.model.MemoryCandidate;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 夜间提炼单条候选判决记录：保留来源日速记、候选指纹、判决与动作应用结果，供审计追溯。 */
public record DreamingDecision(
        String decisionId,
        String tenantId,
        String domain,
        String sourceNoteId,
        String candidateFingerprint,
        MemoryCandidate candidate,
        ConflictDecision decision,
        String appliedMemoryId,
        Instant decidedAt) {

    public DreamingDecision {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("判决记录缺少租户标识");
        }
        if (candidate == null || decision == null) {
            throw new IllegalArgumentException("判决记录缺少候选或判决结果");
        }
        tenantId = tenantId.trim();
        sourceNoteId = sourceNoteId == null || sourceNoteId.isBlank() ? null : sourceNoteId.trim();
        candidateFingerprint = candidateFingerprint == null || candidateFingerprint.isBlank()
                ? candidate.fingerprint() : candidateFingerprint.trim();
        appliedMemoryId = appliedMemoryId == null || appliedMemoryId.isBlank() ? null : appliedMemoryId.trim();
        decidedAt = decidedAt == null ? Instant.now() : decidedAt;
    }

    /** 转成不可变键值快照，用于审计明细或导出。 */
    public Map<String, Object> toAuditMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("decisionId", decisionId);
        map.put("tenantId", tenantId);
        map.put("domain", domain);
        if (sourceNoteId != null) {
            map.put("sourceNoteId", sourceNoteId);
        }
        map.put("candidateFingerprint", candidateFingerprint);
        map.put("candidateType", candidate.type().name());
        map.put("candidateContent", candidate.content());
        map.put("candidateConfidence", candidate.confidence());
        map.put("action", decision.action().name());
        if (decision.targetMemoryId() != null) {
            map.put("targetMemoryId", decision.targetMemoryId());
        }
        if (appliedMemoryId != null) {
            map.put("appliedMemoryId", appliedMemoryId);
        }
        map.put("decisionConfidence", decision.confidence());
        map.put("rationale", decision.rationale());
        map.put("source", decision.source().name());
        if (decision.fallbackReason() != null) {
            map.put("fallbackReason", decision.fallbackReason());
        }
        if (decision.rawModelOutput() != null) {
            map.put("rawModelOutput", decision.rawModelOutput());
        }
        map.put("decidedAt", decidedAt);
        return Collections.unmodifiableMap(map);
    }
}
