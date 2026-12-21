package com.jn.harness.app.console.journal;

import com.jn.harness.governance.model.DecisionContext;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 治理判定模拟日志：按租户保存判定元数据快照（不含任何明文凭据），
 * 每租户仅保留最近 100 条，线程安全；跨租户查询天然不可见。
 */
@Component
public class ConsoleDecisionJournal {

    public static final int MAX_RECORDS_PER_TENANT = 100;

    private final ConcurrentHashMap<String, Deque<DecisionRecord>> byTenant = new ConcurrentHashMap<>();

    /** 追加一条判定记录，超过每租户上限时淘汰最旧记录。 */
    public DecisionRecord append(DecisionRecord record) {
        if (record == null || record.tenantId() == null || record.tenantId().isBlank()) {
            throw new IllegalArgumentException("判定记录缺少租户标识");
        }
        Deque<DecisionRecord> records = byTenant.computeIfAbsent(record.tenantId(), key -> new ArrayDeque<>());
        synchronized (records) {
            records.addLast(record);
            while (records.size() > MAX_RECORDS_PER_TENANT) {
                records.removeFirst();
            }
        }
        return record;
    }

    /** 按租户列出判定记录（最新在前）。 */
    public List<DecisionRecord> listForTenant(String tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        Deque<DecisionRecord> records = byTenant.get(tenantId);
        if (records == null) {
            return List.of();
        }
        synchronized (records) {
            List<DecisionRecord> result = new ArrayList<>(records.size());
            Iterator<DecisionRecord> iterator = records.descendingIterator();
            while (iterator.hasNext()) {
                result.add(iterator.next());
            }
            return List.copyOf(result);
        }
    }

    /** 按租户查询单条判定记录，其他租户的记录视为不存在。 */
    public Optional<DecisionRecord> find(String tenantId, String decisionId) {
        if (tenantId == null || decisionId == null) {
            return Optional.empty();
        }
        Deque<DecisionRecord> records = byTenant.get(tenantId);
        if (records == null) {
            return Optional.empty();
        }
        synchronized (records) {
            for (DecisionRecord record : records) {
                if (decisionId.equals(record.decisionId())) {
                    return Optional.of(record);
                }
            }
        }
        return Optional.empty();
    }

    public int countForTenant(String tenantId) {
        if (tenantId == null) {
            return 0;
        }
        Deque<DecisionRecord> records = byTenant.get(tenantId);
        if (records == null) {
            return 0;
        }
        synchronized (records) {
            return records.size();
        }
    }

    public int countAll() {
        int total = 0;
        for (Deque<DecisionRecord> records : byTenant.values()) {
            synchronized (records) {
                total += records.size();
            }
        }
        return total;
    }

    /** 判定上下文快照：变更窗口、污点、工单、配额与审批任务标识。 */
    public record ContextSnapshot(
            boolean changeWindowFrozen,
            boolean tainted,
            String ticketId,
            long quotaRemaining,
            String approvalTaskId,
            String declaredAction,
            String expectedToolFingerprint) {

        public static ContextSnapshot from(DecisionContext context) {
            return new ContextSnapshot(
                    context.changeWindowFrozen(),
                    context.tainted(),
                    context.ticketId(),
                    context.quotaRemaining(),
                    context.approvalTaskId(),
                    context.declaredAction(),
                    context.expectedToolFingerprint());
        }
    }

    /** 单环归一化状态：环名与状态（PASSED/SHORT_CIRCUITED/NOT_EXECUTED）。 */
    public record RingStep(String ring, String status) {
    }

    /** 判定记录：判定标识、工具、参数摘要、主体/上下文快照、效应、命中环、错误码、八环归一化明细与时间。 */
    public record DecisionRecord(
            String decisionId,
            String tenantId,
            String toolId,
            String paramsDigest,
            SubjectSnapshot subject,
            ContextSnapshot context,
            String effect,
            String conclusion,
            String derivedAction,
            String riskLevel,
            String reason,
            String hitRing,
            String hitRuleId,
            String denyRuleId,
            String errorCode,
            List<RingStep> ringTrace,
            String credentialId,
            String approvalTaskId,
            String traceId,
            String executionId,
            Instant createdAt) {

        public DecisionRecord {
            ringTrace = ringTrace == null ? List.of() : List.copyOf(ringTrace);
        }
    }
}
