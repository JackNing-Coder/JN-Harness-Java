package com.jn.harness.observability.metrics;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * 多维运行指标采集与聚合：
 * 模型调用延迟/token、配额使用、工具判定拒绝率与各环短路分布、会话队列长度与等待时长、
 * 心跳丢失与 forceEnd 次数、SSE 连接数，并支持按租户/Agent/模型维度聚合。
 */
public class MetricsService {

    private record ModelSample(long millis, String tenant, String agent, String model, long latencyMs,
                               long inputTokens, long outputTokens, boolean error, boolean cacheHit,
                               boolean degraded) {
        long tokens() {
            return inputTokens + outputTokens;
        }
    }

    private record ToolSample(long millis, String tenant, String agent, String toolId, String ring, boolean allowed) {
    }

    private record QueueSample(long millis, String tenant, long queueLength, long waitMs) {
    }

    private record HeartbeatSample(long millis, String tenant, boolean lost, boolean forceEnd) {
    }

    private record QuotaSample(long millis, String tenant, double utilization) {
    }

    private final List<ModelSample> modelSamples = new CopyOnWriteArrayList<>();
    private final List<ToolSample> toolSamples = new CopyOnWriteArrayList<>();
    private final List<QueueSample> queueSamples = new CopyOnWriteArrayList<>();
    private final List<HeartbeatSample> heartbeatSamples = new CopyOnWriteArrayList<>();
    private final List<QuotaSample> quotaSamples = new CopyOnWriteArrayList<>();
    private final Map<String, AtomicInteger> sseConnections = new ConcurrentHashMap<>();
    private final Clock clock;

    public MetricsService() {
        this(Clock.systemUTC());
    }

    public MetricsService(Clock clock) {
        this.clock = clock;
    }

    public void recordModelCall(String tenantId, String agentId, String model, long latencyMs,
                                long inputTokens, long outputTokens, boolean error, boolean cacheHit,
                                boolean degraded) {
        modelSamples.add(new ModelSample(clock.millis(), tenantId, agentId == null ? "unknown" : agentId,
                model == null ? "unknown" : model, latencyMs, inputTokens, outputTokens, error, cacheHit, degraded));
    }

    public void recordToolDecision(String tenantId, String agentId, String toolId, String shortCircuitRing, boolean allowed) {
        toolSamples.add(new ToolSample(clock.millis(), tenantId, agentId == null ? "unknown" : agentId,
                toolId, allowed ? null : (shortCircuitRing == null ? "unknown" : shortCircuitRing), allowed));
    }

    public void recordQueue(String tenantId, long queueLength, long waitMs) {
        queueSamples.add(new QueueSample(clock.millis(), tenantId, queueLength, waitMs));
    }

    public void recordHeartbeat(String tenantId, boolean lost, boolean forceEnd) {
        heartbeatSamples.add(new HeartbeatSample(clock.millis(), tenantId, lost, forceEnd));
    }

    public void recordQuotaUtilization(String tenantId, double utilization) {
        quotaSamples.add(new QuotaSample(clock.millis(), tenantId, utilization));
    }

    public int recordSseConnection(String tenantId, int delta) {
        return sseConnections.computeIfAbsent(tenantId, k -> new AtomicInteger()).addAndGet(delta);
    }

    public int currentSseConnections(String tenantId) {
        AtomicInteger counter = sseConnections.get(tenantId);
        return counter == null ? 0 : counter.get();
    }

