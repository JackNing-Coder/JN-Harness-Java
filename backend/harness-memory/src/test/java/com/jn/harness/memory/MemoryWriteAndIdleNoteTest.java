package com.jn.harness.memory;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.memory.local.LocalMemoryStore;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.service.MemoryService;
import com.jn.harness.memory.service.SessionIdleNoteService;
import com.jn.harness.memory.tools.MemoryRiskLevel;
import com.jn.harness.memory.tools.MemoryToolCall;
import com.jn.harness.memory.tools.MemoryToolCatalog;
import com.jn.harness.memory.tools.MemoryToolDefinition;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 阶段 6.2：显式 memory_add 写入校验与会话闲置自动生成 L1 日速记。 */
class MemoryWriteAndIdleNoteTest {

    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";
    private static final String SESSION_1 = "sess-1";
    private static final Instant NOW = Instant.parse("2026-03-10T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void memoryAddPersistsAtomicPreferenceAndCanBeRecalledByTenantDomainAndType() {
        LocalMemoryStore store = new LocalMemoryStore();
        MemoryService service = new MemoryService(store, FIXED_CLOCK);
        MemoryToolCatalog catalog = new MemoryToolCatalog(service);

        MemoryToolDefinition definition = catalog.find(MemoryToolCatalog.TOOL_MEMORY_ADD).orElseThrow();
        assertThat(definition.riskLevel()).isEqualTo(MemoryRiskLevel.L1);
        assertThat(definition.resourceScope()).isEqualTo("tenant");
        assertThat(definition.guardrails()).containsEntry("side_effect", "write")
                .containsEntry("requires_ticket", "false");

        MemoryToolCall call = new MemoryToolCall(TENANT_A, "u-1", "customer-followup",
                SESSION_1, "exec-1", "trace-1");
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("domain", "sales");
        args.put("type", "preference");
        args.put("classification", "confidential");
        args.put("content", "客户偏好季度汇总报告");
        args.put("confidence", 0.9d);
        args.put("metadata", Map.of("channel", "chat"));

        Object result = catalog.execute(MemoryToolCatalog.TOOL_MEMORY_ADD, args, call);

        @SuppressWarnings("unchecked")
        Map<String, Object> response = (Map<String, Object>) result;
        String memoryId = String.valueOf(response.get("memoryId"));
        assertThat(memoryId).startsWith("l2-");
        assertThat(response).containsEntry("tenantId", TENANT_A)
                .containsEntry("sessionId", SESSION_1)
                .containsEntry("domain", "sales")
                .containsEntry("layer", "L2")
                .containsEntry("type", "PREFERENCE")
                .containsEntry("classification", "CONFIDENTIAL")
                .containsEntry("content", "客户偏好季度汇总报告")
                .containsEntry("status", "ACTIVE")
                .containsEntry("source", "memory_add");

        // 合法写入落 L2 原子记忆库，可按租户、会话、业务域与类型召回
        MemoryRecord saved = store.findById(memoryId).orElseThrow();
        assertThat(saved.layer()).isEqualTo(MemoryLayer.L2);
        assertThat(saved.type()).isEqualTo(MemoryType.PREFERENCE);
        assertThat(saved.domain()).isEqualTo("sales");
        assertThat(saved.classification()).isEqualTo(MemoryClassification.CONFIDENTIAL);
        assertThat(saved.metadata()).containsEntry("channel", "chat");

        assertThat(service.locate(TENANT_A, SESSION_1, MemoryType.PREFERENCE))
                .extracting(MemoryRecord::memoryId).containsExactly(memoryId);
        assertThat(service.findByTenantAndType(TENANT_A, MemoryType.PREFERENCE))
                .extracting(MemoryRecord::memoryId).containsExactly(memoryId);
        assertThat(service.query(MemoryQuery.builder().tenantId(TENANT_A).domain("sales")
                .maxClassification(MemoryClassification.CONFIDENTIAL).build()))
                .extracting(MemoryRecord::memoryId).containsExactly(memoryId);

        // 跨租户不可召回；INTERNAL 密级上限不可见 CONFIDENTIAL 记忆
        assertThat(service.query(MemoryQuery.builder().tenantId(TENANT_B).build())).isEmpty();
        assertThat(service.query(MemoryQuery.builder().tenantId(TENANT_A)
                .maxClassification(MemoryClassification.INTERNAL).build())).isEmpty();
    }

