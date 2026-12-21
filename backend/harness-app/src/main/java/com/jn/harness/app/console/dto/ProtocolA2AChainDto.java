package com.jn.harness.app.console.dto;

import com.jn.harness.protocol.a2a.A2AChainResult;
import com.jn.harness.protocol.a2a.A2ATask;
import com.jn.harness.protocol.a2a.A2ATaskStatus;

import java.util.List;

/** A2A 链式协同快照：链路整体状态、失败节点、最终结果与按序排列的子任务。 */
public record ProtocolA2AChainDto(
        String chainId,
        String tenantId,
        String traceId,
        String status,
        String failedNode,
        String failureReason,
        int taskCount,
        String finalResult,
        long createdAtMillis,
        long finishedAtMillis,
        List<ProtocolA2ATaskDto> tasks) {

    public ProtocolA2AChainDto {
        tasks = tasks == null ? List.of() : List.copyOf(tasks);
    }

    /** 由链式协同执行结果构造快照。 */
    public static ProtocolA2AChainDto from(A2AChainResult result) {
        if (result == null) {
            return null;
        }
        List<A2ATask> tasks = result.tasks();
        return new ProtocolA2AChainDto(
                result.chainId(),
                result.tenantId(),
                result.traceId(),
                result.status() == null ? null : result.status().name(),
                result.failedNode(),
                result.failureReason(),
                tasks.size(),
                result.finalResult(),
                createdAt(tasks),
                finishedAt(tasks),
                tasks.stream().map(ProtocolA2ATaskDto::from).toList());
    }

    /** 由同一链路下的任务记录聚合快照：任一任务失败即 FAILED，全部完成即 COMPLETED，否则 RUNNING。 */
    public static ProtocolA2AChainDto from(String tenantId, String chainId, List<A2ATask> tasks) {
        List<A2ATask> safe = tasks == null ? List.of() : tasks;
        A2ATask failed = safe.stream().filter(A2ATask::failed).findFirst().orElse(null);
        A2ATask last = safe.isEmpty() ? null : safe.get(safe.size() - 1);
        String finalResult = last != null && last.completed() ? last.result() : null;
        String traceId = safe.isEmpty() ? null : safe.get(0).traceId();
        return new ProtocolA2AChainDto(
                chainId,
                tenantId,
                traceId,
                aggregateStatus(safe),
                failed == null ? null : failed.failureNode(),
                failed == null ? null : failed.failureReason(),
                safe.size(),
                finalResult,
                createdAt(safe),
                finishedAt(safe),
                safe.stream().map(ProtocolA2ATaskDto::from).toList());
    }

    private static String aggregateStatus(List<A2ATask> tasks) {
        if (tasks.isEmpty()) {
            return null;
        }
        if (tasks.stream().anyMatch(A2ATask::failed)) {
            return A2ATaskStatus.FAILED.name();
        }
        if (tasks.stream().allMatch(A2ATask::completed)) {
            return A2ATaskStatus.COMPLETED.name();
        }
        return "RUNNING";
    }

    private static long createdAt(List<A2ATask> tasks) {
        return tasks.stream().mapToLong(A2ATask::createdAtMillis).filter(value -> value > 0).min().orElse(0L);
    }

    private static long finishedAt(List<A2ATask> tasks) {
        return tasks.stream().mapToLong(A2ATask::finishedAtMillis).max().orElse(0L);
    }
}
