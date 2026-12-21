package com.jn.harness.memory;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.memory.local.LocalMemoryStore;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.model.MemoryStatus;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.model.MemoryWriteRequest;
import com.jn.harness.memory.service.L1ExpiryCleanupTask;
import com.jn.harness.memory.service.MemoryService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 阶段 6.1：L0-L3 四层存储模型、租户/会话/类型定位查询与 L1 七天过期清理。 */
class MemoryLayerStorageTest {

    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";
    private static final String SESSION_1 = "sess-1";
    private static final Instant NOW = Instant.parse("2026-03-10T08:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void writesAndLocatesFourMemoryLayersByTenantSessionAndType() {
        LocalMemoryStore store = new LocalMemoryStore();
        MemoryService service = new MemoryService(store, FIXED_CLOCK);

        MemoryRecord l0 = service.saveCheckpoint(TENANT_A, SESSION_1, "sales",
                "用户: 请生成客户 A 的跟进方案\n助手: 已输出三阶段跟进计划", Map.of("turn", 2));
        MemoryRecord l1 = service.appendDailyNote(TENANT_A, SESSION_1, "sales",
                "偏好: 客户偏好简洁结论", "idle_note", SESSION_1, Map.of("date", "2026-03-10"));
        MemoryRecord l2 = service.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(TENANT_A).sessionId(SESSION_1).domain("sales")
                .type(MemoryType.PREFERENCE).classification(MemoryClassification.CONFIDENTIAL)
                .content("客户偏好季度汇总报告").build());
        MemoryRecord l3 = service.saveProfile(TENANT_A, null, "sales",
                "客户 A：重视交付时效，预算敏感", MemoryClassification.INTERNAL, MemoryType.PROFILE,
                Map.of("agentId", "customer-followup"));

        assertThat(l0.layer()).isEqualTo(MemoryLayer.L0);
        assertThat(l0.type()).isEqualTo(MemoryType.CONVERSATION_CHECKPOINT);
        assertThat(l0.expiresAt()).isNull();
        assertThat(l1.layer()).isEqualTo(MemoryLayer.L1);
        assertThat(l1.type()).isEqualTo(MemoryType.DAILY_NOTE);
        assertThat(l1.expiresAt()).isEqualTo(NOW.plus(Duration.ofDays(7)));
        assertThat(l1.sourceSessionId()).isEqualTo(SESSION_1);
        assertThat(l2.layer()).isEqualTo(MemoryLayer.L2);
        assertThat(l2.type()).isEqualTo(MemoryType.PREFERENCE);
        assertThat(l2.expiresAt()).isNull();
        assertThat(l3.layer()).isEqualTo(MemoryLayer.L3);
        assertThat(l3.type()).isEqualTo(MemoryType.PROFILE);
        assertThat(l3.expiresAt()).isNull();

        // 四层分别存储，可凭租户、会话与记忆类型定位
        assertThat(service.findById(l0.memoryId())).contains(l0);
        assertThat(service.findById(l1.memoryId())).contains(l1);
        assertThat(service.findById(l2.memoryId())).contains(l2);
        assertThat(service.findById(l3.memoryId())).contains(l3);
        assertThat(store.countByLayer()).containsEntry(MemoryLayer.L0, 1)
                .containsEntry(MemoryLayer.L1, 1).containsEntry(MemoryLayer.L2, 1)
                .containsEntry(MemoryLayer.L3, 1);

        // 按租户+会话定位：包含绑定该会话的 L0/L1/L2，不包含租户级 L3 画像
        List<MemoryRecord> sessionRecords = service.findByTenantAndSession(TENANT_A, SESSION_1);
        assertThat(sessionRecords).extracting(MemoryRecord::memoryId)
                .containsExactlyInAnyOrder(l0.memoryId(), l1.memoryId(), l2.memoryId());
        assertThat(sessionRecords).allMatch(r -> r.tenantId().equals(TENANT_A));

