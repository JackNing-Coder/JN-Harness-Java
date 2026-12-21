package com.jn.harness.memory;

import com.jn.harness.memory.local.LocalMemoryStore;
import com.jn.harness.memory.model.MemoryCandidate;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.model.MemoryWriteRequest;
import com.jn.harness.memory.port.MemoryReflectionModel;
import com.jn.harness.memory.service.ConflictAction;
import com.jn.harness.memory.service.ConflictDecision;
import com.jn.harness.memory.service.ConflictResolver;
import com.jn.harness.memory.service.DecisionSource;
import com.jn.harness.memory.service.DreamingDecision;
import com.jn.harness.memory.service.DreamingPipeline;
import com.jn.harness.memory.service.DreamingRunResult;
import com.jn.harness.memory.service.MemoryService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** 阶段 6.3：DreamingPipeline 与 ConflictResolver 的结构化判决、确定性退化与判决可追溯。 */
class DreamingPipelineTest {

    private static final String TENANT_A = "tenant-a";
    private static final String SESSION_1 = "sess-1";
    private static final Instant NOW = Instant.parse("2026-03-10T22:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void dreamingPipelineAddsCandidateAndRecordsTraceableDecision() {
        LocalMemoryStore store = new LocalMemoryStore();
        MemoryService service = new MemoryService(store, FIXED_CLOCK);
        ScriptedModel model = new ScriptedModel();
        DreamingPipeline pipeline = new DreamingPipeline(service, model, FIXED_CLOCK);

        MemoryRecord note = service.appendDailyNote(TENANT_A, SESSION_1, "sales",
                "会话 sess-1 闲置自动速记（共 1 条消息）：\nuser: 客户偏好季度汇总报告",
                "idle_note", SESSION_1, Map.of());
        model.extraction = () -> "{\"candidates\":[{\"content\":\"客户偏好季度汇总报告\","
                + "\"type\":\"PREFERENCE\",\"classification\":\"INTERNAL\",\"confidence\":0.9,"
                + "\"rationale\":\"客户明确表达\"}]}";
        model.decision = candidate -> "{\"action\":\"ADD\",\"confidence\":0.92,"
                + "\"rationale\":\"候选为新的客户偏好信息\"}";

        DreamingRunResult result = pipeline.runForTenant(TENANT_A, NOW);

        assertThat(result.notesProcessed()).isEqualTo(1);
        assertThat(result.processedNoteIds()).containsExactly(note.memoryId());
        assertThat(result.createdMemoryIds()).hasSize(1);
        assertThat(result.removedMemoryIds()).isEmpty();
        assertThat(result.skippedCount()).isZero();
        assertThat(result.decisions()).hasSize(1);

        DreamingDecision decision = result.decisions().get(0);
        assertThat(decision.decisionId()).startsWith("dream-");
        assertThat(decision.tenantId()).isEqualTo(TENANT_A);
        assertThat(decision.domain()).isEqualTo("sales");
        assertThat(decision.sourceNoteId()).isEqualTo(note.memoryId());
        assertThat(decision.candidateFingerprint())
                .isEqualTo(MemoryCandidate.fingerprintOf("客户偏好季度汇总报告"));
        assertThat(decision.decision().action()).isEqualTo(ConflictAction.ADD);
        assertThat(decision.decision().source()).isEqualTo(DecisionSource.MODEL);
        assertThat(decision.decision().rationale()).isEqualTo("候选为新的客户偏好信息");
        assertThat(decision.decision().confidence()).isEqualTo(0.92);
        assertThat(decision.decision().rawModelOutput()).contains("ADD");
        assertThat(decision.decision().fallbackReason()).isNull();
        assertThat(decision.appliedMemoryId()).isEqualTo(result.createdMemoryIds().get(0));

        Map<String, Object> audit = decision.toAuditMap();
        assertThat(audit).containsEntry("action", "ADD")
                .containsEntry("source", "MODEL")
                .containsEntry("sourceNoteId", note.memoryId())
                .containsEntry("decisionId", decision.decisionId());

        MemoryRecord saved = store.findById(decision.appliedMemoryId()).orElseThrow();
        assertThat(saved.layer()).isEqualTo(MemoryLayer.L2);
        assertThat(saved.type()).isEqualTo(MemoryType.PREFERENCE);
        assertThat(saved.classification()).isEqualTo(MemoryClassification.INTERNAL);
        assertThat(saved.content()).isEqualTo("客户偏好季度汇总报告");
        assertThat(saved.source()).isEqualTo("dreaming");
        assertThat(saved.domain()).isEqualTo("sales");
        assertThat(saved.confidence()).isEqualTo(0.9);
        assertThat(saved.metadata()).containsEntry("sourceNoteId", note.memoryId())
                .containsEntry("decisionId", decision.decisionId())
                .containsEntry("decisionSource", "MODEL")
                .containsEntry("candidateFingerprint", decision.candidateFingerprint());

        // 已消费的日速记不重复处理
        DreamingRunResult secondRun = pipeline.runForTenant(TENANT_A, NOW);
        assertThat(secondRun.notesProcessed()).isZero();
        assertThat(secondRun.decisions()).isEmpty();
        assertThat(store.countByLayer()).containsEntry(MemoryLayer.L2, 1);
        assertThat(pipeline.isProcessed(note.memoryId())).isTrue();
        assertThat(pipeline.decisions()).hasSize(1);
        assertThat(pipeline.decisionsForTenant(TENANT_A)).hasSize(1);
        assertThat(pipeline.decisionsForNote(note.memoryId())).hasSize(1);
    }

