package com.jn.harness.llm.metering;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/** 成本计量服务：记录每次模型调用并按租户/时间范围/模型查询汇总，强制租户隔离。 */
public class MeteringService {

    private final List<MeteringRecord> records = new CopyOnWriteArrayList<>();
    private final Clock clock;

    public MeteringService() {
        this(Clock.systemUTC());
    }

    public MeteringService(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public MeteringRecord record(String tenantId, String logicalModel, String actualModel, String backendId,
                                 long inputTokens, long outputTokens, boolean cacheHit, long savedTokens,
                                 boolean degraded, double cost) {
        MeteringRecord record = new MeteringRecord(
                "meter-" + UUID.randomUUID().toString().replace("-", ""),
                tenantId,
                logicalModel,
                actualModel,
                backendId,
                inputTokens,
                outputTokens,
                cacheHit,
                savedTokens,
                degraded,
                cost,
                Instant.ofEpochMilli(clock.millis()));
        records.add(record);
        return record;
    }

    public List<MeteringRecord> records() {
        return List.copyOf(records);
    }

    /** 按租户、时间范围与模型（匹配逻辑模型或实际模型）查询计量记录，结果按时间升序。 */
    public List<MeteringRecord> query(String tenantId, Instant from, Instant to, String model) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "租户标识不能为空");
        }
        return records.stream()
                .filter(r -> tenantId.equals(r.tenantId()))
                .filter(r -> from == null || !r.timestamp().isBefore(from))
                .filter(r -> to == null || !r.timestamp().isAfter(to))
                .filter(r -> model == null || model.isBlank()
                        || model.equals(r.logicalModel()) || model.equals(r.actualModel()))
                .sorted(Comparator.comparing(MeteringRecord::timestamp))
                .toList();
    }

    /** 按租户与时间范围汇总调用次数、token、缓存节省与费用，并给出按逻辑模型的细分。 */
    public MeteringSummary summarize(String tenantId, Instant from, Instant to) {
        List<MeteringRecord> matched = query(tenantId, from, to, null);
        long calls = matched.size();
        long cacheHits = matched.stream().filter(MeteringRecord::cacheHit).count();
        long inputTokens = matched.stream().mapToLong(MeteringRecord::inputTokens).sum();
        long outputTokens = matched.stream().mapToLong(MeteringRecord::outputTokens).sum();
        long savedTokens = matched.stream().mapToLong(MeteringRecord::savedTokens).sum();
        double totalCost = roundCost(matched.stream().mapToDouble(MeteringRecord::cost).sum());

        Map<String, List<MeteringRecord>> grouped = new LinkedHashMap<>();
        for (MeteringRecord record : matched) {
            grouped.computeIfAbsent(record.logicalModel(), k -> new java.util.ArrayList<>()).add(record);
        }
        Map<String, MeteringSummary.ModelUsage> byModel = new LinkedHashMap<>();
        grouped.forEach((model, list) -> byModel.put(model, new MeteringSummary.ModelUsage(
                list.size(),
                list.stream().mapToLong(MeteringRecord::inputTokens).sum(),
                list.stream().mapToLong(MeteringRecord::outputTokens).sum(),
                list.stream().mapToLong(MeteringRecord::totalTokens).sum(),
                list.stream().filter(MeteringRecord::cacheHit).count(),
                roundCost(list.stream().mapToDouble(MeteringRecord::cost).sum()))));

        return new MeteringSummary(tenantId, calls, cacheHits, inputTokens, outputTokens,
                inputTokens + outputTokens, savedTokens, totalCost, byModel);
    }

    private static double roundCost(double cost) {
        return Math.round(cost * 1_000_000d) / 1_000_000d;
    }
}
