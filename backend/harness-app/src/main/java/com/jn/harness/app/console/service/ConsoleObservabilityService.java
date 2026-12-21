package com.jn.harness.app.console.service;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.ObservabilityAlertDto;
import com.jn.harness.app.console.dto.ObservabilityAlertEvaluationDto;
import com.jn.harness.app.console.dto.ObservabilityAlertRuleDto;
import com.jn.harness.app.console.dto.ObservabilityAlertsDto;
import com.jn.harness.app.console.dto.ObservabilityAuditDto;
import com.jn.harness.app.console.dto.ObservabilityLogDto;
import com.jn.harness.app.console.dto.ObservabilityMetricBucketDto;
import com.jn.harness.app.console.dto.ObservabilityMetricSnapshotDto;
import com.jn.harness.app.console.dto.ObservabilityMetricTimeseriesDto;
import com.jn.harness.app.console.dto.ObservabilitySpanDto;
import com.jn.harness.app.console.dto.ObservabilityTraceDetailDto;
import com.jn.harness.app.console.dto.ObservabilityTraceDto;
import com.jn.harness.app.console.dto.ObservabilityTraceSummaryDto;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.observability.alert.AlertEngine;
import com.jn.harness.observability.alert.AlertRecord;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.log.LogEntry;
import com.jn.harness.observability.log.StructuredLogCollector;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.observability.metrics.MetricsSnapshot;
import com.jn.harness.observability.trace.SpanRecord;
import com.jn.harness.observability.trace.SpanStore;
import com.jn.harness.observability.trace.TraceQueryService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 可观测控制台服务：封装追踪链路列表与详情、结构化日志查询与跨租户访问控制。
 * 链路列表与日志列表以当前请求租户为边界；跨租户链路/日志读取仅平台审计角色可访问，
 * 并由领域服务写入 CROSS_TENANT_ACCESS 审计留痕。
 */
@Service
public class ConsoleObservabilityService {

    private static final int DEFAULT_TRACE_LIMIT = 50;
    private static final int MAX_TRACE_LIMIT = 200;
    private static final int DEFAULT_SPAN_LIMIT = 20;
    private static final int MAX_SPAN_LIMIT = 200;
    private static final int DEFAULT_LOG_LIMIT = 100;
    private static final int MAX_LOG_LIMIT = 500;
    private static final int DEFAULT_AUDIT_LIMIT = 100;
    private static final int MAX_AUDIT_LIMIT = 500;
    private static final long DEFAULT_WINDOW_MILLIS = 15L * 60L * 1000L;
    private static final long DEFAULT_BUCKET_MS = 30_000L;
    private static final int MAX_BUCKETS = 60;

    private static final String CONSOLE_AGENT_ID = "console-observability";
    private static final String ACTION_TRACE_AUDIT_QUERY = "observability.trace.audit.query";
    private static final String ACTION_AUDIT_QUERY = "observability.audit.query";
    private static final String ACTION_ALERTS_EVALUATE = "observability.alerts.evaluate";

    private final SpanStore spanStore;
    private final TraceQueryService traceQueryService;
    private final StructuredLogCollector logCollector;
    private final AuditService auditService;
    private final MetricsService metricsService;
    private final AlertEngine alertEngine;

    public ConsoleObservabilityService(SpanStore spanStore,
                                       TraceQueryService traceQueryService,
                                       StructuredLogCollector logCollector,
                                       AuditService auditService,
                                       MetricsService metricsService,
                                       AlertEngine alertEngine) {
        this.spanStore = spanStore;
        this.traceQueryService = traceQueryService;
        this.logCollector = logCollector;
        this.auditService = auditService;
        this.metricsService = metricsService;
        this.alertEngine = alertEngine;
    }

    // ------------------------------------------------------------------ 追踪链路

