package com.jn.harness.governance.approval;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * 人工在环审批服务：创建审批任务、批准/拒绝、超时扫描与批准后一次性核销。
 */
public class ApprovalService {

    public static final Duration DEFAULT_TTL = Duration.ofMinutes(5);

    private final Map<String, ApprovalTask> tasks = new ConcurrentHashMap<>();
    private final Clock clock;

    public ApprovalService() {
        this(Clock.systemUTC());
    }

    public ApprovalService(Clock clock) {
        this.clock = clock;
    }

    public ApprovalTask create(String executionId, String tenantId, String agentId, String toolId,
                               Map<String, Object> params, String reason) {
        return create(executionId, tenantId, agentId, toolId, params, reason, DEFAULT_TTL);
    }

    public ApprovalTask create(String executionId, String tenantId, String agentId, String toolId,
                               Map<String, Object> params, String reason, Duration ttl) {
        Instant now = Instant.now(clock);
        Duration effectiveTtl = ttl == null || ttl.isNegative() || ttl.isZero() ? DEFAULT_TTL : ttl;
        ApprovalTask task = new ApprovalTask("approval-" + UUID.randomUUID(), executionId, tenantId, agentId,
                toolId, params, reason, now, now.plus(effectiveTtl));
        tasks.put(task.taskId(), task);
        return task;
    }

    public ApprovalTask get(String taskId) {
        return taskId == null ? null : tasks.get(taskId);
    }

    /** 批准任务；任务不存在、已结束或已超时均拒绝。 */
    public synchronized ApprovalTask approve(String taskId, String approver) {
        ApprovalTask task = requireTask(taskId);
        Instant now = Instant.now(clock);
        refreshTimeout(task, now);
        if (task.status() != ApprovalStatus.PENDING) {
            if (task.status() == ApprovalStatus.TIMED_OUT) {
                throw new HarnessException(ErrorCode.APPROVAL_TIMEOUT, "审批任务已超时: " + taskId);
            }
            throw new HarnessException(ErrorCode.INVALID_STATE_TRANSITION, "审批任务已结束: " + task.status());
        }
        if (approver == null || approver.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "审批人不能为空");
        }
        task.approve(approver, now);
        return task;
    }

    public synchronized ApprovalTask reject(String taskId, String approver) {
        ApprovalTask task = requireTask(taskId);
        Instant now = Instant.now(clock);
        refreshTimeout(task, now);
        if (task.status() != ApprovalStatus.PENDING) {
            throw new HarnessException(ErrorCode.INVALID_STATE_TRANSITION, "审批任务已结束: " + task.status());
        }
        task.reject(approver, now);
        return task;
    }

    /** 超时扫描：将超过有效期仍未处理的 PENDING 任务标记为 TIMED_OUT。 */
    public synchronized List<ApprovalTask> scanTimeouts() {
        Instant now = Instant.now(clock);
        List<ApprovalTask> timedOut = new ArrayList<>();
        for (ApprovalTask task : tasks.values()) {
            if (task.status() == ApprovalStatus.PENDING && task.isExpired(now)) {
                task.timeout(now);
                timedOut.add(task);
            }
        }
        return timedOut;
    }

    /** 按租户列出审批任务（createdAt 倒序只读快照，状态口径与 effectiveStatus 一致）。 */
    public synchronized List<ApprovalTask> listForTenant(String tenantId) {
        return snapshot(task -> task.tenantId() != null && task.tenantId().equals(tenantId));
    }

    /** 列出全部审批任务（createdAt 倒序只读快照，状态口径与 effectiveStatus 一致）。 */
    public synchronized List<ApprovalTask> listAll() {
        return snapshot(task -> true);
    }

    private List<ApprovalTask> snapshot(Predicate<ApprovalTask> filter) {
        Instant now = Instant.now(clock);
        List<ApprovalTask> result = new ArrayList<>();
        for (ApprovalTask task : tasks.values()) {
            if (filter.test(task)) {
                refreshTimeout(task, now);
                result.add(task);
            }
        }
        result.sort(Comparator.comparing(ApprovalTask::createdAt).reversed());
        return List.copyOf(result);
    }

    /** 计算任务当前生效状态（PENDING 且已过期视为 TIMED_OUT）。 */
    public synchronized ApprovalStatus effectiveStatus(String taskId) {
        ApprovalTask task = get(taskId);
        if (task == null) {
            return null;
        }
        refreshTimeout(task, Instant.now(clock));
        return task.status();
    }

    public synchronized ApprovalStatus effectiveStatus(ApprovalTask task) {
        if (task == null) {
            return null;
        }
        refreshTimeout(task, Instant.now(clock));
        return task.status();
    }

    /**
     * 校验并一次性核销已批准的审批：绑定租户、工具与执行，防止跨调用复用。
     */
    public synchronized ApprovalTask consumeApproved(String taskId, String tenantId, String executionId, String toolId) {
        ApprovalTask task = get(taskId);
        if (task == null) {
            throw new HarnessException(ErrorCode.APPROVAL_REJECTED, "审批任务不存在: " + taskId);
        }
        Instant now = Instant.now(clock);
        refreshTimeout(task, now);
        if (task.status() == ApprovalStatus.TIMED_OUT) {
            throw new HarnessException(ErrorCode.APPROVAL_TIMEOUT, "审批超时，调用已终止: " + taskId);
        }
        if (task.status() == ApprovalStatus.REJECTED) {
            throw new HarnessException(ErrorCode.APPROVAL_REJECTED, "审批被拒绝，调用已终止: " + taskId);
        }
        if (task.status() == ApprovalStatus.CONSUMED) {
            throw new HarnessException(ErrorCode.APPROVAL_REJECTED, "审批已被使用，不可重复执行: " + taskId);
        }
        if (task.status() != ApprovalStatus.APPROVED) {
            throw new HarnessException(ErrorCode.APPROVAL_REQUIRED, "审批尚未通过: " + taskId);
        }
        if (!equalsSafe(tenantId, task.tenantId()) || !equalsSafe(toolId, task.toolId())
                || (executionId != null && task.executionId() != null && !executionId.equals(task.executionId()))) {
            throw new HarnessException(ErrorCode.APPROVAL_REJECTED, "审批与调用不匹配，拒绝执行");
        }
        if (task.isExpired(now)) {
            task.timeout(now);
            throw new HarnessException(ErrorCode.APPROVAL_TIMEOUT, "审批已过有效期: " + taskId);
        }
        task.consume(now);
        return task;
    }

    private void refreshTimeout(ApprovalTask task, Instant now) {
        if (task.status() == ApprovalStatus.PENDING && task.isExpired(now)) {
            task.timeout(now);
        }
    }

    private ApprovalTask requireTask(String taskId) {
        ApprovalTask task = get(taskId);
        if (task == null) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "审批任务不存在: " + taskId);
        }
        return task;
    }

    private static boolean equalsSafe(String a, String b) {
        return a == null || b == null || a.equals(b);
    }
}
