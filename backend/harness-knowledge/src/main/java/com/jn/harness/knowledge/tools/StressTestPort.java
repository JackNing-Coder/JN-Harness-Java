package com.jn.harness.knowledge.tools;

import java.util.List;
import java.util.Optional;

/** JMeter 压测端口：提交压测任务并按租户隔离查询任务状态（local: 本地内存实现，prod: 对接 JMeter 调度）。 */
public interface StressTestPort {

    StressTestJob trigger(StressTestRequest request);

    Optional<StressTestJob> find(String tenantId, String jobId);

    List<StressTestJob> list(String tenantId);
}
