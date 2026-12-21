package com.jn.harness.knowledge.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Map;

/** JMeter 压测触发请求：包含压测目标、并发线程数、持续时长与加压爬坡时长。 */
public record StressTestRequest(
        String tenantId,
        String target,
        int threads,
        int durationSeconds,
        int rampUpSeconds,
        String executionId,
        String agentId,
        String traceId) {

    public StressTestRequest {
        tenantId = requireText(tenantId, "tenantId", "压测任务缺少租户标识");
        target = requireText(target, "target", "压测任务缺少压测目标");
        if (threads <= 0 || threads > 500) {
            throw validation("threads", "并发线程数必须在 1 到 500 之间");
        }
        if (durationSeconds <= 0 || durationSeconds > 3600) {
            throw validation("durationSeconds", "压测时长必须在 1 到 3600 秒之间");
        }
        if (rampUpSeconds < 0 || rampUpSeconds > 600) {
            throw validation("rampUpSeconds", "加压时长必须在 0 到 600 秒之间");
        }
    }

    private static String requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw validation(field, message);
        }
        return value.trim();
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
