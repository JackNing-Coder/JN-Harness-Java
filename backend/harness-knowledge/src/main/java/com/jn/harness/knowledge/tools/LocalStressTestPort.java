package com.jn.harness.knowledge.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 本地压测端口实现：生成任务标识并以 SUBMITTED 状态记录，按租户隔离保存以便查询。 */
public class LocalStressTestPort implements StressTestPort {

    private final Clock clock;
    private final Map<String, Map<String, StressTestJob>> jobsByTenant = new LinkedHashMap<>();

    public LocalStressTestPort() {
        this(Clock.systemUTC());
    }

    public LocalStressTestPort(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    @Override
    public synchronized StressTestJob trigger(StressTestRequest request) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "压测请求不能为空",
                    Map.<String, Object>of("field", "request"));
        }
        String jobId = "stress-" + UUID.randomUUID();
        StressTestJob job = new StressTestJob(jobId, request.tenantId(), request.target(), request.threads(),
                request.durationSeconds(), request.rampUpSeconds(), StressTestJob.STATUS_SUBMITTED,
                request.executionId(), request.agentId(), request.traceId(), clock.instant());
        jobsByTenant.computeIfAbsent(request.tenantId(), key -> new LinkedHashMap<>()).put(jobId, job);
        return job;
    }

    @Override
    public synchronized Optional<StressTestJob> find(String tenantId, String jobId) {
        if (tenantId == null || tenantId.isBlank() || jobId == null || jobId.isBlank()) {
            return Optional.empty();
        }
        Map<String, StressTestJob> jobs = jobsByTenant.get(tenantId.trim());
        return jobs == null ? Optional.empty() : Optional.ofNullable(jobs.get(jobId.trim()));
    }

    @Override
    public synchronized List<StressTestJob> list(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return List.of();
        }
        Map<String, StressTestJob> jobs = jobsByTenant.get(tenantId.trim());
        return jobs == null ? List.of() : List.copyOf(new ArrayList<>(jobs.values()));
    }
}
