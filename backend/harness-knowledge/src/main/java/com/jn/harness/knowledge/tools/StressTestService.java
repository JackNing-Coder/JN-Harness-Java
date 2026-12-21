package com.jn.harness.knowledge.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 压测触发服务：校验参数后提交压测任务，并支持按任务标识查询状态。 */
public class StressTestService {

    private final StressTestPort port;

    public StressTestService(StressTestPort port) {
        if (port == null) {
            throw new IllegalArgumentException("压测服务缺少压测端口");
        }
        this.port = port;
    }

    public StressTestJob trigger(String tenantId, String target, int threads, int durationSeconds,
                                 int rampUpSeconds, String executionId, String agentId, String traceId) {
        StressTestRequest request = new StressTestRequest(tenantId, target, threads, durationSeconds,
                rampUpSeconds, executionId, agentId, traceId);
        return port.trigger(request);
    }

    public Optional<StressTestJob> find(String tenantId, String jobId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "压测任务查询缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        if (jobId == null || jobId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "压测任务查询缺少任务标识",
                    Map.<String, Object>of("field", "jobId"));
        }
        return port.find(tenantId.trim(), jobId.trim());
    }

    public List<StressTestJob> list(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "压测任务查询缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
        return port.list(tenantId.trim());
    }
}
