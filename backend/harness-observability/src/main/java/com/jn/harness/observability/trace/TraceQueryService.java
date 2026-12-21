package com.jn.harness.observability.trace;

import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 全链路追踪查询服务，提供 trace 树还原与租户隔离校验。 */
public class TraceQueryService {

    private final SpanStore spanStore;
    private final AuditService auditService;

    public TraceQueryService(SpanStore spanStore, AuditService auditService) {
        this.spanStore = spanStore;
        this.auditService = auditService;
    }

    public record TraceTree(String traceId, List<SpanRecord> spans, String rootSpanId, long totalDurationMs) {
        public boolean isComplete() {
            return !spans.isEmpty() && spans.stream().anyMatch(s -> s.parentSpanId() == null);
        }
    }

    public TraceTree getTrace(String traceId, String requesterTenant, ActorRole requesterRole, String requesterId) {
        List<SpanRecord> spans = spanStore.findByTrace(traceId);
        if (spans.isEmpty()) {
            return new TraceTree(traceId, List.of(), null, 0);
        }
        boolean crossTenant = spans.stream().anyMatch(s -> s.tenantId() != null && !s.tenantId().equals(requesterTenant));
        if (crossTenant && requesterRole != ActorRole.PLATFORM_AUDITOR) {
            throw new HarnessException(ErrorCode.FORBIDDEN, "无权访问其他租户的追踪数据");
        }
        if (crossTenant) {
            List<String> tenants = spans.stream().map(SpanRecord::tenantId).filter(t -> t != null).distinct().toList();
            auditService.append(new AuditRecord(null, spans.get(0).executionId(), requesterTenant, requesterId, null,
                    traceId, AuditService.CATEGORY_CROSS_TENANT_ACCESS, null, null,
                    "平台审计角色跨租户查询追踪链路",
                    Map.of("targetTraceId", traceId, "accessedTenants", tenants,
                            "auditor", requesterId == null ? "unknown" : requesterId),
                    List.of(), null, null, null, Instant.now()));
        }
        String rootId = spans.stream().filter(s -> s.parentSpanId() == null).map(SpanRecord::spanId).findFirst().orElse(null);
        long total = spans.stream().mapToLong(SpanRecord::durationMs).max().orElse(0);
        return new TraceTree(traceId, spans, rootId, total);
    }

    public SpanStore spanStore() {
        return spanStore;
    }
}
