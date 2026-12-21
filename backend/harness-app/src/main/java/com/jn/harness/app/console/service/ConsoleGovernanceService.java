package com.jn.harness.app.console.service;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.GovernanceApprovalConsumeRequest;
import com.jn.harness.app.console.dto.GovernanceApprovalCreateRequest;
import com.jn.harness.app.console.dto.GovernanceApprovalDecisionRequest;
import com.jn.harness.app.console.dto.GovernanceApprovalDto;
import com.jn.harness.app.console.dto.GovernanceCredentialConsumeRequest;
import com.jn.harness.app.console.dto.GovernanceCredentialConsumedDto;
import com.jn.harness.app.console.dto.GovernanceCredentialIssueRequest;
import com.jn.harness.app.console.dto.GovernanceCredentialMetadataDto;
import com.jn.harness.app.console.dto.GovernanceDecideRequest;
import com.jn.harness.app.console.dto.GovernanceDecideResponse;
import com.jn.harness.app.console.dto.GovernanceDecisionDto;
import com.jn.harness.app.console.dto.GovernanceIssuedCredentialDto;
import com.jn.harness.app.console.dto.GovernanceOverviewDto;
import com.jn.harness.app.console.dto.GovernancePolicyDto;
import com.jn.harness.app.console.dto.GovernanceSubjectDto;
import com.jn.harness.app.console.dto.GovernanceToolDto;
import com.jn.harness.app.console.journal.ConsoleCredentialJournal;
import com.jn.harness.app.console.journal.ConsoleCredentialJournal.CredentialRecord;
import com.jn.harness.app.console.journal.ConsoleDecisionJournal;
import com.jn.harness.app.console.journal.SubjectSnapshot;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.HashUtils;
import com.jn.harness.governance.approval.ApprovalService;
import com.jn.harness.governance.approval.ApprovalStatus;
import com.jn.harness.governance.approval.ApprovalTask;
import com.jn.harness.governance.credential.CredentialClaims;
import com.jn.harness.governance.credential.CredentialService;
import com.jn.harness.governance.credential.IssuedCredential;
import com.jn.harness.governance.decision.DecideKernel;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.model.DecideRequest;
import com.jn.harness.governance.model.DecideResult;
import com.jn.harness.governance.model.DecisionContext;
import com.jn.harness.governance.model.Effect;
import com.jn.harness.governance.model.Subject;
import com.jn.harness.governance.model.ToolAction;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.model.ToolObject;
import com.jn.harness.governance.policy.PolicyManager;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.observability.audit.AuditService;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 工具治理控制台服务：封装判定模拟、八环归一化、一次性凭据签发/核销与人工审批生命周期，
 * 所有判定与凭据元数据仅保存掩码与摘要，跨租户单资源统一返回 NOT_FOUND。
 */
@Service
public class ConsoleGovernanceService {

    public static final String RING_PASSED = "PASSED";
    public static final String RING_SHORT_CIRCUITED = "SHORT_CIRCUITED";
    public static final String RING_NOT_EXECUTED = "NOT_EXECUTED";

    private static final List<String> RINGS = List.of(
            DecideKernel.RING_1_BLACKLIST,
            DecideKernel.RING_2_REGISTRATION,
            DecideKernel.RING_3_ROLE_RISK,
            DecideKernel.RING_4_TENANT,
            DecideKernel.RING_5_PARAMS,
            DecideKernel.RING_6_QUOTA,
            DecideKernel.RING_7_TAINT_SINK,
            DecideKernel.RING_8_APPROVAL);

    private static final String DEFAULT_AGENT_ID = "console-agent";
    private static final long DEFAULT_BUDGET = 1000L;
    private static final String DEFAULT_APPROVAL_REASON = "控制台演示人工审批任务";

    private static final String ACTION_DECIDE = "governance.decide";
    private static final String ACTION_CREDENTIAL_ISSUE = "governance.credential.issue";
    private static final String ACTION_CREDENTIAL_CONSUME = "governance.credential.consume";
    private static final String ACTION_APPROVAL_CREATE = "governance.approval.create";
    private static final String ACTION_APPROVAL_APPROVE = "governance.approval.approve";
    private static final String ACTION_APPROVAL_REJECT = "governance.approval.reject";
    private static final String ACTION_APPROVAL_CONSUME = "governance.approval.consume";

