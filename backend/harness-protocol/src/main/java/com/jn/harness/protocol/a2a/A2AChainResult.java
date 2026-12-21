package com.jn.harness.protocol.a2a;

import java.util.List;

/** A2A 链式协同结果：链路标识、整体状态、失败节点与每步子任务。 */
public record A2AChainResult(
        String tenantId,
        String userId,
        String traceId,
        String chainId,
        A2ATaskStatus status,
        String failedNode,
        String failureReason,
        List<A2ATask> tasks,
        String finalResult) {

    public A2AChainResult {
        status = status == null ? A2ATaskStatus.FAILED : status;
        tasks = tasks == null ? List.of() : List.copyOf(tasks);
    }

    public boolean succeeded() {
        return status == A2ATaskStatus.COMPLETED;
    }

    public A2ATask finalTask() {
        return tasks.isEmpty() ? null : tasks.get(tasks.size() - 1);
    }
}