    public ConsoleListDto<ObservabilityTraceSummaryDto> traces(ConsoleRequestContext context,
                                                               Integer limitRaw, Integer spanLimitRaw) {
        int limit = bounded(limitRaw, DEFAULT_TRACE_LIMIT, MAX_TRACE_LIMIT, "limit");
        int spanLimit = bounded(spanLimitRaw, DEFAULT_SPAN_LIMIT, MAX_SPAN_LIMIT, "spanLimit");
        Map<String, List<SpanRecord>> grouped = new LinkedHashMap<>();
        for (SpanRecord span : spanStore.findAll()) {
            if (span == null || !hasText(span.traceId())) {
                continue;
            }
            if (span.tenantId() == null || !span.tenantId().equals(context.tenantId())) {
                continue;
            }
            grouped.computeIfAbsent(span.traceId(), key -> new ArrayList<>()).add(span);
        }
        List<ObservabilityTraceSummaryDto> summaries = new ArrayList<>(grouped.size());
        for (Map.Entry<String, List<SpanRecord>> entry : grouped.entrySet()) {
            summaries.add(toSummary(entry.getKey(), entry.getValue(), spanLimit));
        }
        summaries.sort(Comparator.comparingLong(ObservabilityTraceSummaryDto::startMillis).reversed()
                .thenComparing(ObservabilityTraceSummaryDto::traceId));
        int total = summaries.size();
        List<ObservabilityTraceSummaryDto> items = total > limit
                ? new ArrayList<>(summaries.subList(0, limit))
                : summaries;
        return new ConsoleListDto<>(items, total);
    }

    public ObservabilityTraceDetailDto trace(ConsoleRequestContext context, String traceIdRaw) {
        String traceId = requireText(traceIdRaw, "traceId", "追踪链路标识不能为空");
        TraceQueryService.TraceTree tree = traceQueryService.getTrace(traceId, context.tenantId(),
                context.role(), context.userId());
        if (tree.spans().isEmpty()) {
            throw ConsoleRequestContext.notFound("追踪链路", traceId);
        }
        List<SpanRecord> spans = tree.spans();
        Map<String, Integer> depths = depthBySpan(spans);
        List<ObservabilitySpanDto> spanDtos = new ArrayList<>(spans.size());
        for (SpanRecord span : spans) {
            spanDtos.add(ObservabilitySpanDto.from(span, depths.getOrDefault(span.spanId(), 0)));
        }
        ObservabilityTraceDto traceDto = new ObservabilityTraceDto(tree.traceId(), spanDtos,
                tree.rootSpanId(), tree.totalDurationMs(), tree.isComplete());
        List<ObservabilityLogDto> logs = logCollector
                .queryByTrace(traceId, context.tenantId(), context.role(), context.userId())
                .stream()
                .map(ObservabilityLogDto::from)
                .toList();
        List<ObservabilityAuditDto> audits = relatedAudits(context, traceId);
        return new ObservabilityTraceDetailDto(traceDto, logs, audits);
    }

    private ObservabilityTraceSummaryDto toSummary(String traceId, List<SpanRecord> rawSpans, int spanLimit) {
        List<SpanRecord> spans = new ArrayList<>(rawSpans);
        spans.sort(Comparator.comparingLong(SpanRecord::startMillis).thenComparing(SpanRecord::spanId));
        Map<String, Integer> depths = depthBySpan(spans);
        SpanRecord root = null;
        for (SpanRecord span : spans) {
            if (span.parentSpanId() == null) {
                root = span;
                break;
            }
        }
        long startMillis = spans.stream().mapToLong(SpanRecord::startMillis).min().orElse(0L);
        long endMillis = spans.stream().mapToLong(SpanRecord::endMillis).max().orElse(0L);
        long durationMillis = spans.stream().mapToLong(SpanRecord::durationMs).max().orElse(0L);
        int errorSpanCount = (int) spans.stream().filter(SpanRecord::isError).count();
        String status = root != null && hasText(root.status())
                ? root.status()
                : (errorSpanCount > 0 ? "ERROR" : "OK");
        String tenantId = root != null && hasText(root.tenantId())
                ? root.tenantId()
                : firstText(spans, SpanRecord::tenantId);
        String executionId = root != null && hasText(root.executionId())
                ? root.executionId()
                : firstText(spans, SpanRecord::executionId);
        String agentId = root != null && hasText(root.agentId())
                ? root.agentId()
                : firstText(spans, SpanRecord::agentId);
        List<ObservabilitySpanDto> preview = spans.stream()
                .limit(spanLimit)
                .map(span -> ObservabilitySpanDto.from(span, depths.getOrDefault(span.spanId(), 0)))
                .toList();
        return new ObservabilityTraceSummaryDto(traceId, tenantId,
                root == null ? null : root.spanId(),
                root == null ? null : root.name(),
                status, startMillis, endMillis, durationMillis,
                spans.size(), errorSpanCount, executionId, agentId, preview);
    }

    private static String firstText(List<SpanRecord> spans, java.util.function.Function<SpanRecord, String> getter) {
        for (SpanRecord span : spans) {
            String value = getter.apply(span);
            if (hasText(value)) {
                return value;
            }
        }
        return null;
    }