    private final GovernanceFacade governanceFacade;
    private final AuditService auditService;
    private final ConsoleDecisionJournal decisionJournal;
    private final ConsoleCredentialJournal credentialJournal;

    public ConsoleGovernanceService(GovernanceFacade governanceFacade, AuditService auditService,
                                    ConsoleDecisionJournal decisionJournal,
                                    ConsoleCredentialJournal credentialJournal) {
        this.governanceFacade = governanceFacade;
        this.auditService = auditService;
        this.decisionJournal = decisionJournal;
        this.credentialJournal = credentialJournal;
    }

    // ------------------------------------------------------------------ 概览 / 工具 / 策略

    public GovernanceOverviewDto overview(ConsoleRequestContext context) {
        ToolRegistry registry = governanceFacade.registry();
        PolicyManager policies = governanceFacade.policies();
        ApprovalService approvals = governanceFacade.approvals();
        int executableCount = registry.executableTools().size();
        int planOnlyCount = registry.planOnlyTools().size();
        List<ApprovalTask> tenantApprovals = approvals.listForTenant(context.tenantId());
        int pendingCount = 0;
        for (ApprovalTask task : tenantApprovals) {
            if (approvals.effectiveStatus(task) == ApprovalStatus.PENDING) {
                pendingCount++;
            }
        }
        return new GovernanceOverviewDto(
                policies.currentVersion(),
                policies.alerts().size(),
                executableCount,
                planOnlyCount,
                executableCount + planOnlyCount,
                tenantApprovals.size(),
                pendingCount,
                decisionJournal.countForTenant(context.tenantId()),
                credentialJournal.countForTenant(context.tenantId()),
                RINGS);
    }

    public ConsoleListDto<GovernanceToolDto> tools(ConsoleRequestContext context) {
        ToolRegistry registry = governanceFacade.registry();
        List<GovernanceToolDto> items = new ArrayList<>();
        for (ToolDefinition definition : registry.executableTools()) {
            items.add(GovernanceToolDto.from(definition, false));
        }
        for (ToolDefinition definition : registry.planOnlyTools()) {
            items.add(GovernanceToolDto.from(definition, true));
        }
        return ConsoleListDto.of(items);
    }

    public GovernancePolicyDto policies(ConsoleRequestContext context) {
        PolicyManager manager = governanceFacade.policies();
        return GovernancePolicyDto.from(manager.current(), manager.alerts());
    }

    // ------------------------------------------------------------------ 判定模拟与判定日志

