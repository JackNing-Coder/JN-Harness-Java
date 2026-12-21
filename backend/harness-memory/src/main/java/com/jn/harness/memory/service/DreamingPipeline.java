package com.jn.harness.memory.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.memory.model.MemoryCandidate;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.model.MemoryWriteRequest;
import com.jn.harness.memory.port.MemoryReflectionModel;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 夜间记忆提炼流水线：消费当日 L1 日速记，经模型抽取候选原子记忆，
 * 由 ConflictResolver 逐一给出 ADD/REMOVE/SKIP 判决并应用到 L2 原子记忆库，
 * 保留完整判决记录（含来源、退化原因与模型原始输出）供审计追溯。
 */
public class DreamingPipeline {

    private static final int MAX_CANDIDATE_CONTENT_LENGTH = 500;

    private final MemoryService memoryService;
    private final ConflictResolver conflictResolver;
    private final MemoryReflectionModel model;
    private final Clock clock;
    private final Set<String> processedNoteIds = ConcurrentHashMap.newKeySet();
    private final List<DreamingDecision> allDecisions = new CopyOnWriteArrayList<>();

    public DreamingPipeline(MemoryService memoryService, MemoryReflectionModel model) {
        this(memoryService, model, memoryService == null ? Clock.systemUTC() : memoryService.clock());
    }

    public DreamingPipeline(MemoryService memoryService, MemoryReflectionModel model, Clock clock) {
        if (memoryService == null) {
            throw new IllegalArgumentException("夜间记忆提炼流水线缺少记忆服务");
        }
        this.memoryService = memoryService;
        this.clock = clock == null ? memoryService.clock() : clock;
        this.model = model;
        this.conflictResolver = new ConflictResolver(model, this.clock);
    }

    public MemoryService memoryService() {
        return memoryService;
    }

    public ConflictResolver conflictResolver() {
        return conflictResolver;
    }

    /** 基于当前时钟处理所有租户当日未消费的 L1 日速记。 */
    public DreamingRunResult run() {
        return run(clock.instant());
    }

    /** 处理所有租户在指定日期（UTC）未被消费的 L1 日速记。 */
    public DreamingRunResult run(Instant now) {
        Instant effectiveNow = now == null ? clock.instant() : now;
        List<MemoryRecord> allNotes = memoryService.query(MemoryQuery.builder().layer(MemoryLayer.L1).build());
        Set<String> tenants = new TreeSet<>();
        for (MemoryRecord note : allNotes) {
            if (note != null && note.tenantId() != null && !note.tenantId().isBlank()) {
                tenants.add(note.tenantId());
            }
        }
        List<String> processedIds = new ArrayList<>();
        List<String> createdIds = new ArrayList<>();
        List<String> removedIds = new ArrayList<>();
        List<DreamingDecision> decisions = new ArrayList<>();
        for (String tenant : tenants) {
            DreamingRunResult tenantResult = processTenant(tenant, effectiveNow);
            processedIds.addAll(tenantResult.processedNoteIds());
            createdIds.addAll(tenantResult.createdMemoryIds());
            removedIds.addAll(tenantResult.removedMemoryIds());
            decisions.addAll(tenantResult.decisions());
        }
        return new DreamingRunResult(processedIds.size(), processedIds, createdIds, removedIds, decisions,
                effectiveNow);
    }

    /** 基于当前时钟处理指定租户当日未消费的 L1 日速记。 */
    public DreamingRunResult runForTenant(String tenantId) {
        return runForTenant(tenantId, clock.instant());
    }