        // 按类型定位
        assertThat(service.findByTenantAndType(TENANT_A, MemoryType.PREFERENCE))
                .extracting(MemoryRecord::memoryId).containsExactly(l2.memoryId());
        assertThat(service.findByTenantAndLayer(TENANT_A, MemoryLayer.L3))
                .extracting(MemoryRecord::memoryId).containsExactly(l3.memoryId());
        assertThat(service.locate(TENANT_A, SESSION_1, MemoryType.DAILY_NOTE))
                .extracting(MemoryRecord::memoryId).containsExactly(l1.memoryId());

        // 跨租户隔离：租户 B 查不到租户 A 的任何层记录
        assertThat(service.query(MemoryQuery.builder().tenantId(TENANT_B).build())).isEmpty();
        assertThat(store.count(MemoryQuery.builder().tenantId(TENANT_A).build())).isEqualTo(4);

        // 密级过滤：INTERNAL 上限看不到 CONFIDENTIAL 原子记忆
        assertThat(service.query(MemoryQuery.builder().tenantId(TENANT_A)
                .maxClassification(MemoryClassification.INTERNAL).build()))
                .extracting(MemoryRecord::memoryId)
                .doesNotContain(l2.memoryId()).contains(l0.memoryId(), l1.memoryId(), l3.memoryId());