    public GovernanceDecideResponse decide(ConsoleRequestContext context, GovernanceDecideRequest request) {
        if (request == null) {
            throw validation("body", "判定请求体不能为空");
        }
        String toolId = requireText(request.toolId(), "toolId", "判定请求缺少工具标识");
        Map<String, Object> params = cleanParams(request.params());
        Subject subject = resolveSubject(context, request.subject(), null);
        DecisionContext decisionContext = resolveContext(request.context());
        String traceId = context.traceId();
        String executionId = hasText(request.executionId())
                ? request.executionId().trim() : "exec-" + subject.agentId();
        ToolObject object = new ToolObject(toolId, blankToNull(request.resourceUrn()), params);
        DecideRequest decideRequest = new DecideRequest(subject, object, decisionContext, traceId, executionId);
        DecideResult result = governanceFacade.enforce(decideRequest);

        IssuedCredential issued = result.credential();
        GovernanceIssuedCredentialDto issuedDto = null;
        if (issued != null) {
            credentialJournal.record(issued.jti(), context.tenantId(), toolId, executionId, traceId,
                    SubjectSnapshot.from(subject), params, issued.paramsDigest(), issued.token(),
                    issued.issuedAt(), issued.expiresAt());
            issuedDto = new GovernanceIssuedCredentialDto(
                    issued.jti(),
                    issued.token(),
                    ConsoleCredentialJournal.maskToken(issued.token()),
                    issued.audience(),
                    context.tenantId(),
                    issued.toolId(),
                    issued.traceId(),
                    executionId,
                    issued.paramsDigest(),
                    issued.issuedAt(),
                    issued.expiresAt(),
                    ConsoleCredentialJournal.STATUS_ISSUED,
                    GovernanceSubjectDto.from(subject));
        }

        String decisionId = "decision-" + UUID.randomUUID();
        Instant createdAt = Instant.now();
        ConsoleDecisionJournal.DecisionRecord record = new ConsoleDecisionJournal.DecisionRecord(
                decisionId,
                context.tenantId(),
                toolId,
                CredentialService.paramsDigest(params),
                SubjectSnapshot.from(subject),
                ConsoleDecisionJournal.ContextSnapshot.from(decisionContext),
                result.effect() == null ? null : result.effect().name(),
                conclusionOf(result),
                result.derivedAction() == null ? null : result.derivedAction().name(),
                result.riskLevel() == null ? null : result.riskLevel().name(),
                result.reason(),
                result.hitRing(),
                result.hitRuleId(),
                result.denyRuleId(),
                result.errorCode() == null ? null : result.errorCode().name(),
                normalizeRings(result),
                issued == null ? null : issued.jti(),
                result.approvalTaskId(),
                traceId,
                executionId,
                createdAt);
        decisionJournal.append(record);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", ACTION_DECIDE);
        detail.put("success", true);
        detail.put("decisionId", decisionId);
        detail.put("toolId", toolId);
        putIfPresent(detail, "effect", record.effect());
        putIfPresent(detail, "conclusion", record.conclusion());
        putIfPresent(detail, "hitRing", record.hitRing());
        putIfPresent(detail, "errorCode", record.errorCode());
        putIfPresent(detail, "credentialId", record.credentialId());
        putIfPresent(detail, "approvalTaskId", record.approvalTaskId());
        putIfPresent(detail, "traceId", traceId);
        auditService.appendSimple(executionId, context.tenantId(), context.userId(), subject.agentId(),
                AuditService.CATEGORY_TOOL_DECISION, "控制台治理判定模拟: " + toolId, detail);
        return GovernanceDecideResponse.from(record, issuedDto);
    }

    public ConsoleListDto<GovernanceDecisionDto> decisions(ConsoleRequestContext context) {
        List<GovernanceDecisionDto> items = decisionJournal.listForTenant(context.tenantId()).stream()
                .map(GovernanceDecisionDto::from)
                .toList();
        return ConsoleListDto.of(items);
    }

    public GovernanceDecisionDto decision(ConsoleRequestContext context, String decisionId) {
        return decisionJournal.find(context.tenantId(), decisionId)
                .map(GovernanceDecisionDto::from)
                .orElseThrow(() -> ConsoleRequestContext.notFound("治理判定记录", decisionId));
    }

    // ------------------------------------------------------------------ 一次性凭据

    public ConsoleListDto<GovernanceCredentialMetadataDto> credentials(ConsoleRequestContext context) {
        List<GovernanceCredentialMetadataDto> items = credentialJournal.listForTenant(context.tenantId()).stream()
                .map(GovernanceCredentialMetadataDto::from)
                .toList();
        return ConsoleListDto.of(items);
    }

