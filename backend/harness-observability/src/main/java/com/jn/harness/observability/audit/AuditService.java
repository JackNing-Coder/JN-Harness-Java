package com.jn.harness.observability.audit;

import com.jn.harness.common.context.ActorRole;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 只追加不可篡改的执行审计服务。无更新/删除入口；查询强制租户隔离，
 * 跨租户仅平台审计角色可访问且每次访问追加操作审计记录。
 */
public class AuditService {

    public static final String CATEGORY_PLAN = "PLAN";
    public static final String CATEGORY_MODEL_CALL = "MODEL_CALL";
    public static final String CATEGORY_TOOL_DECISION = "TOOL_DECISION";
    public static final String CATEGORY_TOOL_RESULT = "TOOL_RESULT";
    public static final String CATEGORY_EVIDENCE = "EVIDENCE";
    public static final String CATEGORY_APPROVAL = "APPROVAL";
    public static final String CATEGORY_CONCLUSION = "CONCLUSION";
    public static final String CATEGORY_CROSS_TENANT_ACCESS = "CROSS_TENANT_ACCESS";

    private final List<AuditRecord> records = new CopyOnWriteArrayList<>();
    private final Clock clock;

    public AuditService() {
        this(Clock.systemUTC());
    }

    public AuditService(Clock clock) {
        this.clock = clock;
    }

    public AuditRecord append(AuditRecord record) {
        AuditRecord toStore = new AuditRecord(
                record.id() == null ? "audit-" + UUID.randomUUID() : record.id(),
                record.executionId(), record.tenantId(), record.userId(), record.agentId(), record.traceId(),
                record.category(), record.logicalModel(), record.actualModel(), record.summary(),
                record.detail() == null ? Map.of() : Map.copyOf(record.detail()),
                record.evidenceIds() == null ? List.of() : List.copyOf(record.evidenceIds()),
                record.approver(), record.approvalDecision(), record.conclusion(),
                record.timestamp() == null ? Instant.now(clock) : record.timestamp());
        records.add(toStore);
        return toStore;
    }

    public AuditRecord appendSimple(String executionId, String tenantId, String userId, String agentId,
                                    String category, String summary, Map<String, Object> detail) {
        return append(new AuditRecord(null, executionId, tenantId, userId, agentId, null, category,
                null, null, summary, detail, List.of(), null, null, null, Instant.now(clock)));
    }

    /**
     * 按执行标识查询完整审计链路。租户用户仅可访问本租户记录；平台审计角色可跨租户访问并留痕。
     */
    public List<AuditRecord> queryByExecution(String executionId, String requesterTenant, ActorRole requesterRole,
                                              String requesterId) {
        List<AuditRecord> matched = records.stream()
                .filter(r -> !CATEGORY_CROSS_TENANT_ACCESS.equals(r.category()))
                .filter(r -> executionId != null && executionId.equals(r.executionId()))
                .sorted(Comparator.comparing(AuditRecord::timestamp))
                .toList();
        if (matched.isEmpty()) {
            return List.of();
        }
        boolean anyCrossTenant = matched.stream().anyMatch(r -> isCrossTenant(r.tenantId(), requesterTenant));
        if (anyCrossTenant && requesterRole != ActorRole.PLATFORM_AUDITOR) {
            throw new com.jn.harness.common.error.HarnessException(
                    com.jn.harness.common.error.ErrorCode.FORBIDDEN, "无权访问其他租户的执行审计记录");
        }
        if (anyCrossTenant) {
            List<String> accessedTenants = matched.stream().map(AuditRecord::tenantId)
                    .filter(t -> t != null).distinct().sorted().toList();
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("targetExecutionId", executionId);
            detail.put("auditor", requesterId == null ? "unknown" : requesterId);
            detail.put("accessedTenants", accessedTenants);
            append(new AuditRecord(null, executionId, requesterTenant, requesterId, null, null,
                    CATEGORY_CROSS_TENANT_ACCESS, null, null,
                    "平台审计角色跨租户查询执行审计链路", detail, List.of(), null, null, null,
                    Instant.now(clock)));
        }
        return matched;
    }

    private static boolean isCrossTenant(String recordTenant, String requesterTenant) {
        if (recordTenant == null) {
            return requesterTenant != null;
        }
        return !recordTenant.equals(requesterTenant);
    }

    /** 平台级查询：返回指定租户的全部审计记录（仅限内部/审计场景调用）。 */
    public List<AuditRecord> findAll() {
        return List.copyOf(records);
    }

    public List<AuditRecord> findByCategory(String category) {
        return records.stream().filter(r -> category.equals(r.category())).toList();
    }

    public List<AuditRecord> findByExecutionRaw(String executionId) {
        List<AuditRecord> result = new ArrayList<>();
        for (AuditRecord r : records) {
            if (executionId.equals(r.executionId())) {
                result.add(r);
            }
        }
        result.sort(Comparator.comparing(AuditRecord::timestamp));
        return result;
    }
}
