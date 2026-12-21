package com.jn.harness.knowledge.tools;

import java.time.Instant;

/** JMeter 压测任务：记录任务标识、目标、参数、状态与关联执行信息。 */
public record StressTestJob(
        String jobId,
        String tenantId,
        String target,
        int threads,
        int durationSeconds,
        int rampUpSeconds,
        String status,
        String executionId,
        String agentId,
        String traceId,
        Instant createdAt) {

    public static final String STATUS_SUBMITTED = "SUBMITTED";

    public StressTestJob withStatus(String newStatus) {
        return new StressTestJob(jobId, tenantId, target, threads, durationSeconds, rampUpSeconds,
                newStatus, executionId, agentId, traceId, createdAt);
    }
}