    public MetricsSnapshot aggregate(String tenantId, Instant from, Instant to) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "指标聚合缺少租户标识");
        }
        long fromMillis = from == null ? 0 : from.toEpochMilli();
        long toMillis = to == null ? Long.MAX_VALUE : to.toEpochMilli();

        List<ModelSample> models = modelSamples.stream()
                .filter(s -> tenantId.equals(s.tenant()) && inRange(s.millis(), fromMillis, toMillis)).toList();
        List<ToolSample> tools = toolSamples.stream()
                .filter(s -> tenantId.equals(s.tenant()) && inRange(s.millis(), fromMillis, toMillis)).toList();
        List<QueueSample> queues = queueSamples.stream()
                .filter(s -> tenantId.equals(s.tenant()) && inRange(s.millis(), fromMillis, toMillis)).toList();
        List<HeartbeatSample> heartbeats = heartbeatSamples.stream()
                .filter(s -> tenantId.equals(s.tenant()) && inRange(s.millis(), fromMillis, toMillis)).toList();
        List<QuotaSample> quotas = quotaSamples.stream()
                .filter(s -> tenantId.equals(s.tenant()) && inRange(s.millis(), fromMillis, toMillis)).toList();

        long modelCalls = models.size();
        long modelErrors = models.stream().filter(ModelSample::error).count();
        double avgLatency = models.stream().mapToLong(ModelSample::latencyMs).average().orElse(0);
        long totalTokens = models.stream().mapToLong(ModelSample::tokens).sum();
        long cacheHits = models.stream().filter(ModelSample::cacheHit).count();
        long degraded = models.stream().filter(ModelSample::degraded).count();

        long toolDecisions = tools.size();
        long toolRejections = tools.stream().filter(t -> !t.allowed()).count();
        Map<String, Long> shortCircuit = tools.stream()
                .filter(t -> !t.allowed() && t.ring() != null)
                .collect(Collectors.groupingBy(ToolSample::ring, TreeMap::new, Collectors.counting()));

        long maxQueue = queues.stream().mapToLong(QueueSample::queueLength).max().orElse(0);
        double avgWait = queues.stream().mapToLong(QueueSample::waitMs).average().orElse(0);
        long lost = heartbeats.stream().filter(HeartbeatSample::lost).count();
        long forceEnds = heartbeats.stream().filter(HeartbeatSample::forceEnd).count();
        double maxQuota = quotas.stream().mapToDouble(QuotaSample::utilization).max().orElse(0);

        Map<String, MetricsSnapshot.DimensionStats> byAgent = groupByDimension(models, ModelSample::agent);
        Map<String, MetricsSnapshot.DimensionStats> byModel = groupByDimension(models, ModelSample::model);

        return new MetricsSnapshot(tenantId, modelCalls, modelErrors, avgLatency, totalTokens, cacheHits, degraded,
                toolDecisions, toolRejections, shortCircuit, maxQueue, avgWait, lost, forceEnds,
                currentSseConnections(tenantId), maxQuota, byAgent, byModel);
    }

    private Map<String, MetricsSnapshot.DimensionStats> groupByDimension(
            List<ModelSample> samples, java.util.function.Function<ModelSample, String> classifier) {
        Map<String, List<ModelSample>> grouped = samples.stream()
                .collect(Collectors.groupingBy(classifier));
        Map<String, MetricsSnapshot.DimensionStats> result = new TreeMap<>();
        grouped.forEach((key, list) -> result.put(key, new MetricsSnapshot.DimensionStats(
                list.size(),
                list.stream().filter(ModelSample::error).count(),
                list.stream().mapToLong(ModelSample::tokens).sum(),
                list.stream().mapToLong(ModelSample::latencyMs).average().orElse(0))));
        return result;
    }

    private boolean inRange(long millis, long from, long to) {
        return millis >= from && millis <= to;
    }

    public java.util.Set<String> tenants() {
        java.util.Set<String> result = new java.util.TreeSet<>();
        modelSamples.forEach(s -> addTenant(result, s.tenant()));
        toolSamples.forEach(s -> addTenant(result, s.tenant()));
        queueSamples.forEach(s -> addTenant(result, s.tenant()));
        heartbeatSamples.forEach(s -> addTenant(result, s.tenant()));
        quotaSamples.forEach(s -> addTenant(result, s.tenant()));
        sseConnections.keySet().forEach(tenant -> addTenant(result, tenant));
        return result;
    }

    private static void addTenant(java.util.Set<String> target, String tenantId) {
        if (tenantId != null) {
            target.add(tenantId);
        }
    }
}