    public GovernanceIssuedCredentialDto issueCredential(ConsoleRequestContext context,
                                                        GovernanceCredentialIssueRequest request) {
        if (request == null) {
            throw validation("body", "凭据签发请求体不能为空");
        }
        String toolId = requireText(request.toolId(), "toolId", "凭据签发缺少工具标识");
        Map<String, Object> params = cleanParams(request.params());
        Subject subject = resolveSubject(context, request.subject(), null);
        String traceId = hasText(request.traceId()) ? request.traceId().trim() : context.traceId();
        String executionId = hasText(request.executionId())
                ? request.executionId().trim() : "exec-" + subject.agentId();
        Duration ttl = resolveTtl(request.ttlSeconds(), "凭据有效期必须大于 0 秒");
        ToolObject object = new ToolObject(toolId, blankToNull(request.resourceUrn()), params);
        IssuedCredential issued = governanceFacade.credentials()
                .issue(subject, object, traceId, executionId, ttl);
        credentialJournal.record(issued.jti(), context.tenantId(), toolId, executionId, traceId,
                SubjectSnapshot.from(subject), params, issued.paramsDigest(), issued.token(),
                issued.issuedAt(), issued.expiresAt());

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", ACTION_CREDENTIAL_ISSUE);
        detail.put("success", true);
        detail.put("credentialId", issued.jti());
        detail.put("toolId", toolId);
        detail.put("executionId", executionId);
        putIfPresent(detail, "traceId", traceId);
        putIfPresent(detail, "audience", issued.audience());
        putIfPresent(detail, "expiresAt", issued.expiresAt() == null ? null : issued.expiresAt().toString());
        auditService.appendSimple(executionId, context.tenantId(), context.userId(), subject.agentId(),
                ConsoleRequestContext.CONSOLE_ACTION, "控制台签发一次性执行凭据: " + toolId, detail);
        return new GovernanceIssuedCredentialDto(
                issued.jti(),
                issued.token(),
                ConsoleCredentialJournal.maskToken(issued.token()),
                issued.audience(),
                context.tenantId(),
                issued.toolId(),
                issued.traceId(),
                executionId,
                issued.paramsDigest(),
                issued.issuedAt(),
                issued.expiresAt(),
                ConsoleCredentialJournal.STATUS_ISSUED,
                GovernanceSubjectDto.from(subject));
    }