    @Test
    void conflictResolverSkipsDuplicateCandidateAndKeepsExistingMemory() {
        LocalMemoryStore store = new LocalMemoryStore();
        MemoryService service = new MemoryService(store, FIXED_CLOCK);
        ScriptedModel model = new ScriptedModel();
        DreamingPipeline pipeline = new DreamingPipeline(service, model, FIXED_CLOCK);

        MemoryRecord existing = service.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(TENANT_A).domain("sales").type(MemoryType.PREFERENCE)
                .classification(MemoryClassification.INTERNAL).content("客户偏好季度汇总报告").build());
        MemoryRecord note = service.appendDailyNote(TENANT_A, SESSION_1, "sales",
                "user: 客户偏好季度汇总报告", "idle_note", SESSION_1, Map.of());

        model.extraction = () -> "{\"candidates\":[{\"content\":\"客户偏好季度汇总报告\","
                + "\"type\":\"PREFERENCE\",\"classification\":\"INTERNAL\",\"confidence\":0.9}]}";
        model.decision = candidate -> "{\"action\":\"SKIP\",\"targetMemoryId\":\"" + existing.memoryId()
                + "\",\"confidence\":0.95,\"rationale\":\"与已有记忆重复\"}";

        DreamingRunResult result = pipeline.runForTenant(TENANT_A, NOW);

        assertThat(result.createdMemoryIds()).isEmpty();
        assertThat(result.skippedCount()).isEqualTo(1);
        DreamingDecision decision = result.decisions().get(0);
        assertThat(decision.decision().action()).isEqualTo(ConflictAction.SKIP);
        assertThat(decision.decision().source()).isEqualTo(DecisionSource.MODEL);
        assertThat(decision.decision().targetMemoryId()).isEqualTo(existing.memoryId());
        assertThat(decision.decision().rationale()).isEqualTo("与已有记忆重复");
        assertThat(decision.appliedMemoryId()).isEqualTo(existing.memoryId());

        // 不重复写入且保留原有记忆
        assertThat(store.countByLayer()).containsEntry(MemoryLayer.L2, 1);
        MemoryRecord retained = store.findById(existing.memoryId()).orElseThrow();
        assertThat(retained.active()).isTrue();
        assertThat(service.findByTenantAndType(TENANT_A, MemoryType.PREFERENCE))
                .extracting(MemoryRecord::memoryId).containsExactly(existing.memoryId());