    @Test
    void memoryAddRejectsMissingOrInvalidFieldsAndCrossTenantWrites() {
        LocalMemoryStore store = new LocalMemoryStore();
        MemoryService service = new MemoryService(store, FIXED_CLOCK);
        MemoryToolCatalog catalog = new MemoryToolCatalog(service);
        MemoryToolCall call = new MemoryToolCall(TENANT_A, "u-1", "customer-followup",
                SESSION_1, "exec-1", "trace-1");

        // 尝试写入其他租户
        Map<String, Object> crossTenant = validArgs();
        crossTenant.put("tenantId", TENANT_B);
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_ADD, crossTenant, call), "tenantId");

        Map<String, Object> blankDomain = validArgs();
        blankDomain.put("domain", "  ");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_ADD, blankDomain, call), "domain");

        Map<String, Object> missingType = validArgs();
        missingType.remove("type");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_ADD, missingType, call), "type");

        Map<String, Object> unknownType = validArgs();
        unknownType.put("type", "UNKNOWN_TYPE");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_ADD, unknownType, call), "type");

        Map<String, Object> nonAtomicType = validArgs();
        nonAtomicType.put("type", "DAILY_NOTE");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_ADD, nonAtomicType, call), "type");

        Map<String, Object> missingClassification = validArgs();
        missingClassification.remove("classification");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_ADD, missingClassification, call),
                "classification");

        Map<String, Object> invalidClassification = validArgs();
        invalidClassification.put("classification", "TOP_SECRET");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_ADD, invalidClassification, call),
                "classification");

        Map<String, Object> blankContent = validArgs();
        blankContent.put("content", " ");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_ADD, blankContent, call), "content");

        // 缺少租户上下文的调用在构造时即被拒绝
        assertValidation(() -> new MemoryToolCall(null, "u-1", "agent", SESSION_1, null, null), "tenantId");

        // 未注册工具标识
        assertThatThrownBy(() -> catalog.execute("unknown_tool", validArgs(), call))
                .isInstanceOfSatisfying(HarnessException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.TOOL_NOT_REGISTERED));

        assertThat(store.size()).isZero();
    }

    @Test
    void idleSessionAutomaticallyGeneratesL1DailyNoteWithSourceSession() {
        LocalMemoryStore store = new LocalMemoryStore();
        MemoryService service = new MemoryService(store, FIXED_CLOCK);
        SessionIdleNoteService idleService = new SessionIdleNoteService(service, FIXED_CLOCK,
                Duration.ofMinutes(30));

        idleService.recordActivity(TENANT_A, SESSION_1, "sales", "user", "请帮我整理客户 A 的偏好");
        idleService.recordActivity(TENANT_A, SESSION_1, "sales", "assistant",
                "已记录：偏好简洁结论，预算敏感");

        // 未达到闲置阈值：不生成速记
        assertThat(idleService.generateIdleNotes(NOW.plus(Duration.ofMinutes(10)))).isEmpty();
        assertThat(store.countByLayer()).containsEntry(MemoryLayer.L1, 0);

        // 达到闲置阈值：自动生成一条 L1 日速记并记录来源会话标识
        List<MemoryRecord> generated = idleService.generateIdleNotes(NOW.plus(Duration.ofMinutes(30)));
        assertThat(generated).hasSize(1);
        MemoryRecord note = generated.get(0);
        assertThat(note.layer()).isEqualTo(MemoryLayer.L1);
        assertThat(note.type()).isEqualTo(MemoryType.DAILY_NOTE);
        assertThat(note.tenantId()).isEqualTo(TENANT_A);
        assertThat(note.sessionId()).isEqualTo(SESSION_1);
        assertThat(note.sourceSessionId()).isEqualTo(SESSION_1);
        assertThat(note.source()).isEqualTo(SessionIdleNoteService.SOURCE_IDLE_NOTE);
        assertThat(note.domain()).isEqualTo("sales");
        assertThat(note.expiresAt()).isEqualTo(NOW.plus(Duration.ofDays(7)));
        assertThat(note.content()).contains("闲置自动速记")
                .contains("请帮我整理客户 A 的偏好")
                .contains("已记录：偏好简洁结论，预算敏感");
        assertThat(note.metadata()).containsEntry("sessionId", SESSION_1)
                .containsEntry("messageCount", 2)
                .containsEntry("idleThresholdSeconds", 1800L)
                .containsKey("lastActiveAt");

        // 可定位到新生成的日速记
        assertThat(store.findById(note.memoryId())).contains(note);
        assertThat(service.locate(TENANT_A, SESSION_1, MemoryType.DAILY_NOTE))
                .extracting(MemoryRecord::memoryId).containsExactly(note.memoryId());

        // 同一闲置周期不重复生成
        assertThat(idleService.generateIdleNotes(NOW.plus(Duration.ofHours(2)))).isEmpty();
        assertThat(store.countByLayer()).containsEntry(MemoryLayer.L1, 1);

        // 产生新活跃后再次闲置，生成新速记
        idleService.recordActivity(TENANT_A, SESSION_1, "sales", "user", "补充：客户希望周五前交付");
        List<MemoryRecord> second = idleService.generateIdleNotes(NOW.plus(Duration.ofMinutes(30)));
        assertThat(second).hasSize(1);
        assertThat(second.get(0).memoryId()).isNotEqualTo(note.memoryId());
        assertThat(second.get(0).content()).contains("补充：客户希望周五前交付");
        assertThat(store.countByLayer()).containsEntry(MemoryLayer.L1, 2);
    }

    private static Map<String, Object> validArgs() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("domain", "sales");
        args.put("type", "PREFERENCE");
        args.put("classification", "INTERNAL");
        args.put("content", "客户偏好简洁结论");
        return args;
    }

    private static void assertValidation(Runnable action, String field) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains(field);
                });
    }
}