    public GovernanceCredentialConsumedDto consumeCredential(ConsoleRequestContext context,
                                                             GovernanceCredentialConsumeRequest request) {
        if (request == null) {
            throw validation("body", "凭据核销请求体不能为空");
        }
        String token = requireText(request.token(), "token", "凭据核销缺少 token");
        String toolId = requireText(request.toolId(), "toolId", "凭据核销缺少工具标识");
        String traceId = requireText(request.traceId(), "traceId", "凭据核销缺少 trace 标识");
        Map<String, Object> params = cleanParams(request.params());
        Optional<CredentialRecord> known =
                credentialJournal.findByTokenDigest(context.tenantId(), HashUtils.sha256Hex(token));
        Subject subject = resolveSubject(context, request.subject(), known.map(CredentialRecord::subject).orElse(null));
        String audience = CredentialService.audience(subject);
        String executionId = hasText(request.executionId())
                ? request.executionId().trim()
                : known.map(CredentialRecord::executionId)
                        .filter(ConsoleGovernanceService::hasText)
                        .orElse("exec-" + subject.agentId());
        String knownCredentialId = known.map(CredentialRecord::credentialId).orElse(null);
        try {
            CredentialClaims claims = governanceFacade.credentials()
                    .consume(token, audience, toolId, traceId, params);
            Instant consumedAt = Instant.now();
            Instant recordedConsumedAt = credentialJournal
                    .markConsumed(context.tenantId(), claims.jti(), consumedAt)
                    .map(CredentialRecord::consumedAt)
                    .orElse(consumedAt);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("action", ACTION_CREDENTIAL_CONSUME);
            detail.put("success", true);
            detail.put("credentialId", claims.jti());
            detail.put("toolId", toolId);
            detail.put("traceId", traceId);
            detail.put("status", ConsoleCredentialJournal.STATUS_CONSUMED);
            putIfPresent(detail, "executionId", claims.executionId());
            auditService.appendSimple(claims.executionId(), context.tenantId(), context.userId(), claims.agentId(),
                    AuditService.CATEGORY_TOOL_RESULT, "控制台核销一次性执行凭据: " + claims.jti(), detail);
            return new GovernanceCredentialConsumedDto(
                    ConsoleCredentialJournal.STATUS_CONSUMED,
                    claims.jti(),
                    claims.tenantId(),
                    claims.toolId(),
                    claims.traceId(),
                    claims.executionId(),
                    claims.userId(),
                    claims.agentId(),
                    claims.chainId(),
                    claims.depth(),
                    claims.audience(),
                    claims.paramsDigest(),
                    claims.issuedAt(),
                    claims.expiresAt(),
                    recordedConsumedAt);
        } catch (HarnessException ex) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("action", ACTION_CREDENTIAL_CONSUME);
            detail.put("success", false);
            detail.put("toolId", toolId);
            detail.put("traceId", traceId);
            detail.put("errorCode", ex.errorCode().name());
            putIfPresent(detail, "credentialId", knownCredentialId);
            putIfPresent(detail, "executionId", executionId);
            auditService.appendSimple(executionId, context.tenantId(), context.userId(), subject.agentId(),
                    AuditService.CATEGORY_TOOL_RESULT, "控制台凭据核销失败: " + toolId, detail);
            throw ex;
        }
    }

    // ------------------------------------------------------------------ 人工审批

    public ConsoleListDto<GovernanceApprovalDto> approvals(ConsoleRequestContext context) {
        ApprovalService service = governanceFacade.approvals();
        List<GovernanceApprovalDto> items = service.listForTenant(context.tenantId()).stream()
                .map(task -> GovernanceApprovalDto.from(task, service.effectiveStatus(task)))
                .toList();
        return ConsoleListDto.of(items);
    }

    public GovernanceApprovalDto approval(ConsoleRequestContext context, String taskId) {
        ApprovalService service = governanceFacade.approvals();
        ApprovalTask task = requireApproval(context, taskId);
        return GovernanceApprovalDto.from(task, service.effectiveStatus(task));
    }

    public GovernanceApprovalDto createApproval(ConsoleRequestContext context,
                                                GovernanceApprovalCreateRequest request) {
        if (request == null) {
            throw validation("body", "审批任务创建请求体不能为空");
        }
        String toolId = requireText(request.toolId(), "toolId", "审批任务缺少工具标识");
        Map<String, Object> params = cleanParams(request.params());
        String agentId = hasText(request.agentId()) ? request.agentId().trim() : DEFAULT_AGENT_ID;
        String executionId = blankToNull(request.executionId());
        String reason = hasText(request.reason()) ? request.reason().trim() : DEFAULT_APPROVAL_REASON;
        Duration ttl = resolveTtl(request.ttlSeconds(), "审批有效期必须大于 0 秒");
        ApprovalTask task = governanceFacade.approvals()
                .create(executionId, context.tenantId(), agentId, toolId, params, reason, ttl);
        auditApproval(context, task, ACTION_APPROVAL_CREATE, true, null,
                "控制台创建人工审批任务: " + task.taskId());
        return GovernanceApprovalDto.from(task, task.status());
    }

    public GovernanceApprovalDto approveApproval(ConsoleRequestContext context, String taskId,
                                                 GovernanceApprovalDecisionRequest request) {
        ApprovalTask existing = requireApproval(context, taskId);
        String approver = request != null && hasText(request.approver())
                ? request.approver().trim() : context.userId();
        try {
            ApprovalTask task = governanceFacade.approvals().approve(existing.taskId(), approver);
            auditApproval(context, task, ACTION_APPROVAL_APPROVE, true, null,
                    "控制台批准人工审批任务: " + task.taskId());
            return GovernanceApprovalDto.from(task, governanceFacade.approvals().effectiveStatus(task));
        } catch (HarnessException ex) {
            auditApproval(context, existing, ACTION_APPROVAL_APPROVE, false, ex.errorCode().name(),
                    "控制台批准人工审批任务失败: " + existing.taskId());
            throw ex;
        }
    }

    public GovernanceApprovalDto rejectApproval(ConsoleRequestContext context, String taskId,
                                                GovernanceApprovalDecisionRequest request) {
        ApprovalTask existing = requireApproval(context, taskId);
        String approver = request != null && hasText(request.approver())
                ? request.approver().trim() : context.userId();
        try {
            ApprovalTask task = governanceFacade.approvals().reject(existing.taskId(), approver);
            auditApproval(context, task, ACTION_APPROVAL_REJECT, true, null,
                    "控制台拒绝人工审批任务: " + task.taskId());
            return GovernanceApprovalDto.from(task, governanceFacade.approvals().effectiveStatus(task));
        } catch (HarnessException ex) {
            auditApproval(context, existing, ACTION_APPROVAL_REJECT, false, ex.errorCode().name(),
                    "控制台拒绝人工审批任务失败: " + existing.taskId());
            throw ex;
        }
    }

    public GovernanceApprovalDto consumeApproval(ConsoleRequestContext context, String taskId,
                                                 GovernanceApprovalConsumeRequest request) {
        ApprovalTask existing = requireApproval(context, taskId);
        String executionId = request != null && hasText(request.executionId())
                ? request.executionId().trim() : existing.executionId();
        String toolId = request != null && hasText(request.toolId())
                ? request.toolId().trim() : existing.toolId();
        try {
            ApprovalTask task = governanceFacade.approvals()
                    .consumeApproved(existing.taskId(), context.tenantId(), executionId, toolId);
            auditApproval(context, task, ACTION_APPROVAL_CONSUME, true, null,
                    "控制台核销人工审批任务: " + task.taskId());
            return GovernanceApprovalDto.from(task, governanceFacade.approvals().effectiveStatus(task));
        } catch (HarnessException ex) {
            auditApproval(context, existing, ACTION_APPROVAL_CONSUME, false, ex.errorCode().name(),
                    "控制台核销人工审批任务失败: " + existing.taskId());
            throw ex;
        }
    }

    // ------------------------------------------------------------------ 内部辅助

    private ApprovalTask requireApproval(ConsoleRequestContext context, String taskId) {
        if (!hasText(taskId)) {
            throw ConsoleRequestContext.notFound("审批任务", taskId);
        }
        ApprovalTask task = governanceFacade.approvals().get(taskId.trim());
        if (task == null || task.tenantId() == null || !task.tenantId().equals(context.tenantId())) {
            throw ConsoleRequestContext.notFound("审批任务", taskId);
        }
        return task;
    }

    private void auditApproval(ConsoleRequestContext context, ApprovalTask task, String action, boolean success,
                               String errorCode, String summary) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", action);
        detail.put("success", success);
        detail.put("taskId", task.taskId());
        putIfPresent(detail, "toolId", task.toolId());
        putIfPresent(detail, "executionId", task.executionId());
        putIfPresent(detail, "agentId", task.agentId());
        putIfPresent(detail, "status", task.status() == null ? null : task.status().name());
        putIfPresent(detail, "approver", task.approver());
        putIfPresent(detail, "errorCode", errorCode);
        String agentId = hasText(task.agentId()) ? task.agentId() : DEFAULT_AGENT_ID;
        auditService.appendSimple(task.executionId(), context.tenantId(), context.userId(), agentId,
                AuditService.CATEGORY_APPROVAL, summary, detail);
    }

    private Subject resolveSubject(ConsoleRequestContext context, GovernanceDecideRequest.SubjectInput input,
                                   SubjectSnapshot base) {
        String userId = base != null && hasText(base.userId()) ? base.userId() : context.userId();
        String agentId = base != null && hasText(base.agentId()) ? base.agentId() : DEFAULT_AGENT_ID;
        ActorRole role = base != null && base.role() != null ? base.role() : context.role();
        String chainId = base == null ? null : base.chainId();
        int depth = base == null ? 0 : base.depth();
        Set<String> permissions = base == null ? Set.of("*") : base.permissions();
        Set<String> allowedTools = base == null ? Set.of("*") : base.allowedTools();
        long budget = base == null ? DEFAULT_BUDGET : base.budget();
        if (input != null) {
            if (hasText(input.userId())) {
                userId = input.userId().trim();
            }
            if (hasText(input.agentId())) {
                agentId = input.agentId().trim();
            }
            if (hasText(input.role())) {
                role = parseRole(input.role(), "subject.role");
            }
            if (hasText(input.chainId())) {
                chainId = input.chainId().trim();
            }
            if (input.depth() != null) {
                if (input.depth() < 0) {
                    throw validation("subject.depth", "主体链深不能为负数");
                }
                depth = input.depth();
            }
            if (input.permissions() != null) {
                permissions = cleanSet(input.permissions(), "subject.permissions");
            }
            if (input.allowedTools() != null) {
                allowedTools = cleanSet(input.allowedTools(), "subject.allowedTools");
            }
            if (input.budget() != null) {
                if (input.budget() < 0) {
                    throw validation("subject.budget", "任务预算不能为负数");
                }
                budget = input.budget();
            }
        }
        return new Subject(userId, agentId, context.tenantId(), role, chainId, depth, permissions, allowedTools, budget);
    }

    private DecisionContext resolveContext(GovernanceDecideRequest.ContextInput input) {
        DecisionContext decisionContext = DecisionContext.standard();
        if (input == null) {
            return decisionContext;
        }
        if (input.changeWindowFrozen() != null) {
            decisionContext = decisionContext.withFrozenWindow(input.changeWindowFrozen());
        }
        if (input.tainted() != null) {
            decisionContext = decisionContext.withTainted(input.tainted());
        }
        if (input.ticketId() != null) {
            decisionContext = decisionContext.withTicket(blankToNull(input.ticketId()));
        }
        if (input.quotaRemaining() != null) {
            decisionContext = decisionContext.withQuota(input.quotaRemaining());
        }
        if (input.approvalTaskId() != null) {
            decisionContext = decisionContext.withApprovalTask(blankToNull(input.approvalTaskId()));
        }
        if (input.declaredAction() != null) {
            decisionContext = decisionContext.withDeclaredAction(blankToNull(input.declaredAction()));
        }
        if (input.expectedToolFingerprint() != null) {
            decisionContext = decisionContext.withExpectedFingerprint(blankToNull(input.expectedToolFingerprint()));
        }
        return decisionContext;
    }

    private static List<ConsoleDecisionJournal.RingStep> normalizeRings(DecideResult result) {
        Set<String> executed = new HashSet<>(result.ringTrace());
        boolean shortCircuited = result.effect() != Effect.ALLOW;
        List<ConsoleDecisionJournal.RingStep> steps = new ArrayList<>(RINGS.size());
        for (String ring : RINGS) {
            String status;
            if (!executed.contains(ring)) {
                status = RING_NOT_EXECUTED;
            } else if (shortCircuited && ring.equals(result.hitRing())) {
                status = RING_SHORT_CIRCUITED;
            } else {
                status = RING_PASSED;
            }
            steps.add(new ConsoleDecisionJournal.RingStep(ring, status));
        }
        return List.copyOf(steps);
    }

    private static String conclusionOf(DecideResult result) {
        if (result.effect() == Effect.ALLOW) {
            return "ALLOW";
        }
        if (result.effect() == Effect.REQUIRE_APPROVAL) {
            return "REQUIRE_APPROVAL";
        }
        if (result.derivedAction() == ToolAction.PLAN_ONLY) {
            return "PLAN_ONLY";
        }
        return "DENY";
    }

    private static Duration resolveTtl(Long ttlSeconds, String message) {
        if (ttlSeconds == null) {
            return null;
        }
        if (ttlSeconds <= 0) {
            throw validation("ttlSeconds", message);
        }
        return Duration.ofSeconds(ttlSeconds);
    }

    private static Map<String, Object> cleanParams(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> cleaned = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank()) {
                throw validation("params", "参数名不能为空");
            }
            if (entry.getValue() != null) {
                cleaned.put(key, entry.getValue());
            }
        }
        return Map.copyOf(cleaned);
    }

    private static Set<String> cleanSet(Set<String> values, String field) {
        if (values == null || values.isEmpty()) {
            return Set.of();
        }
        Set<String> cleaned = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null || value.isBlank()) {
                throw validation(field, "集合元素不能为空");
            }
            cleaned.add(value.trim());
        }
        return Set.copyOf(cleaned);
    }

    private static ActorRole parseRole(String role, String field) {
        try {
            return ActorRole.valueOf(role.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw validation(field, "不支持的主体角色: " + role);
        }
    }

    private static String requireText(String value, String field, String message) {
        if (!hasText(value)) {
            throw validation(field, message);
        }
        return value.trim();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static void putIfPresent(Map<String, Object> detail, String key, Object value) {
        if (value != null) {
            detail.put(key, value);
        }
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
