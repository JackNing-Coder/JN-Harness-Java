package com.jn.harness.observability.log;

import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.context.ExecutionContextHolder;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.trace.TraceContext;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.common.util.SensitiveDataMasker;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 结构化日志收集器：日志携带 trace_id、租户与组件，输出前强制脱敏，
 * 并提供按 trace_id 聚合查询（受租户隔离约束）。
 */
public class StructuredLogCollector {

    private final List<LogEntry> entries = new CopyOnWriteArrayList<>();
    private final Clock clock;
    private final AuditService auditService;

    public StructuredLogCollector() {
        this(Clock.systemUTC(), null);
    }

    public StructuredLogCollector(Clock clock) {
        this(clock, null);
    }

    public StructuredLogCollector(AuditService auditService) {
        this(Clock.systemUTC(), auditService);
    }

    public StructuredLogCollector(Clock clock, AuditService auditService) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.auditService = auditService;
    }

    public LogEntry log(String component, String level, String message, Map<String, Object> fields) {
        String traceId = TraceContext.currentTraceId();
        String tenantId = ExecutionContextHolder.current().map(c -> c.tenantId()).orElse(null);
        return log(traceId, tenantId, component, level, message, fields);
    }

    public LogEntry log(String traceId, String tenantId, String component, String level,
                        String message, Map<String, Object> fields) {
        if (tenantId == null && fields != null && fields.get("tenantId") != null) {
            tenantId = String.valueOf(fields.get("tenantId"));
        }
        String maskedMessage = SensitiveDataMasker.mask(message);
        Map<String, Object> maskedFields = Collections.unmodifiableMap(
                new LinkedHashMap<>(SensitiveDataMasker.maskMap(fields == null ? Map.of() : fields)));

        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("trace_id", traceId);
        structured.put("tenant_id", tenantId);
        structured.put("component", component);
        structured.put("level", level);
        structured.put("message", maskedMessage);
        structured.put("fields", maskedFields);

        Logger logger = LoggerFactory.getLogger("harness." + (component == null ? "core" : component));
        String line = JsonUtils.toJson(structured);
        switch (level == null ? "INFO" : level.toUpperCase()) {
            case "ERROR" -> logger.error(line);
            case "WARN" -> logger.warn(line);
            case "DEBUG" -> logger.debug(line);
            default -> logger.info(line);
        }

        LogEntry entry = new LogEntry(traceId, tenantId, component, level, maskedMessage, maskedFields,
                Instant.now(clock));
        entries.add(entry);
        return entry;
    }

    public void info(String component, String message, Map<String, Object> fields) {
        log(component, "INFO", message, fields);
    }

    public void warn(String component, String message, Map<String, Object> fields) {
        log(component, "WARN", message, fields);
    }

    public void error(String component, String message, Map<String, Object> fields) {
        log(component, "ERROR", message, fields);
    }

    /** 按 trace_id 聚合查询日志；非平台审计角色只能查询本租户日志。 */
    public List<LogEntry> queryByTrace(String traceId, String requesterTenant, ActorRole requesterRole) {
        return queryByTrace(traceId, requesterTenant, requesterRole, null);
    }

    /** 按 trace_id 聚合查询日志；跨租户仅平台审计角色可访问，并写入跨租户访问审计留痕。 */
    public List<LogEntry> queryByTrace(String traceId, String requesterTenant, ActorRole requesterRole,
                                       String requesterId) {
        List<LogEntry> matched = entries.stream()
                .filter(e -> traceId != null && traceId.equals(e.traceId()))
                .sorted(Comparator.comparing(LogEntry::timestamp))
                .toList();
        boolean crossTenant = matched.stream()
                .anyMatch(e -> e.tenantId() != null && !e.tenantId().equals(requesterTenant));
        if (crossTenant && requesterRole != ActorRole.PLATFORM_AUDITOR) {
            throw new HarnessException(ErrorCode.FORBIDDEN, "无权查询其他租户的日志");
        }
        if (crossTenant && auditService != null) {
            List<String> accessedTenants = matched.stream()
                    .map(LogEntry::tenantId)
                    .filter(t -> t != null)
                    .distinct()
                    .sorted()
                    .toList();
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("targetTraceId", traceId);
            detail.put("auditor", requesterId == null ? "unknown" : requesterId);
            detail.put("accessedTenants", accessedTenants);
            auditService.append(new AuditRecord(null, null, requesterTenant, requesterId, null, traceId,
                    AuditService.CATEGORY_CROSS_TENANT_ACCESS, null, null,
                    "平台审计角色跨租户查询结构化日志", detail, List.of(), null, null, null, Instant.now(clock)));
        }
        return matched;
    }

    public List<LogEntry> all() {
        return List.copyOf(entries);
    }
}
