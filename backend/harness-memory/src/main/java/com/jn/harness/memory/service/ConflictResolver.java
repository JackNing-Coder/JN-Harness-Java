package com.jn.harness.memory.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.memory.model.MemoryCandidate;
import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.port.MemoryReflectionModel;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 冲突判决器：优先采用模型输出的结构化判决（ADD/REMOVE/SKIP），
 * 当模型不可用、输出解析失败、低置信度、动作非法或缺少依据时退化为确定性规则：
 * 相同指纹 SKIP、显式替代标记 REMOVE、其余 ADD；所有判决均携带依据与来源便于追溯。
 */
public class ConflictResolver {

    public static final double DEFAULT_MIN_CONFIDENCE = 0.6;
    public static final double HIGH_CONFIDENCE_THRESHOLD = 0.9;

    private final MemoryReflectionModel model;
    private final Clock clock;
    private final double minConfidence;

    public ConflictResolver(MemoryReflectionModel model) {
        this(model, Clock.systemUTC(), DEFAULT_MIN_CONFIDENCE);
    }

    public ConflictResolver(MemoryReflectionModel model, Clock clock) {
        this(model, clock, DEFAULT_MIN_CONFIDENCE);
    }

    public ConflictResolver(MemoryReflectionModel model, Clock clock, double minConfidence) {
        this.model = model;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.minConfidence = minConfidence < 0d || minConfidence > 1d ? DEFAULT_MIN_CONFIDENCE : minConfidence;
    }

    public Clock clock() {
        return clock;
    }

    public double minConfidence() {
        return minConfidence;
    }

    /** 对单个候选相对已有记忆给出结构化冲突判决。 */
    public ConflictDecision resolve(MemoryCandidate candidate, List<MemoryRecord> existingMemories) {
        if (candidate == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "冲突判决缺少候选记忆",
                    Map.<String, Object>of("field", "candidate"));
        }
        List<MemoryRecord> activeExisting = activeRelevant(candidate, existingMemories);
        if (model == null) {
            return deterministicFallback(candidate, activeExisting, "未配置记忆提炼模型", null);
        }
        String rawOutput;
        try {
            rawOutput = model.decideConflict(candidate.tenantId(), candidate.domain(), candidate, activeExisting);
        } catch (RuntimeException ex) {
            return deterministicFallback(candidate, activeExisting, "模型调用异常: " + ex.getMessage(), null);
        }
        if (rawOutput == null || rawOutput.isBlank()) {
            return deterministicFallback(candidate, activeExisting, "模型返回空输出", rawOutput);
        }
        Map<String, Object> parsed;
        try {
            parsed = JsonUtils.toMap(rawOutput);
        } catch (RuntimeException ex) {
            return deterministicFallback(candidate, activeExisting, "模型输出解析失败: " + ex.getMessage(),
                    rawOutput);
        }
        ConflictAction action = ConflictAction.parse(parsed.get("action"));
        if (action == null) {
            return deterministicFallback(candidate, activeExisting,
                    "模型判决动作非法: " + parsed.get("action"), rawOutput);
        }
        Double confidence = parseConfidence(parsed.get("confidence"));
        if (confidence == null) {
            return deterministicFallback(candidate, activeExisting, "模型判决缺少有效置信度", rawOutput);
        }
        if (confidence < minConfidence) {
            return deterministicFallback(candidate, activeExisting,
                    String.format("模型判决置信度过低: %.2f < %.2f", confidence, minConfidence), rawOutput);
        }
        String rationale = text(parsed.get("rationale"));
        String targetId = text(parsed.get("targetMemoryId"));