        // 重复守卫：即便模型返回高置信 ADD，对重复候选也必须退化为 SKIP
        ConflictResolver resolver = new ConflictResolver(model, FIXED_CLOCK);
        model.decision = candidate -> "{\"action\":\"ADD\",\"confidence\":0.99,\"rationale\":\"重复也要新增\"}";
        MemoryCandidate duplicateCandidate = MemoryCandidate.builder()
                .tenantId(TENANT_A).domain("sales").type(MemoryType.PREFERENCE)
                .classification(MemoryClassification.INTERNAL).content("客户偏好季度汇总报告")
                .confidence(0.95).sourceNoteId(note.memoryId()).build();
        ConflictDecision guarded = resolver.resolve(duplicateCandidate, List.of(retained));
        assertThat(guarded.action()).isEqualTo(ConflictAction.SKIP);
        assertThat(guarded.source()).isEqualTo(DecisionSource.FALLBACK);
        assertThat(guarded.targetMemoryId()).isEqualTo(existing.memoryId());
        assertThat(guarded.fallbackReason()).contains("重复");
        assertThat(guarded.rationale()).contains("重复守卫");
        assertThat(guarded.rawModelOutput()).contains("ADD");
    }

    @Test
    void conflictResolverRemovesOutdatedMemoryWhenModelProvidesBasis() {
        LocalMemoryStore store = new LocalMemoryStore();
        MemoryService service = new MemoryService(store, FIXED_CLOCK);
        ScriptedModel model = new ScriptedModel();
        DreamingPipeline pipeline = new DreamingPipeline(service, model, FIXED_CLOCK);

        MemoryRecord outdated = service.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(TENANT_A).domain("sales").type(MemoryType.PREFERENCE)
                .classification(MemoryClassification.INTERNAL).content("客户偏好季度汇总报告")
                .confidence(0.8).build());
        MemoryRecord note = service.appendDailyNote(TENANT_A, SESSION_1, "sales",
                "user: 客户已改为年度报告偏好", "idle_note", SESSION_1, Map.of());

        model.extraction = () -> "{\"candidates\":[{\"content\":\"客户偏好年度报告\","
                + "\"type\":\"PREFERENCE\",\"classification\":\"INTERNAL\",\"confidence\":0.9,"
                + "\"replacementOf\":\"" + outdated.memoryId() + "\"}]}";
        model.decision = candidate -> "{\"action\":\"REMOVE\",\"targetMemoryId\":\"" + outdated.memoryId()
                + "\",\"confidence\":0.9,\"rationale\":\"客户需求已由季度报告变更为年度报告，旧偏好已过时\"}";

        DreamingRunResult result = pipeline.runForTenant(TENANT_A, NOW);

        assertThat(result.createdMemoryIds()).isEmpty();
        assertThat(result.removedMemoryIds()).containsExactly(outdated.memoryId());
        DreamingDecision decision = result.decisions().get(0);
        assertThat(decision.decision().action()).isEqualTo(ConflictAction.REMOVE);
        assertThat(decision.decision().source()).isEqualTo(DecisionSource.MODEL);
        assertThat(decision.decision().targetMemoryId()).isEqualTo(outdated.memoryId());
        assertThat(decision.decision().rationale()).contains("旧偏好已过时");
        assertThat(decision.appliedMemoryId()).isEqualTo(outdated.memoryId());

        // 旧记忆被标记失效但保留记录用于追溯，默认查询不可见
        MemoryRecord removed = store.findById(outdated.memoryId()).orElseThrow();
        assertThat(removed.active()).isFalse();
        assertThat(service.findByTenantAndType(TENANT_A, MemoryType.PREFERENCE)).isEmpty();
        assertThat(service.query(MemoryQuery.builder().tenantId(TENANT_A).includeInactive(true).build()))
                .extracting(MemoryRecord::memoryId).contains(outdated.memoryId());

        // 高置信记忆不得被低置信候选无依据覆盖：模型 REMOVE 退化为确定性 ADD
        MemoryRecord highConfidence = service.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(TENANT_A).domain("sales").type(MemoryType.FACT)
                .classification(MemoryClassification.INTERNAL).content("核心偏好：绝不外发原始数据")
                .confidence(0.95).build());
        ConflictResolver resolver = new ConflictResolver(model, FIXED_CLOCK);
        model.decision = candidate -> "{\"action\":\"REMOVE\",\"targetMemoryId\":\"" + highConfidence.memoryId()
                + "\",\"confidence\":0.9,\"rationale\":\"试图移除高置信核心偏好\"}";
        MemoryCandidate weakCandidate = MemoryCandidate.builder()
                .tenantId(TENANT_A).domain("sales").type(MemoryType.FACT)
                .classification(MemoryClassification.INTERNAL).content("低置信候选内容")
                .confidence(0.4).sourceNoteId(note.memoryId()).build();
        ConflictDecision protectedDecision = resolver.resolve(weakCandidate, List.of(highConfidence));
        assertThat(protectedDecision.action()).isEqualTo(ConflictAction.ADD);
        assertThat(protectedDecision.source()).isEqualTo(DecisionSource.FALLBACK);
        assertThat(protectedDecision.fallbackReason()).contains("高置信");
        assertThat(store.findById(highConfidence.memoryId()).orElseThrow().active()).isTrue();
    }

    @Test
    void dreamingPipelineFallsBackToDeterministicRulesOnModelFailureOrLowConfidence() {
        LocalMemoryStore store = new LocalMemoryStore();
        MemoryService service = new MemoryService(store, FIXED_CLOCK);
        ScriptedModel model = new ScriptedModel();
        DreamingPipeline pipeline = new DreamingPipeline(service, model, FIXED_CLOCK);

        // 1) 模型输出非法 JSON 且判决调用异常：抽取与判决均走确定性退化规则，产生两个 ADD
        model.extraction = () -> "not-json-output";
        model.throwOnDecision = true;
        MemoryRecord noteA = service.appendDailyNote(TENANT_A, SESSION_1, "sales",
                "会话 sess-1 闲置自动速记（共 2 条消息）：\nuser: 客户偏好简洁结论\nassistant: 预算控制在十万以内",
                "idle_note", SESSION_1, Map.of());

        DreamingRunResult resultA = pipeline.runForTenant(TENANT_A, NOW);
        assertThat(resultA.createdMemoryIds()).hasSize(2);
        assertThat(resultA.decisions()).hasSize(2);
        assertThat(resultA.decisions()).allSatisfy(d -> {
            assertThat(d.decision().action()).isEqualTo(ConflictAction.ADD);
            assertThat(d.decision().source()).isEqualTo(DecisionSource.FALLBACK);
            assertThat(d.decision().fallbackReason()).contains("模型调用异常");
            assertThat(d.decision().rationale()).contains("确定性退化规则");
            assertThat(d.decision().rawModelOutput()).isNull();
        });
        MemoryRecord preference = service.findByTenantAndType(TENANT_A, MemoryType.PREFERENCE).get(0);
        MemoryRecord budget = service.findByTenantAndType(TENANT_A, MemoryType.BUDGET).get(0);
        assertThat(preference.content()).isEqualTo("客户偏好简洁结论");
        assertThat(preference.metadata()).containsEntry("candidateSource", "deterministic_fallback");
        assertThat(budget.content()).isEqualTo("预算控制在十万以内");

        // 2) 低置信度模型判决：对重复候选退化 SKIP，保留原有记忆
        model.throwOnDecision = false;
        model.extraction = () -> "{\"candidates\":[{\"content\":\"客户偏好简洁结论\","
                + "\"type\":\"PREFERENCE\",\"classification\":\"INTERNAL\",\"confidence\":0.9}]}";
        model.decision = candidate -> "{\"action\":\"ADD\",\"confidence\":0.2,\"rationale\":\"不太确定\"}";
        MemoryRecord noteB = service.appendDailyNote(TENANT_A, SESSION_1, "sales",
                "user: 客户偏好简洁结论", "idle_note", SESSION_1, Map.of());

        DreamingRunResult resultB = pipeline.runForTenant(TENANT_A, NOW);
        assertThat(resultB.createdMemoryIds()).isEmpty();
        assertThat(resultB.skippedCount()).isEqualTo(1);
        DreamingDecision skip = resultB.decisions().get(0);
        assertThat(skip.decision().action()).isEqualTo(ConflictAction.SKIP);
        assertThat(skip.decision().source()).isEqualTo(DecisionSource.FALLBACK);
        assertThat(skip.decision().targetMemoryId()).isEqualTo(preference.memoryId());
        assertThat(skip.decision().fallbackReason()).contains("置信度过低");
        assertThat(skip.decision().rawModelOutput()).contains("不太确定");
        assertThat(store.countByLayer()).containsEntry(MemoryLayer.L2, 2);

        // 3) 模型判决输出非法 JSON：显式替代标记退化为 REMOVE，标记旧预算记忆失效
        model.extraction = () -> "{\"candidates\":[{\"content\":\"预算调整为二十万以内\","
                + "\"type\":\"BUDGET\",\"classification\":\"INTERNAL\",\"confidence\":0.85,"
                + "\"replacementOf\":\"" + budget.memoryId() + "\"}]}";
        model.decision = candidate -> "oops-not-json";
        MemoryRecord noteC = service.appendDailyNote(TENANT_A, SESSION_1, "sales",
                "user: 预算调整为二十万以内", "idle_note", SESSION_1, Map.of());

        DreamingRunResult resultC = pipeline.runForTenant(TENANT_A, NOW);
        assertThat(resultC.createdMemoryIds()).isEmpty();
        assertThat(resultC.removedMemoryIds()).containsExactly(budget.memoryId());
        DreamingDecision remove = resultC.decisions().get(0);
        assertThat(remove.decision().action()).isEqualTo(ConflictAction.REMOVE);
        assertThat(remove.decision().source()).isEqualTo(DecisionSource.FALLBACK);
        assertThat(remove.decision().targetMemoryId()).isEqualTo(budget.memoryId());
        assertThat(remove.decision().fallbackReason()).contains("解析失败");
        assertThat(remove.decision().rawModelOutput()).isEqualTo("oops-not-json");
        assertThat(store.findById(budget.memoryId()).orElseThrow().active()).isFalse();
        assertThat(service.findByTenantAndLayer(TENANT_A, MemoryLayer.L2))
                .extracting(MemoryRecord::memoryId).containsExactly(preference.memoryId());
        assertThat(service.query(MemoryQuery.builder().tenantId(TENANT_A)
                .layer(MemoryLayer.L2).includeInactive(true).build())).hasSize(2);

        // 全部判决记录可追溯：包含来源日速记、指纹、依据、来源与退化原因
        assertThat(pipeline.decisions()).hasSize(4);
        assertThat(pipeline.decisionsForTenant(TENANT_A)).hasSize(4);
        assertThat(pipeline.decisionsForNote(noteA.memoryId())).hasSize(2);
        assertThat(pipeline.decisionsForNote(noteB.memoryId())).hasSize(1);
        assertThat(pipeline.decisionsForNote(noteC.memoryId())).hasSize(1);
        assertThat(pipeline.decisions()).allSatisfy(d -> {
            assertThat(d.decisionId()).startsWith("dream-");
            assertThat(d.candidateFingerprint()).isEqualTo(d.candidate().fingerprint());
            assertThat(d.decision().rationale()).isNotBlank();
            assertThat(d.sourceNoteId()).isNotBlank();
        });
        assertThat(pipeline.decisions().get(0).toAuditMap())
                .containsEntry("source", "FALLBACK")
                .containsKey("fallbackReason");
    }

    private static final class ScriptedModel implements MemoryReflectionModel {
        private Supplier<String> extraction = () -> "";
        private Function<MemoryCandidate, String> decision = candidate -> "";
        private boolean throwOnDecision;

        @Override
        public String extractCandidates(String tenantId, String domain, String noteContent,
                                        List<MemoryRecord> existingMemories) {
            return extraction.get();
        }

        @Override
        public String decideConflict(String tenantId, String domain, MemoryCandidate candidate,
                                     List<MemoryRecord> existingMemories) {
            if (throwOnDecision) {
                throw new IllegalStateException("模型服务不可用");
            }
            return decision.apply(candidate);
        }
    }
}