        // 标记失效后默认查询不可见，includeInactive 可追溯
        assertThat(store.findById(l2.memoryId())).isPresent();
        MemoryRecord inactive = service.markInactive(l2.memoryId(), NOW.plusSeconds(60)).orElseThrow();
        assertThat(inactive.status()).isEqualTo(MemoryStatus.INACTIVE);
        assertThat(service.findByTenantAndType(TENANT_A, MemoryType.PREFERENCE)).isEmpty();
        assertThat(service.query(MemoryQuery.builder().tenantId(TENANT_A).includeInactive(true).build()))
                .extracting(MemoryRecord::memoryId).contains(l2.memoryId());
    }

    @Test
    void l1ExpiryCleanupDeletesOnlyExpiredDailyNotesAndLeavesOtherLayersIntact() {
        LocalMemoryStore store = new LocalMemoryStore();
        MemoryService service = new MemoryService(store, FIXED_CLOCK);

        // 已过期日速记（写入时间早于 7 天）
        MemoryRecord expiredNote = service.save(MemoryRecord.builder()
                .memoryId("l1-expired").tenantId(TENANT_A).sessionId(SESSION_1).domain("sales")
                .layer(MemoryLayer.L1).type(MemoryType.DAILY_NOTE)
                .classification(MemoryClassification.INTERNAL).content("过期日速记")
                .source("idle_note").sourceSessionId(SESSION_1)
                .createdAt(NOW.minus(Duration.ofDays(8))).updatedAt(NOW.minus(Duration.ofDays(8)))
                .expiresAt(NOW.minus(Duration.ofDays(1))).build());
        MemoryRecord freshNote = service.appendDailyNote(TENANT_A, SESSION_1, "sales",
                "未过期日速记", "idle_note", SESSION_1, Map.of());
        MemoryRecord l0 = service.saveCheckpoint(TENANT_A, SESSION_1, "sales", "原始会话内容", Map.of());
        MemoryRecord l2 = service.saveAtomic(MemoryWriteRequest.of(TENANT_A, "sales",
                MemoryType.FACT, MemoryClassification.INTERNAL, "原子记忆内容"));
        MemoryRecord l3 = service.saveProfile(TENANT_A, null, "sales", "租户画像内容",
                MemoryClassification.INTERNAL, MemoryType.PROFILE, Map.of());

        L1ExpiryCleanupTask task = new L1ExpiryCleanupTask(store, FIXED_CLOCK);
        // 未到过期时间（expiresAt=NOW-1d 尚未越过）执行：无删除
        L1ExpiryCleanupTask.CleanupOutcome beforeExpiry = task.run(NOW.minus(Duration.ofHours(25)));
        assertThat(beforeExpiry.deletedCount()).isZero();
        assertThat(store.findById(expiredNote.memoryId())).isPresent();

        // 到达 NOW 时：仅删除已过期的 L1 记录
        L1ExpiryCleanupTask.CleanupOutcome outcome = task.run(NOW);
        assertThat(outcome.deletedCount()).isEqualTo(1);
        assertThat(outcome.deletedMemoryIds()).containsExactly("l1-expired");
        assertThat(store.findById("l1-expired")).isEmpty();

        // 未过期 L1 与 L0/L2/L3 均不受影响
        assertThat(store.findById(freshNote.memoryId())).isPresent();
        assertThat(store.findById(l0.memoryId())).isPresent();
        assertThat(store.findById(l2.memoryId())).isPresent();
        assertThat(store.findById(l3.memoryId())).isPresent();
        assertThat(store.countByLayer()).containsEntry(MemoryLayer.L0, 1)
                .containsEntry(MemoryLayer.L1, 1).containsEntry(MemoryLayer.L2, 1)
                .containsEntry(MemoryLayer.L3, 1);

        // 再过 7 天后 freshNote 过期，清理仅删除它
        L1ExpiryCleanupTask.CleanupOutcome later = task.run(NOW.plus(Duration.ofDays(8)));
        assertThat(later.deletedCount()).isEqualTo(1);
        assertThat(later.deletedMemoryIds()).containsExactly(freshNote.memoryId());
        assertThat(store.countByLayer()).containsEntry(MemoryLayer.L0, 1)
                .containsEntry(MemoryLayer.L1, 0).containsEntry(MemoryLayer.L2, 1)
                .containsEntry(MemoryLayer.L3, 1);
    }

    @Test
    void memoryWriteValidationRejectsMissingTenantDomainTypeOrClassification() {
        LocalMemoryStore store = new LocalMemoryStore();
        MemoryService service = new MemoryService(store, FIXED_CLOCK);

        assertValidation(() -> service.saveAtomic(MemoryWriteRequest.of(null, "sales",
                MemoryType.PREFERENCE, MemoryClassification.INTERNAL, "内容")), "tenantId");
        assertValidation(() -> service.saveAtomic(MemoryWriteRequest.of("  ", "sales",
                MemoryType.PREFERENCE, MemoryClassification.INTERNAL, "内容")), "tenantId");
        assertValidation(() -> service.saveAtomic(MemoryWriteRequest.of(TENANT_A, "",
                MemoryType.PREFERENCE, MemoryClassification.INTERNAL, "内容")), "domain");
        assertValidation(() -> service.saveAtomic(MemoryWriteRequest.of(TENANT_A, "sales",
                null, MemoryClassification.INTERNAL, "内容")), "type");
        assertValidation(() -> service.saveAtomic(MemoryWriteRequest.of(TENANT_A, "sales",
                MemoryType.PREFERENCE, null, "内容")), "classification");
        assertValidation(() -> service.saveAtomic(MemoryWriteRequest.of(TENANT_A, "sales",
                MemoryType.DAILY_NOTE, MemoryClassification.INTERNAL, "内容")), "type");
        assertValidation(() -> service.saveAtomic(MemoryWriteRequest.of(TENANT_A, "sales",
                "NOT_A_TYPE", MemoryClassification.INTERNAL, "内容")), "type");
        assertValidation(() -> service.saveAtomic(MemoryWriteRequest.of(TENANT_A, "sales",
                MemoryType.PREFERENCE, "TOP_SECRET", "内容")), "classification");
        assertValidation(() -> service.saveAtomic(MemoryWriteRequest.of(TENANT_A, "sales",
                MemoryType.PREFERENCE, MemoryClassification.INTERNAL, " ")), "content");
        assertThat(store.size()).isZero();
    }

    private static void assertValidation(Runnable action, String field) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains(field);
                });
    }
}