        return switch (action) {
            case ADD -> resolveAdd(candidate, activeExisting, confidence, rationale, rawOutput);
            case SKIP -> resolveSkip(candidate, activeExisting, confidence, rationale, targetId, rawOutput);
            case REMOVE -> resolveRemove(candidate, activeExisting, confidence, rationale, targetId, rawOutput);
        };
    }

    private ConflictDecision resolveAdd(MemoryCandidate candidate, List<MemoryRecord> activeExisting,
                                        double confidence, String rationale, String rawOutput) {
        MemoryRecord duplicate = findDuplicate(candidate, activeExisting);
        if (duplicate != null) {
            return ConflictDecision.fallback(ConflictAction.SKIP, duplicate.memoryId(), confidence,
                    "确定性重复守卫：候选与已有记忆 " + duplicate.memoryId() + " 指纹一致，禁止重复写入",
                    "模型判定 ADD 但候选与已有记忆重复", rawOutput);
        }
        String basis = rationale == null ? "模型判定候选与已有记忆不冲突，新增原子记忆" : rationale;
        return ConflictDecision.model(ConflictAction.ADD, null, confidence, basis, rawOutput);
    }

    private ConflictDecision resolveSkip(MemoryCandidate candidate, List<MemoryRecord> activeExisting,
                                         double confidence, String rationale, String targetId, String rawOutput) {
        String skipTarget = targetId;
        if (skipTarget == null) {
            MemoryRecord duplicate = findDuplicate(candidate, activeExisting);
            if (duplicate != null) {
                skipTarget = duplicate.memoryId();
            }
        }
        String basis = rationale == null ? "模型判定无需写入（重复或无需更新）" : rationale;
        return ConflictDecision.model(ConflictAction.SKIP, skipTarget, confidence, basis, rawOutput);
    }

    private ConflictDecision resolveRemove(MemoryCandidate candidate, List<MemoryRecord> activeExisting,
                                           double confidence, String rationale, String targetId, String rawOutput) {
        if (targetId == null) {
            return deterministicFallback(candidate, activeExisting, "模型移除判决缺少目标记忆标识", rawOutput);
        }
        if (rationale == null) {
            return deterministicFallback(candidate, activeExisting, "模型移除判决缺少判决依据", rawOutput);
        }
        MemoryRecord target = findById(activeExisting, targetId);
        if (target == null) {
            return deterministicFallback(candidate, activeExisting,
                    "模型移除目标不存在或已失效: " + targetId, rawOutput);
        }
        if (lacksBasisForHighConfidence(candidate, target)) {
            return deterministicFallback(candidate, activeExisting,
                    "目标为高置信记忆且候选未提供足够依据: " + targetId, rawOutput);
        }
        return ConflictDecision.model(ConflictAction.REMOVE, target.memoryId(), confidence, rationale, rawOutput);
    }

    /** 高置信已有记忆必须由同等/更高置信候选或显式替代标记作为依据才允许移除。 */
    private static boolean lacksBasisForHighConfidence(MemoryCandidate candidate, MemoryRecord target) {
        if (target.confidence() < HIGH_CONFIDENCE_THRESHOLD) {
            return false;
        }
        if (candidate.replacementTarget() != null
                && candidate.replacementTarget().equals(target.memoryId())) {
            return false;
        }
        return candidate.confidence() < target.confidence();
    }

    /** 确定性退化规则：相同指纹 SKIP、显式替代标记 REMOVE、其余 ADD。 */
    private ConflictDecision deterministicFallback(MemoryCandidate candidate, List<MemoryRecord> activeExisting,
                                                   String reason, String rawOutput) {
        MemoryRecord duplicate = findDuplicate(candidate, activeExisting);
        if (duplicate != null) {
            return ConflictDecision.fallback(ConflictAction.SKIP, duplicate.memoryId(), candidate.confidence(),
                    "确定性退化规则：候选与已有记忆 " + duplicate.memoryId()
                            + " 指纹重复，跳过写入（原因：" + reason + "）",
                    reason, rawOutput);
        }
        String replacementTarget = candidate.replacementTarget();
        if (replacementTarget != null) {
            MemoryRecord target = findById(activeExisting, replacementTarget);
            if (target != null) {
                return ConflictDecision.fallback(ConflictAction.REMOVE, target.memoryId(), candidate.confidence(),
                        "确定性退化规则：候选显式标记替代已有记忆 " + target.memoryId()
                                + "（原因：" + reason + "）",
                        reason, rawOutput);
            }
        }
        return ConflictDecision.fallback(ConflictAction.ADD, null, candidate.confidence(),
                "确定性退化规则：候选与已有记忆不冲突，新增原子记忆（原因：" + reason + "）",
                reason, rawOutput);
    }

    private static List<MemoryRecord> activeRelevant(MemoryCandidate candidate, List<MemoryRecord> existingMemories) {
        if (existingMemories == null || existingMemories.isEmpty()) {
            return List.of();
        }
        List<MemoryRecord> result = new ArrayList<>();
        for (MemoryRecord record : existingMemories) {
            if (record == null || !record.active() || record.layer() != MemoryLayer.L2) {
                continue;
            }
            if (!candidate.tenantId().equals(record.tenantId())) {
                continue;
            }
            String recordDomain = record.domain();
            if (candidate.domain() != null && recordDomain != null && !recordDomain.isBlank()
                    && !candidate.domain().equals(recordDomain)) {
                continue;
            }
            result.add(record);
        }
        return List.copyOf(result);
    }

    private static MemoryRecord findDuplicate(MemoryCandidate candidate, List<MemoryRecord> activeExisting) {
        String fingerprint = candidate.fingerprint();
        for (MemoryRecord record : activeExisting) {
            if (fingerprint.equals(MemoryCandidate.fingerprintOf(record.content()))) {
                return record;
            }
        }
        return null;
    }

    private static MemoryRecord findById(List<MemoryRecord> activeExisting, String memoryId) {
        if (memoryId == null) {
            return null;
        }
        for (MemoryRecord record : activeExisting) {
            if (memoryId.equals(record.memoryId())) {
                return record;
            }
        }
        return null;
    }

    private static Double parseConfidence(Object value) {
        if (value == null) {
            return null;
        }
        double confidence;
        if (value instanceof Number number) {
            confidence = number.doubleValue();
        } else {
            String text = String.valueOf(value).trim();
            if (text.isEmpty()) {
                return null;
            }
            try {
                confidence = Double.parseDouble(text);
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        if (Double.isNaN(confidence) || Double.isInfinite(confidence)
                || confidence < 0d || confidence > 1d) {
            return null;
        }
        return confidence;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }
}
