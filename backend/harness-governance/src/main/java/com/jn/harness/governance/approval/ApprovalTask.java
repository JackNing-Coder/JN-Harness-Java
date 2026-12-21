package com.jn.harness.governance.approval;

import java.time.Instant;
import java.util.Map;

/** 人工在环审批任务。 */
public final class ApprovalTask {

    private final String taskId;
    private final String executionId;
    private final String tenantId;
    private final String agentId;
    private final String toolId;
    private final Map<String, Object> params;
    private final String reason;
    private final Instant createdAt;
    private final Instant expiresAt;
    private ApprovalStatus status = ApprovalStatus.PENDING;
    private String approver;
    private Instant resolvedAt;

    ApprovalTask(String taskId, String executionId, String tenantId, String agentId, String toolId,
                 Map<String, Object> params, String reason, Instant createdAt, Instant expiresAt) {
        this.taskId = taskId;
        this.executionId = executionId;
        this.tenantId = tenantId;
        this.agentId = agentId;
        this.toolId = toolId;
        this.params = params == null ? Map.of() : Map.copyOf(params);
        this.reason = reason;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
    }

    public String taskId() { return taskId; }
    public String executionId() { return executionId; }
    public String tenantId() { return tenantId; }
    public String agentId() { return agentId; }
    public String toolId() { return toolId; }
    public Map<String, Object> params() { return params; }
    public String reason() { return reason; }
    public Instant createdAt() { return createdAt; }
    public Instant expiresAt() { return expiresAt; }
    public ApprovalStatus status() { return status; }
    public String approver() { return approver; }
    public Instant resolvedAt() { return resolvedAt; }

    synchronized void approve(String approver, Instant now) {
        this.status = ApprovalStatus.APPROVED;
        this.approver = approver;
        this.resolvedAt = now;
    }

    synchronized void reject(String approver, Instant now) {
        this.status = ApprovalStatus.REJECTED;
        this.approver = approver;
        this.resolvedAt = now;
    }

    synchronized void timeout(Instant now) {
        this.status = ApprovalStatus.TIMED_OUT;
        this.resolvedAt = now;
    }

    synchronized void consume(Instant now) {
        this.status = ApprovalStatus.CONSUMED;
        this.resolvedAt = now;
    }

    synchronized boolean isExpired(Instant now) {
        return expiresAt != null && now.isAfter(expiresAt);
    }
}