    /** 处理指定租户在指定日期（UTC）未被消费的 L1 日速记。 */
    public DreamingRunResult runForTenant(String tenantId, Instant now) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "夜间记忆提炼缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        Instant effectiveNow = now == null ? clock.instant() : now;
        return processTenant(tenantId.trim(), effectiveNow);
    }

    private DreamingRunResult processTenant(String tenantId, Instant effectiveNow) {
        LocalDate day = LocalDate.ofInstant(effectiveNow, ZoneOffset.UTC);
        List<MemoryRecord> notes = memoryService.query(MemoryQuery.builder()
                .tenantId(tenantId).layer(MemoryLayer.L1).build());
        List<String> processedIds = new ArrayList<>();
        List<String> createdIds = new ArrayList<>();
        List<String> removedIds = new ArrayList<>();
        List<DreamingDecision> decisions = new ArrayList<>();
        for (MemoryRecord note : notes) {
            if (note == null || note.type() != MemoryType.DAILY_NOTE) {
                continue;
            }
            if (processedNoteIds.contains(note.memoryId())) {
                continue;
            }
            if (note.expiredAt(effectiveNow)) {
                continue;
            }
            LocalDate noteDay = LocalDate.ofInstant(note.createdAt(), ZoneOffset.UTC);
            if (!noteDay.equals(day)) {
                continue;
            }
            processNote(note, effectiveNow, createdIds, removedIds, decisions);
            processedNoteIds.add(note.memoryId());
            processedIds.add(note.memoryId());
        }
        return new DreamingRunResult(processedIds.size(), processedIds, createdIds, removedIds, decisions,
                effectiveNow);
    }

    private void processNote(MemoryRecord note, Instant now, List<String> createdIds, List<String> removedIds,
                             List<DreamingDecision> decisions) {
        List<MemoryRecord> existing = new ArrayList<>(memoryService.query(MemoryQuery.builder()
                .tenantId(note.tenantId()).layer(MemoryLayer.L2).domain(note.domain()).build()));
        List<MemoryCandidate> candidates = extractCandidates(note, existing);
        for (MemoryCandidate candidate : candidates) {
            ConflictDecision decision = conflictResolver.resolve(candidate, List.copyOf(existing));
            String decisionId = "dream-" + UUID.randomUUID();
            String appliedMemoryId = null;
            switch (decision.action()) {
                case ADD -> {
                    MemoryRecord saved = applyAdd(note, candidate, decision, decisionId);
                    appliedMemoryId = saved.memoryId();
                    createdIds.add(saved.memoryId());
                    existing.add(saved);
                }
                case REMOVE -> {
                    String targetId = decision.targetMemoryId();
                    if (targetId != null) {
                        Optional<MemoryRecord> updated = memoryService.markInactive(targetId, now);
                        if (updated.isPresent()) {
                            appliedMemoryId = targetId;
                            removedIds.add(targetId);
                            String removedId = targetId;
                            existing.removeIf(record -> removedId.equals(record.memoryId()));
                        }
                    }
                }
                case SKIP -> appliedMemoryId = decision.targetMemoryId();
            }
            DreamingDecision record = new DreamingDecision(decisionId, note.tenantId(), note.domain(),
                    note.memoryId(), candidate.fingerprint(), candidate, decision, appliedMemoryId, now);
            allDecisions.add(record);
            decisions.add(record);
        }
    }

    private MemoryRecord applyAdd(MemoryRecord note, MemoryCandidate candidate, ConflictDecision decision,
                                  String decisionId) {
        Map<String, Object> metadata = new LinkedHashMap<>(candidate.metadata());
        metadata.put("sourceNoteId", note.memoryId());
        metadata.put("candidateFingerprint", candidate.fingerprint());
        metadata.put("decisionId", decisionId);
        metadata.put("decisionSource", decision.source().name());
        metadata.put("decisionRationale", decision.rationale());
        if (decision.fallbackReason() != null) {
            metadata.put("fallbackReason", decision.fallbackReason());
        }
        String sessionId = candidate.sessionId() != null ? candidate.sessionId() : note.sessionId();
        MemoryWriteRequest request = MemoryWriteRequest.builder()
                .tenantId(candidate.tenantId())
                .sessionId(sessionId)
                .domain(candidate.domain())
                .type(candidate.type())
                .classification(candidate.classification())
                .content(candidate.content())
                .confidence(candidate.confidence() > 0d ? candidate.confidence() : 0.7d)
                .source("dreaming")
                .metadata(metadata)
                .build();
        return memoryService.saveAtomic(request);
    }

    // ------------------------------------------------------------------ 候选抽取

    private List<MemoryCandidate> extractCandidates(MemoryRecord note, List<MemoryRecord> existing) {
        String rawOutput;
        try {
            rawOutput = model == null ? null
                    : model.extractCandidates(note.tenantId(), note.domain(), note.content(), List.copyOf(existing));
        } catch (RuntimeException ex) {
            return deterministicExtract(note);
        }
        if (rawOutput == null || rawOutput.isBlank()) {
            return deterministicExtract(note);
        }
        try {
            List<Map<String, Object>> items = parseCandidateItems(rawOutput);
            if (items == null) {
                return deterministicExtract(note);
            }
            if (items.isEmpty()) {
                return List.of();
            }
            List<MemoryCandidate> candidates = new ArrayList<>();
            for (Map<String, Object> item : items) {
                try {
                    candidates.add(toCandidate(note, item));
                } catch (RuntimeException ignored) {
                    // 单条候选非法则跳过；若全部非法返回确定性抽取结果
                }
            }
            return candidates.isEmpty() ? deterministicExtract(note) : List.copyOf(candidates);
        } catch (RuntimeException ex) {
            return deterministicExtract(note);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> parseCandidateItems(String rawOutput) {
        String text = rawOutput.trim();
        try {
            if (text.startsWith("[")) {
                List<?> list = JsonUtils.fromJson(text, List.class);
                return toMapList(list);
            }
            Map<String, Object> root = JsonUtils.toMap(text);
            Object candidatesObj = root.get("candidates");
            if (candidatesObj instanceof List<?> list) {
                return toMapList(list);
            }
            if (root.containsKey("content")) {
                return List.of(root);
            }
            return null;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static List<Map<String, Object>> toMapList(List<?> list) {
        List<Map<String, Object>> items = new ArrayList<>();
        if (list == null) {
            return items;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                Map<String, Object> copy = new LinkedHashMap<>();
                map.forEach((key, value) -> {
                    if (key != null) {
                        copy.put(String.valueOf(key), value);
                    }
                });
                items.add(copy);
            }
        }
        return items;
    }

    private static MemoryCandidate toCandidate(MemoryRecord note, Map<String, Object> item) {
        String content = text(item.get("content"));
        if (content == null) {
            throw validation("content", "候选记忆缺少内容");
        }
        MemoryType type = MemoryType.FACT;
        String typeText = text(item.get("type"));
        if (typeText != null) {
            type = MemoryType.parseStrict(typeText, "type");
            if (!type.atomic()) {
                throw validation("type", "候选记忆类型必须为 L2 原子记忆类型: " + type);
            }
        }
        MemoryClassification classification = MemoryClassification.parse(item.get("classification"),
                MemoryClassification.INTERNAL);
        double confidence = candidateConfidence(item.get("confidence"));
        String replacementOf = text(item.get("replacementOf"));
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (item.get("metadata") instanceof Map<?, ?> meta) {
            meta.forEach((key, value) -> {
                if (key != null && value != null) {
                    metadata.put(String.valueOf(key), value);
                }
            });
        }
        if (replacementOf == null) {
            String replaces = text(item.get("replaces"));
            if (replaces != null) {
                metadata.put("replaces", replaces);
            }
        }
        String rationale = text(item.get("rationale"));
        if (rationale != null) {
            metadata.put("extractionRationale", rationale);
        }
        metadata.put("candidateSource", "model");
        return MemoryCandidate.builder()
                .tenantId(note.tenantId())
                .sessionId(note.sessionId())
                .domain(note.domain())
                .type(type)
                .classification(classification)
                .content(content)
                .confidence(confidence)
                .replacementOf(replacementOf)
                .sourceNoteId(note.memoryId())
                .metadata(metadata)
                .build();
    }

    private static double candidateConfidence(Object value) {
        if (value == null) {
            return 0.7d;
        }
        double confidence;
        if (value instanceof Number number) {
            confidence = number.doubleValue();
        } else {
            String text = String.valueOf(value).trim();
            if (text.isEmpty()) {
                return 0.7d;
            }
            try {
                confidence = Double.parseDouble(text);
            } catch (NumberFormatException ex) {
                throw validation("confidence", "候选记忆置信度非法");
            }
        }
        if (Double.isNaN(confidence) || Double.isInfinite(confidence) || confidence < 0d || confidence > 1d) {
            throw validation("confidence", "候选记忆置信度必须在 0 到 1 之间");
        }
        return confidence;
    }

    private static List<MemoryCandidate> deterministicExtract(MemoryRecord note) {
        List<MemoryCandidate> candidates = new ArrayList<>();
        String content = note.content() == null ? "" : note.content();
        String[] lines = content.split("\\r?\\n");
        boolean headerChecked = false;
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (!headerChecked) {
                headerChecked = true;
                if (line.contains("速记")) {
                    continue;
                }
            }
            String body = stripRolePrefix(line);
            if (body == null || body.length() < 2) {
                continue;
            }
            if (body.length() > MAX_CANDIDATE_CONTENT_LENGTH) {
                body = body.substring(0, MAX_CANDIDATE_CONTENT_LENGTH);
            }
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("candidateSource", "deterministic_fallback");
            metadata.put("extractionReason", "模型输出不可用，按日速记文本规则抽取");
            candidates.add(MemoryCandidate.builder()
                    .tenantId(note.tenantId())
                    .sessionId(note.sessionId())
                    .domain(note.domain())
                    .type(inferType(body))
                    .classification(MemoryClassification.INTERNAL)
                    .content(body)
                    .confidence(0.65d)
                    .sourceNoteId(note.memoryId())
                    .metadata(metadata)
                    .build());
        }
        if (candidates.isEmpty()) {
            String fallback = content.trim();
            if (fallback.isEmpty()) {
                return List.of();
            }
            if (fallback.length() > MAX_CANDIDATE_CONTENT_LENGTH) {
                fallback = fallback.substring(0, MAX_CANDIDATE_CONTENT_LENGTH);
            }
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("candidateSource", "deterministic_fallback");
            metadata.put("extractionReason", "模型输出不可用，按日速记全文回退");
            candidates.add(MemoryCandidate.builder()
                    .tenantId(note.tenantId())
                    .sessionId(note.sessionId())
                    .domain(note.domain())
                    .type(MemoryType.FACT)
                    .classification(MemoryClassification.INTERNAL)
                    .content(fallback)
                    .confidence(0.5d)
                    .sourceNoteId(note.memoryId())
                    .metadata(metadata)
                    .build());
        }
        return List.copyOf(candidates);
    }

    private static String stripRolePrefix(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        for (String prefix : List.of("user:", "assistant:", "system:", "tool:", "用户:", "助手:")) {
            if (lower.startsWith(prefix)) {
                String remainder = line.substring(prefix.length()).trim();
                return remainder.isEmpty() ? null : remainder;
            }
        }
        return line;
    }

    private static MemoryType inferType(String line) {
        if (line.contains("偏好") || line.contains("喜欢") || line.contains("倾向")) {
            return MemoryType.PREFERENCE;
        }
        if (line.contains("预算") || line.contains("成本") || line.contains("费用")) {
            return MemoryType.BUDGET;
        }
        if (line.contains("风格") || line.contains("语气") || line.contains("格式")) {
            return MemoryType.STYLE;
        }
        return MemoryType.FACT;
    }

    // ------------------------------------------------------------------ 查询判决记录

    /** 全部判决记录（不可变快照），供审计追溯。 */
    public List<DreamingDecision> decisions() {
        return List.copyOf(allDecisions);
    }

    /** 按租户查询判决记录（不可变快照）。 */
    public List<DreamingDecision> decisionsForTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return List.of();
        }
        String tenant = tenantId.trim();
        return allDecisions.stream().filter(d -> tenant.equals(d.tenantId())).toList();
    }

    /** 按来源日速记查询判决记录（不可变快照）。 */
    public List<DreamingDecision> decisionsForNote(String noteId) {
        if (noteId == null || noteId.isBlank()) {
            return List.of();
        }
        String note = noteId.trim();
        return allDecisions.stream().filter(d -> note.equals(d.sourceNoteId())).toList();
    }

    public boolean isProcessed(String noteId) {
        return noteId != null && processedNoteIds.contains(noteId.trim());
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