    private List<ObservabilityAuditDto> relatedAudits(ConsoleRequestContext context, String traceId) {
        List<AuditRecord> matched = auditService.findAll().stream()
                .filter(record -> record != null && traceId.equals(record.traceId()))
                .filter(record -> !AuditService.CATEGORY_CROSS_TENANT_ACCESS.equals(record.category()))
                .sorted(Comparator.comparing(AuditRecord::timestamp,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
        if (matched.isEmpty()) {
            return List.of();
        }
        boolean crossTenant = matched.stream()
                .anyMatch(record -> record.tenantId() != null && !record.tenantId().equals(context.tenantId()));
        if (crossTenant && context.role() != ActorRole.PLATFORM_AUDITOR) {
            return matched.stream()
                    .filter(record -> context.tenantId().equals(record.tenantId()))
                    .map(ObservabilityAuditDto::from)
                    .toList();
        }
        if (crossTenant) {
            List<String> accessedTenants = matched.stream()
                    .map(AuditRecord::tenantId)
                    .filter(Objects::nonNull)
                    .distinct()
                    .sorted()
                    .toList();
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("action", ACTION_TRACE_AUDIT_QUERY);
            detail.put("traceId", traceId);
            detail.put("auditor", context.userId());
            detail.put("accessedTenants", accessedTenants);
            auditService.append(new AuditRecord(null, null, context.tenantId(), context.userId(),
                    CONSOLE_AGENT_ID, traceId, AuditService.CATEGORY_CROSS_TENANT_ACCESS, null, null,
                    "平台审计角色跨租户查询追踪关联审计", detail, List.of(), null, null, null,
                    Instant.now()));
        }
        return matched.stream().map(ObservabilityAuditDto::from).toList();
    }

    // ------------------------------------------------------------------ 结构化日志

    public ConsoleListDto<ObservabilityLogDto> logs(ConsoleRequestContext context, String traceIdRaw,
                                                    String levelRaw, String componentRaw, Integer limitRaw) {
        int limit = bounded(limitRaw, DEFAULT_LOG_LIMIT, MAX_LOG_LIMIT, "limit");
        String traceId = blankToNull(traceIdRaw);
        String level = blankToNull(levelRaw);
        String component = blankToNull(componentRaw);
        List<LogEntry> base;
        if (traceId != null) {
            base = logCollector.queryByTrace(traceId, context.tenantId(), context.role(), context.userId());
        } else {
            base = new ArrayList<>();
            for (LogEntry entry : logCollector.all()) {
                if (entry != null && context.tenantId().equals(entry.tenantId())) {
                    base.add(entry);
                }
            }
        }
        List<LogEntry> filtered = new ArrayList<>();
        for (LogEntry entry : base) {
            if (entry == null) {
                continue;
            }
            if (level != null && (entry.level() == null || !entry.level().equalsIgnoreCase(level))) {
                continue;
            }
            if (component != null && !component.equals(entry.component())) {
                continue;
            }
            filtered.add(entry);
        }
        filtered.sort(Comparator.comparing(LogEntry::timestamp,
                Comparator.nullsLast(Comparator.naturalOrder())));
        int total = filtered.size();
        List<LogEntry> window = total > limit ? filtered.subList(total - limit, total) : filtered;
        List<ObservabilityLogDto> items = window.stream().map(ObservabilityLogDto::from).toList();
        return new ConsoleListDto<>(items, total);
    }

    // ------------------------------------------------------------------ 指标与时间序列

    public ObservabilityMetricSnapshotDto metricsSnapshot(ConsoleRequestContext context,
                                                          String fromRaw, String toRaw) {
        Instant from = parseInstant(fromRaw, "from");
        Instant to = parseInstant(toRaw, "to");
        if (from != null && to != null && from.isAfter(to)) {
            throw validation("from", "起始时间不能晚于结束时间");
        }
        MetricsSnapshot snapshot = metricsService.aggregate(context.tenantId(), from, to);
        Long fromMillis = from == null ? null : from.toEpochMilli();
        Long toMillis = to == null ? null : to.toEpochMilli();
        return ObservabilityMetricSnapshotDto.from(context.tenantId(), fromMillis, toMillis, snapshot);
    }

    public ObservabilityMetricTimeseriesDto metricsTimeseries(ConsoleRequestContext context,
                                                              String fromRaw, String toRaw, Long bucketMsRaw) {
        Instant from = parseInstant(fromRaw, "from");
        Instant to = parseInstant(toRaw, "to");
        if (from != null && to != null && from.isAfter(to)) {
            throw validation("from", "起始时间不能晚于结束时间");
        }
        Instant effectiveTo = to == null ? Instant.now() : to;
        Instant effectiveFrom = from == null ? effectiveTo.minusMillis(DEFAULT_WINDOW_MILLIS) : from;
        long bucketMs = bucketMsRaw == null ? DEFAULT_BUCKET_MS : bucketMsRaw;
        if (bucketMs < 1L) {
            throw validation("bucketMs", "bucketMs 必须大于 0");
        }
        long fromMillis = effectiveFrom.toEpochMilli();
        long toMillis = effectiveTo.toEpochMilli();
        long span = toMillis - fromMillis;
        long bucketCountLong = span <= 0L ? 1L : (span + bucketMs - 1L) / bucketMs;
        if (bucketCountLong > MAX_BUCKETS) {
            throw validation("bucketMs",
                    "时间桶数量不能超过 " + MAX_BUCKETS + "（当前 " + bucketCountLong + "）");
        }
        int bucketCount = (int) bucketCountLong;
        List<ObservabilityMetricBucketDto> buckets = new ArrayList<>(bucketCount);
        for (int i = 0; i < bucketCount; i++) {
            long bucketStart = fromMillis + i * bucketMs;
            long bucketEnd = i == bucketCount - 1 ? toMillis : bucketStart + bucketMs - 1L;
            if (bucketEnd < bucketStart) {
                bucketEnd = bucketStart;
            }
            MetricsSnapshot snapshot = metricsService.aggregate(context.tenantId(),
                    Instant.ofEpochMilli(bucketStart), Instant.ofEpochMilli(bucketEnd));
            buckets.add(ObservabilityMetricBucketDto.from(bucketStart, bucketEnd, snapshot));
        }
        return new ObservabilityMetricTimeseriesDto(context.tenantId(), fromMillis, toMillis, bucketMs,
                bucketCount, buckets);
    }

    // ------------------------------------------------------------------ 审计记录

    public ConsoleListDto<ObservabilityAuditDto> auditLogs(ConsoleRequestContext context, String categoryRaw,
                                                           String traceIdRaw, String executionIdRaw,
                                                           Integer limitRaw) {
        int limit = bounded(limitRaw, DEFAULT_AUDIT_LIMIT, MAX_AUDIT_LIMIT, "limit");
        String category = blankToNull(categoryRaw);
        String traceId = blankToNull(traceIdRaw);
        String executionId = blankToNull(executionIdRaw);
        List<AuditRecord> matched = new ArrayList<>();
        for (AuditRecord record : auditService.findAll()) {
            if (record == null) {
                continue;
            }
            if (category != null && !category.equals(record.category())) {
                continue;
            }
            if (traceId != null && !traceId.equals(record.traceId())) {
                continue;
            }
            if (executionId != null && !executionId.equals(record.executionId())) {
                continue;
            }
            matched.add(record);
        }
        if (context.role() == ActorRole.PLATFORM_AUDITOR) {
            boolean crossTenant = matched.stream()
                    .anyMatch(record -> record.tenantId() == null
                            || !record.tenantId().equals(context.tenantId()));
            if (crossTenant) {
                List<String> accessedTenants = matched.stream()
                        .map(AuditRecord::tenantId)
                        .filter(Objects::nonNull)
                        .distinct()
                        .sorted()
                        .toList();
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("action", ACTION_AUDIT_QUERY);
                detail.put("auditor", context.userId());
                if (category != null) {
                    detail.put("category", category);
                }
                if (traceId != null) {
                    detail.put("traceId", traceId);
                }
                if (executionId != null) {
                    detail.put("executionId", executionId);
                }
                detail.put("accessedTenants", accessedTenants);
                auditService.appendSimple(null, context.tenantId(), context.userId(), CONSOLE_AGENT_ID,
                        AuditService.CATEGORY_CROSS_TENANT_ACCESS, "平台审计角色跨租户查询审计记录", detail);
            }
        } else {
            matched.removeIf(record -> record.tenantId() == null
                    || !record.tenantId().equals(context.tenantId()));
        }
        matched.sort(Comparator.comparing(AuditRecord::timestamp,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(AuditRecord::id, Comparator.nullsLast(Comparator.naturalOrder())));
        int total = matched.size();
        List<AuditRecord> window = total > limit ? matched.subList(total - limit, total) : matched;
        List<ObservabilityAuditDto> items = window.stream().map(ObservabilityAuditDto::from).toList();
        return new ConsoleListDto<>(items, total);
    }

    // ------------------------------------------------------------------ 告警

    public ObservabilityAlertsDto alerts(ConsoleRequestContext context) {
        String tenantId = context.tenantId();
        List<ObservabilityAlertRuleDto> rules = alertEngine.rules().stream()
                .map(ObservabilityAlertRuleDto::from)
                .filter(Objects::nonNull)
                .toList();
        List<ObservabilityAlertDto> active = alertEngine.activeAlerts().stream()
                .filter(alert -> tenantId.equals(alert.tenantId()))
                .map(ObservabilityAlertDto::from)
                .toList();
        List<ObservabilityAlertDto> history = alertEngine.history().stream()
                .filter(alert -> tenantId.equals(alert.tenantId()))
                .sorted(Comparator.comparing(AlertRecord::triggeredAt,
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(AlertRecord::id, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(ObservabilityAlertDto::from)
                .toList();
        return new ObservabilityAlertsDto(rules, active, history);
    }

    public ObservabilityAlertEvaluationDto evaluateAlerts(ConsoleRequestContext context,
                                                          String fromRaw, String toRaw) {
        Instant from = parseInstant(fromRaw, "from");
        Instant to = parseInstant(toRaw, "to");
        if (from != null && to != null && from.isAfter(to)) {
            throw validation("from", "起始时间不能晚于结束时间");
        }
        String tenantId = context.tenantId();
        List<ObservabilityAlertDto> changed = alertEngine.evaluate(tenantId, from, to).stream()
                .map(ObservabilityAlertDto::from)
                .filter(Objects::nonNull)
                .toList();
        List<ObservabilityAlertDto> active = alertEngine.activeAlerts().stream()
                .filter(alert -> tenantId.equals(alert.tenantId()))
                .map(ObservabilityAlertDto::from)
                .toList();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", ACTION_ALERTS_EVALUATE);
        detail.put("tenantId", tenantId);
        detail.put("changedCount", changed.size());
        detail.put("activeCount", active.size());
        context.audit(auditService, "console-observability-alerts-" + context.traceId(), CONSOLE_AGENT_ID,
                "控制台触发告警评估: " + tenantId, detail);
        return new ObservabilityAlertEvaluationDto(tenantId, Instant.now().toEpochMilli(), changed, active);
    }

    // ------------------------------------------------------------------ 辅助方法

    private static Map<String, Integer> depthBySpan(List<SpanRecord> spans) {
        Map<String, SpanRecord> byId = new LinkedHashMap<>();
        for (SpanRecord span : spans) {
            if (span.spanId() != null) {
                byId.put(span.spanId(), span);
            }
        }
        Map<String, Integer> depths = new HashMap<>();
        for (SpanRecord span : spans) {
            computeDepth(span.spanId(), byId, depths, new HashSet<>());
        }
        return depths;
    }

    private static int computeDepth(String spanId, Map<String, SpanRecord> byId,
                                    Map<String, Integer> depths, Set<String> visiting) {
        if (spanId == null) {
            return 0;
        }
        Integer cached = depths.get(spanId);
        if (cached != null) {
            return cached;
        }
        if (!visiting.add(spanId)) {
            return 0;
        }
        SpanRecord span = byId.get(spanId);
        int depth = 0;
        if (span != null && span.parentSpanId() != null && byId.containsKey(span.parentSpanId())) {
            depth = computeDepth(span.parentSpanId(), byId, depths, visiting) + 1;
        }
        visiting.remove(spanId);
        depths.put(spanId, depth);
        return depth;
    }

    private static int bounded(Integer raw, int defaultValue, int max, String field) {
        if (raw == null) {
            return defaultValue;
        }
        int value = raw;
        if (value < 1 || value > max) {
            throw validation(field, field + " 必须在 1 到 " + max + " 之间");
        }
        return value;
    }

    private static Instant parseInstant(String raw, String field) {
        String value = blankToNull(raw);
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException ignored) {
            // 回退到带偏移量的 ISO-8601 或毫秒时间戳
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException ignored) {
            // 回退到毫秒时间戳
        }
        try {
            return Instant.ofEpochMilli(Long.parseLong(value));
        } catch (NumberFormatException ignored) {
            // 由下方统一抛出校验错误
        }
        throw validation(field, field + " 必须是 ISO-8601 时间格式或毫秒时间戳: " + value);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw validation(field, message);
        }
        return value.trim();
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
