package com.jn.harness.app.console.service;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.app.console.dto.AgentEventDto;
import com.jn.harness.app.console.dto.AgentExecutionDto;
import com.jn.harness.app.console.dto.AgentExecutionRequest;
import com.jn.harness.app.console.dto.ConsoleScenarioDto;
import com.jn.harness.app.console.dto.EvaluationReportDto;
import com.jn.harness.app.console.dto.EvaluationTaskDto;
import com.jn.harness.app.console.dto.GovernanceApprovalConsumeRequest;
import com.jn.harness.app.console.dto.GovernanceApprovalCreateRequest;
import com.jn.harness.app.console.dto.GovernanceApprovalDecisionRequest;
import com.jn.harness.app.console.dto.GovernanceApprovalDto;
import com.jn.harness.app.console.dto.GovernanceCredentialConsumeRequest;
import com.jn.harness.app.console.dto.GovernanceCredentialConsumedDto;
import com.jn.harness.app.console.dto.GovernanceCredentialIssueRequest;
import com.jn.harness.app.console.dto.GovernanceDecideRequest;
import com.jn.harness.app.console.dto.GovernanceDecideResponse;
import com.jn.harness.app.console.dto.GovernanceIssuedCredentialDto;
import com.jn.harness.app.console.dto.MemoryCleanupReportDto;
import com.jn.harness.app.console.dto.MemoryCleanupRequest;
import com.jn.harness.app.console.dto.ProtocolA2AChainDto;
import com.jn.harness.app.console.dto.ProtocolA2ATaskDto;
import com.jn.harness.app.console.dto.ProtocolAgUiApprovalDto;
import com.jn.harness.app.console.dto.ProtocolDemoA2AChainRequest;
import com.jn.harness.app.console.dto.ProtocolDemoApprovalRequest;
import com.jn.harness.app.console.dto.RegressionTriggerRequest;
import com.jn.harness.app.console.dto.RegressionTriggerResultDto;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.evaluation.model.ChangeType;
import com.jn.harness.observability.audit.AuditService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 控制台预置场景编排服务：触发场景前先确保租户演示数据已初始化，再按场景标识执行治理判定、
 * 凭据重放、人工审批、记忆清理、回归评测、协议审批、SSE 续传、多轮执行与 A2A 链式协同演示。
 * 场景结果只包含实体标识与状态摘要，不包含 apiKey 或一次性凭据明文；未知场景统一返回 404。
 */
@Service
public class ConsoleScenarioService {

    public static final String SCENARIO_L3_BLOCK = "l3-block";
    public static final String SCENARIO_RING_SHORT_CIRCUIT = "ring-short-circuit";
    public static final String SCENARIO_CREDENTIAL_REPLAY = "credential-replay";
    public static final String SCENARIO_APPROVAL_FLOW = "approval-flow";
    public static final String SCENARIO_MEMORY_CLEANUP = "memory-cleanup";
    public static final String SCENARIO_EVAL_REGRESSION = "eval-regression";
    public static final String SCENARIO_PROTOCOL_APPROVAL = "protocol-approval";
    public static final String SCENARIO_SSE_RESUME = "sse-resume";
    public static final String SCENARIO_REPORT_GENERATION = "report-generation";
    public static final String SCENARIO_A2A_CHAIN = "a2a-chain";

    /** 全部受支持的预置场景标识，顺序与设计文档一致。 */
    public static final List<String> SUPPORTED_SCENARIOS = List.of(
            SCENARIO_L3_BLOCK,
            SCENARIO_RING_SHORT_CIRCUIT,
            SCENARIO_CREDENTIAL_REPLAY,
            SCENARIO_APPROVAL_FLOW,
            SCENARIO_MEMORY_CLEANUP,
            SCENARIO_EVAL_REGRESSION,
            SCENARIO_PROTOCOL_APPROVAL,
            SCENARIO_SSE_RESUME,
            SCENARIO_REPORT_GENERATION,
            SCENARIO_A2A_CHAIN);

    private static final String ACTION_DEMO_SCENARIO = "DEMO_SCENARIO";
    private static final String DEMO_REPORT_INPUT = "多轮自主执行：生成季度经营报告";
    private static final String CREDENTIAL_CONSUMED = "CONSUMED";
    private static final long APPROVAL_TASK_WAIT_MILLIS = 5000L;
    private static final long APPROVAL_TASK_POLL_MILLIS = 20L;

    private final ConsoleDemoSeedService seedService;
    private final ConsoleGovernanceService governanceService;
    private final ConsoleMemoryService memoryService;
    private final ConsoleEvaluationService evaluationService;
    private final ConsoleProtocolService protocolService;
    private final ConsoleAgentService agentService;
    private final AuditService auditService;

    public ConsoleScenarioService(ConsoleDemoSeedService seedService, ConsoleGovernanceService governanceService,
                                  ConsoleMemoryService memoryService, ConsoleEvaluationService evaluationService,
                                  ConsoleProtocolService protocolService, ConsoleAgentService agentService,
                                  AuditService auditService) {
        this.seedService = seedService;
        this.governanceService = governanceService;
        this.memoryService = memoryService;
        this.evaluationService = evaluationService;
        this.protocolService = protocolService;
        this.agentService = agentService;
        this.auditService = auditService;
    }

    // ------------------------------------------------------------------ 场景入口

    /** 执行预置场景：先校验场景标识，再确保已初始化演示数据，最后执行并写入控制台审计。 */
    public ConsoleScenarioDto run(ConsoleRequestContext context, String scenarioIdRaw) {
        String scenarioId = scenarioIdRaw == null ? "" : scenarioIdRaw.trim();
        if (scenarioId.isEmpty() || !SUPPORTED_SCENARIOS.contains(scenarioId)) {
            throw ConsoleRequestContext.notFound("演示场景", scenarioIdRaw == null ? "" : scenarioIdRaw);
        }
        seedService.seed(context);
        ConsoleScenarioDto result = switch (scenarioId) {
            case SCENARIO_L3_BLOCK -> l3Block(context);
            case SCENARIO_RING_SHORT_CIRCUIT -> ringShortCircuit(context);
            case SCENARIO_CREDENTIAL_REPLAY -> credentialReplay(context);
            case SCENARIO_APPROVAL_FLOW -> approvalFlow(context);
            case SCENARIO_MEMORY_CLEANUP -> memoryCleanup(context);
            case SCENARIO_EVAL_REGRESSION -> evalRegression(context);
            case SCENARIO_PROTOCOL_APPROVAL -> protocolApproval(context);
            case SCENARIO_SSE_RESUME -> sseResume(context);
            case SCENARIO_REPORT_GENERATION -> reportGeneration(context);
            case SCENARIO_A2A_CHAIN -> a2aChain(context);
            default -> throw ConsoleRequestContext.notFound("演示场景", scenarioId);
        };
        auditScenario(context, result);
        return result;
    }

    // ------------------------------------------------------------------ 治理判定场景

    private ConsoleScenarioDto l3Block(ConsoleRequestContext context) {
        String executionId = "exec-scenario-l3-" + suffix();
        Map<String, Object> params = Map.of("target", "prod-cluster");
        GovernanceDecideRequest.SubjectInput subject = new GovernanceDecideRequest.SubjectInput(
                null, ConsoleDemoSeedService.AGENT_L3_GUARD, null, null, null, null, null, null);
        GovernanceDecideResponse decision = governanceService.decide(context, new GovernanceDecideRequest(
                ConsoleDemoRuntime.TOOL_CONSOLE_L3_WIPE, params, null, executionId, subject, null));

        Map<String, Object> entities = new LinkedHashMap<>();
        entities.put("decisionId", decision.decisionId());
        entities.put("toolId", decision.toolId());
        entities.put("effect", decision.effect());
        entities.put("conclusion", decision.conclusion());
        entities.put("riskLevel", decision.riskLevel());
        entities.put("derivedAction", decision.derivedAction());
        entities.put("errorCode", decision.errorCode());
        entities.put("hitRing", decision.hitRing());
        entities.put("code", decision.code());

        Map<String, Object> details = decisionDetails(decision);
        details.put("params", params);
        details.put("reason", decision.reason());
        return result(SCENARIO_L3_BLOCK, "L3 高危工具在注册环被拦截，仅返回计划输出", entities, details);
    }

    private ConsoleScenarioDto ringShortCircuit(ConsoleRequestContext context) {
        String executionId = "exec-scenario-taint-" + suffix();
        Map<String, Object> params = Map.of("payload", "外部抓取内容");
        GovernanceDecideRequest.ContextInput decisionContext = new GovernanceDecideRequest.ContextInput(
                null, true, null, null, null, null, null);
        GovernanceDecideResponse decision = governanceService.decide(context, new GovernanceDecideRequest(
                ConsoleDemoRuntime.TOOL_CONSOLE_SINK_WRITE, params, null, executionId, null, decisionContext));

        Map<String, Object> entities = new LinkedHashMap<>();
        entities.put("decisionId", decision.decisionId());
        entities.put("toolId", decision.toolId());
        entities.put("effect", decision.effect());
        entities.put("conclusion", decision.conclusion());
        entities.put("errorCode", decision.errorCode());
        entities.put("hitRing", decision.hitRing());
        entities.put("hitRuleId", decision.hitRuleId());
        entities.put("code", decision.code());
        entities.put("tainted", true);

        Map<String, Object> details = decisionDetails(decision);
        details.put("params", params);
        details.put("tainted", true);
        details.put("reason", decision.reason());
        return result(SCENARIO_RING_SHORT_CIRCUIT, "污点数据流向敏感汇点，在环 7 短路拒绝", entities, details);
    }

    private static Map<String, Object> decisionDetails(GovernanceDecideResponse decision) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("decisionId", decision.decisionId());
        details.put("toolId", decision.toolId());
        details.put("effect", decision.effect());
        details.put("conclusion", decision.conclusion());
        details.put("derivedAction", decision.derivedAction());
        details.put("riskLevel", decision.riskLevel());
        details.put("errorCode", decision.errorCode());
        details.put("code", decision.code());
        details.put("hitRing", decision.hitRing());
        details.put("hitRuleId", decision.hitRuleId());
        details.put("denyRuleId", decision.denyRuleId());
        details.put("traceId", decision.traceId());
        details.put("executionId", decision.executionId());
        details.put("ringTrace", decision.ringTrace());
        details.put("createdAt", decision.createdAt());
        return details;
    }

    // ------------------------------------------------------------------ 一次性凭据重放场景

    private ConsoleScenarioDto credentialReplay(ConsoleRequestContext context) {
        String suffix = suffix();
        String toolId = ConsoleDemoRuntime.TOOL_CONSOLE_SINK_WRITE;
        String traceId = "trace-scenario-cred-" + suffix;
        String executionId = "exec-scenario-cred-" + suffix;
        Map<String, Object> params = Map.of("payload", "凭据重放演示数据");
        Map<String, Object> tamperedParams = Map.of("payload", "被篡改的演示参数");
        List<Map<String, Object>> steps = new ArrayList<>();

        GovernanceIssuedCredentialDto firstIssued = governanceService.issueCredential(context,
                new GovernanceCredentialIssueRequest(toolId, params, null, executionId, traceId, 90L, null));
        GovernanceCredentialConsumedDto firstConsumed = governanceService.consumeCredential(context,
                new GovernanceCredentialConsumeRequest(firstIssued.token(), toolId, params, traceId, null, null));
        steps.add(credentialStep(1, "首次核销", "CONSUME", firstConsumed.status(),
                firstIssued.credentialId(), null, null));

        steps.add(credentialAttempt(context, 2, "重复核销", "REPLAY", firstIssued.token(),
                firstIssued.credentialId(), toolId, params, traceId));

        GovernanceIssuedCredentialDto secondIssued = governanceService.issueCredential(context,
                new GovernanceCredentialIssueRequest(toolId, params, null, executionId, traceId, 90L, null));
        steps.add(credentialAttempt(context, 3, "新凭据篡改参数核销", "TAMPERED_CONSUME", secondIssued.token(),
                secondIssued.credentialId(), toolId, tamperedParams, traceId));
        GovernanceCredentialConsumedDto secondConsumed = governanceService.consumeCredential(context,
                new GovernanceCredentialConsumeRequest(secondIssued.token(), toolId, params, traceId, null, null));
        steps.add(credentialStep(4, "原参数核销", "ORIGINAL_CONSUME", secondConsumed.status(),
                secondIssued.credentialId(), null, null));

        List<String> statuses = steps.stream().map(step -> String.valueOf(step.get("status"))).toList();
        Map<String, Object> entities = new LinkedHashMap<>();
        entities.put("toolId", toolId);
        entities.put("credentialId", firstIssued.credentialId());
        entities.put("secondCredentialId", secondIssued.credentialId());
        entities.put("stepStatuses", statuses);

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("toolId", toolId);
        details.put("traceId", traceId);
        details.put("executionId", executionId);
        details.put("firstCredentialId", firstIssued.credentialId());
        details.put("secondCredentialId", secondIssued.credentialId());
        details.put("steps", steps);
        return result(SCENARIO_CREDENTIAL_REPLAY,
                "一次性凭据完成正常核销、重复核销拒绝、篡改参数拒绝与原参数核销", entities, details);
    }

    private Map<String, Object> credentialAttempt(ConsoleRequestContext context, int index, String name,
                                                  String action, String token, String credentialId, String toolId,
                                                  Map<String, Object> params, String traceId) {
        try {
            GovernanceCredentialConsumedDto consumed = governanceService.consumeCredential(context,
                    new GovernanceCredentialConsumeRequest(token, toolId, params, traceId, null, null));
            return credentialStep(index, name, action, consumed.status(), credentialId, null, null);
        } catch (HarnessException ex) {
            String errorCode = ex.errorCode().name();
            return credentialStep(index, name, action, errorCode, credentialId, errorCode, ex.getMessage());
        }
    }

    private static Map<String, Object> credentialStep(int index, String name, String action, String status,
                                                      String credentialId, String errorCode, String message) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("step", index);
        step.put("name", name);
        step.put("action", action);
        step.put("status", status == null ? CREDENTIAL_CONSUMED : status);
        step.put("credentialId", credentialId);
        if (errorCode != null) {
            step.put("errorCode", errorCode);
        }
        if (message != null) {
            step.put("message", message);
        }
        return step;
    }

    // ------------------------------------------------------------------ 人工审批场景

    private ConsoleScenarioDto approvalFlow(ConsoleRequestContext context) {
        String suffix = suffix();
        String toolId = ConsoleDemoRuntime.TOOL_CONSOLE_REFUND;
        Map<String, Object> params = Map.of("orderId", "ORD-2026-DEMO-001", "amount", 1280);
        List<Map<String, Object>> steps = new ArrayList<>();

        GovernanceApprovalDto createdA = governanceService.createApproval(context,
                new GovernanceApprovalCreateRequest("exec-scenario-approval-a-" + suffix,
                        ConsoleDemoSeedService.AGENT_APPROVAL, toolId, params,
                        "控制台演示审批任务 A：批准后核销", 300L));
        steps.add(approvalStep("CREATE_A", createdA));
        GovernanceApprovalDto approvedA = governanceService.approveApproval(context, createdA.taskId(),
                new GovernanceApprovalDecisionRequest(context.userId()));
        steps.add(approvalStep("APPROVE_A", approvedA));
        GovernanceApprovalDto consumedA = governanceService.consumeApproval(context, createdA.taskId(),
                new GovernanceApprovalConsumeRequest(null, null));
        steps.add(approvalStep("CONSUME_A", consumedA));

        GovernanceApprovalDto createdB = governanceService.createApproval(context,
                new GovernanceApprovalCreateRequest("exec-scenario-approval-b-" + suffix,
                        ConsoleDemoSeedService.AGENT_APPROVAL, toolId, params,
                        "控制台演示审批任务 B：拒绝不执行", 300L));
        steps.add(approvalStep("CREATE_B", createdB));
        GovernanceApprovalDto rejectedB = governanceService.rejectApproval(context, createdB.taskId(),
                new GovernanceApprovalDecisionRequest(context.userId()));
        steps.add(approvalStep("REJECT_B", rejectedB));

        Map<String, String> statuses = new LinkedHashMap<>();
        statuses.put(createdA.taskId(), consumedA.status());
        statuses.put(createdB.taskId(), rejectedB.status());
        Map<String, Object> entities = new LinkedHashMap<>();
        entities.put("approvalIds", List.of(createdA.taskId(), createdB.taskId()));
        entities.put("approvedTaskId", createdA.taskId());
        entities.put("rejectedTaskId", createdB.taskId());
        entities.put("statuses", statuses);
        entities.put("toolId", toolId);

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("toolId", toolId);
        details.put("approvalIds", List.of(createdA.taskId(), createdB.taskId()));
        details.put("steps", steps);
        return result(SCENARIO_APPROVAL_FLOW, "人工审批任务完成批准核销与拒绝流转", entities, details);
    }

    private static Map<String, Object> approvalStep(String action, GovernanceApprovalDto approval) {
        Map<String, Object> step = new LinkedHashMap<>();
        step.put("action", action);
        step.put("taskId", approval.taskId());
        step.put("status", approval.status());
        if (approval.approver() != null && !approval.approver().isBlank()) {
            step.put("approver", approval.approver());
        }
        return step;
    }

    // ------------------------------------------------------------------ 记忆清理场景

    private ConsoleScenarioDto memoryCleanup(ConsoleRequestContext context) {
        MemoryCleanupReportDto report = memoryService.cleanup(context, new MemoryCleanupRequest(null));
        Map<String, Object> entities = new LinkedHashMap<>();
        entities.put("reportId", report.reportId());
        entities.put("scope", report.scope());
        entities.put("tenantId", report.tenantId());
        entities.put("status", report.status());
        entities.put("auditRecordId", report.auditRecordId());
        entities.put("memoryCount", report.memoryCount());
        entities.put("cacheCount", report.cacheCount());
        entities.put("totalCount", report.totalCount());

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("reportId", report.reportId());
        details.put("scope", report.scope());
        details.put("tenantId", report.tenantId());
        details.put("sessionId", report.sessionId());
        details.put("operator", report.operator());
        details.put("startedAt", report.startedAt());
        details.put("completedAt", report.completedAt());
        details.put("l0Count", report.l0Count());
        details.put("l1Count", report.l1Count());
        details.put("l2Count", report.l2Count());
        details.put("l3Count", report.l3Count());
        details.put("memoryCount", report.memoryCount());
        details.put("cacheCount", report.cacheCount());
        details.put("totalCount", report.totalCount());
        details.put("status", report.status());
        details.put("auditRecordId", report.auditRecordId());
        return result(SCENARIO_MEMORY_CLEANUP, "演示租户记忆清理完成并写入审计记录", entities, details);
    }

    // ------------------------------------------------------------------ 评测回归场景

    private ConsoleScenarioDto evalRegression(ConsoleRequestContext context) {
        String changeId = "console-change-scenario-" + suffix();
        RegressionTriggerResultDto trigger = evaluationService.triggerRegression(context,
                new RegressionTriggerRequest(changeId, ChangeType.PROMPT.name(), AgentCatalog.REPORT_GEN,
                        "控制台演示：提示词变更触发 Agent 回归评测"));
        List<String> taskIds = trigger.tasks().stream().map(EvaluationTaskDto::taskId).toList();
        List<String> reportIds = trigger.reports().stream().map(EvaluationReportDto::reportId).toList();

        Map<String, Object> entities = new LinkedHashMap<>();
        entities.put("changeId", trigger.changeId());
        entities.put("changeType", trigger.changeType());
        entities.put("agentId", trigger.agentId());
        entities.put("taskIds", taskIds);
        entities.put("reportIds", reportIds);
        entities.put("blocksRelease", trigger.isReleaseBlocked());
        entities.put("taskCount", taskIds.size());
        entities.put("reportCount", reportIds.size());

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("changeId", trigger.changeId());
        details.put("changeType", trigger.changeType());
        details.put("agentId", trigger.agentId());
        details.put("summary", trigger.summary());
        details.put("releaseBlocked", trigger.isReleaseBlocked());
        details.put("tasks", trigger.tasks().stream().map(ConsoleScenarioService::evaluationTaskView).toList());
        details.put("reports", trigger.reports().stream().map(ConsoleScenarioService::evaluationReportView).toList());
        return result(SCENARIO_EVAL_REGRESSION, "提示词变更触发 Agent 回归评测并生成报告", entities, details);
    }

    private static Map<String, Object> evaluationTaskView(EvaluationTaskDto task) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("taskId", task.taskId());
        view.put("layer", task.layer());
        view.put("datasetId", task.datasetId());
        view.put("agentId", task.agentId());
        view.put("changeId", task.changeId());
        view.put("trigger", task.trigger());
        view.put("status", task.status());
        view.put("reportId", task.reportId());
        view.put("failureStage", task.failureStage());
        view.put("failureReason", task.failureReason());
        return view;
    }

    private static Map<String, Object> evaluationReportView(EvaluationReportDto report) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reportId", report.reportId());
        view.put("taskId", report.taskId());
        view.put("layer", report.layer());
        view.put("agentId", report.agentId());
        view.put("changeId", report.changeId());
        view.put("passed", report.passed());
        view.put("blocksRelease", report.blocksRelease());
        view.put("regressed", report.regressed());
        view.put("baselineUpdated", report.baselineUpdated());
        view.put("metrics", report.metrics());
        view.put("baselineMetrics", report.baselineMetrics());
        view.put("metricDeltas", report.metricDeltas());
        view.put("conclusion", report.conclusion());
        return view;
    }

    // ------------------------------------------------------------------ 协议审批场景

    private ConsoleScenarioDto protocolApproval(ConsoleRequestContext context) {
        String executionId = "exec-scenario-approval-" + suffix();
        ProtocolAgUiApprovalDto started = protocolService.startDemoAgUiApproval(context,
                new ProtocolDemoApprovalRequest(ConsoleDemoSeedService.AGENT_APPROVAL, null, executionId));
        String taskId = awaitApprovalTaskId(context, executionId);

        Map<String, Object> entities = new LinkedHashMap<>();
        entities.put("executionId", started.executionId());
        entities.put("agentId", started.agentId());
        entities.put("taskId", taskId);
        entities.put("sessionId", started.sessionId());
        entities.put("status", started.status());
        entities.put("traceId", started.traceId());

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("executionId", started.executionId());
        details.put("agentId", started.agentId());
        details.put("taskId", taskId);
        details.put("sessionId", started.sessionId());
        details.put("tenantId", started.tenantId());
        details.put("traceId", started.traceId());
        details.put("runStatus", started.status());
        details.put("eventsEndpoint", "/api/protocol/agui/runs/" + started.executionId() + "/events");
        details.put("eventStreamEndpoint", "/api/protocol/agui/runs/" + started.executionId() + "/events/stream");
        details.put("commandEndpoint", "/api/protocol/agui/runs/" + started.executionId() + "/commands");
        details.put("waitEvent", "approval.waiting");
        return result(SCENARIO_PROTOCOL_APPROVAL, "已启动 AG-UI L2 审批演示运行，等待人工确认命令", entities, details);
    }

    private String awaitApprovalTaskId(ConsoleRequestContext context, String executionId) {
        long deadline = System.currentTimeMillis() + APPROVAL_TASK_WAIT_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            for (GovernanceApprovalDto approval : governanceService.approvals(context).items()) {
                if (executionId.equals(approval.executionId())) {
                    return approval.taskId();
                }
            }
            try {
                Thread.sleep(APPROVAL_TASK_POLL_MILLIS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 执行与 SSE 续传场景

    private ConsoleScenarioDto sseResume(ConsoleRequestContext context) {
        String executionId = "exec-scenario-sse-" + suffix();
        AgentExecutionDto execution = executeReport(context, executionId);
        List<AgentEventDto> events = execution.events();
        long lastSeq = events.isEmpty() ? 0L : events.get(events.size() - 1).seq();
        String lastEventId = execution.executionId() + ":" + lastSeq;

        Map<String, Object> entities = new LinkedHashMap<>();
        entities.put("executionId", execution.executionId());
        entities.put("eventCount", events.size());
        entities.put("lastEventId", lastEventId);
        entities.put("lastSeq", lastSeq);
        entities.put("agentId", execution.agentId());
        entities.put("traceId", execution.traceId());
        entities.put("status", execution.status());

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("executionId", execution.executionId());
        details.put("eventCount", events.size());
        details.put("lastSeq", lastSeq);
        details.put("lastEventId", lastEventId);
        details.put("sseEndpoint", "/api/protocol/sse/" + execution.executionId());
        details.put("eventTypes", events.stream().map(AgentEventDto::type).toList());
        details.put("traceId", execution.traceId());
        details.put("status", execution.status());
        return result(SCENARIO_SSE_RESUME, "已生成多轮执行事件流，可用于 SSE 断点续传演示", entities, details);
    }

    private ConsoleScenarioDto reportGeneration(ConsoleRequestContext context) {
        String executionId = "exec-scenario-report-" + suffix();
        AgentExecutionDto execution = executeReport(context, executionId);

        Map<String, Object> entities = new LinkedHashMap<>();
        entities.put("executionId", execution.executionId());
        entities.put("traceId", execution.traceId());
        entities.put("agentId", execution.agentId());
        entities.put("status", execution.status());
        entities.put("iterations", execution.iterations());
        entities.put("conclusion", execution.conclusion());

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("executionId", execution.executionId());
        details.put("traceId", execution.traceId());
        details.put("agentId", execution.agentId());
        details.put("status", execution.status());
        details.put("terminationReason", execution.terminationReason());
        details.put("iterations", execution.iterations());
        details.put("inputTokens", execution.inputTokens());
        details.put("outputTokens", execution.outputTokens());
        details.put("totalTokens", execution.totalTokens());
        details.put("conclusion", execution.conclusion());
        details.put("eventCount", execution.events().size());
        details.put("traceStepCount", execution.trace().size());
        details.put("sseEndpoint", "/api/protocol/sse/" + execution.executionId());
        return result(SCENARIO_REPORT_GENERATION, "已触发完整多轮报告生成执行", entities, details);
    }

    private AgentExecutionDto executeReport(ConsoleRequestContext context, String executionId) {
        return agentService.submit(context, new AgentExecutionRequest(AgentCatalog.REPORT_GEN,
                DEMO_REPORT_INPUT, null, executionId, 6, 2048, 30_000L, null));
    }

    // ------------------------------------------------------------------ A2A 链式协同场景

    private ConsoleScenarioDto a2aChain(ConsoleRequestContext context) {
        ProtocolA2AChainDto chain = protocolService.triggerDemoA2AChain(context,
                new ProtocolDemoA2AChainRequest(null, null));
        List<String> taskIds = chain.tasks().stream().map(ProtocolA2ATaskDto::taskId).toList();

        Map<String, Object> entities = new LinkedHashMap<>();
        entities.put("chainId", chain.chainId());
        entities.put("taskIds", taskIds);
        entities.put("status", chain.status());
        entities.put("taskCount", chain.taskCount());
        entities.put("traceId", chain.traceId());

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("chainId", chain.chainId());
        details.put("tenantId", chain.tenantId());
        details.put("status", chain.status());
        details.put("finalResult", chain.finalResult());
        details.put("failedNode", chain.failedNode());
        details.put("failureReason", chain.failureReason());
        details.put("taskCount", chain.taskCount());
        details.put("tasks", chain.tasks().stream().map(ConsoleScenarioService::a2aTaskView).toList());
        return result(SCENARIO_A2A_CHAIN, "已触发 A2A 链式协同演示并完成子任务编排", entities, details);
    }

    private static Map<String, Object> a2aTaskView(ProtocolA2ATaskDto task) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("taskId", task.taskId());
        view.put("parentTaskId", task.parentTaskId());
        view.put("sourceAgentId", task.sourceAgentId());
        view.put("targetAgentId", task.targetAgentId());
        view.put("status", task.status());
        view.put("depth", task.depth());
        view.put("budget", task.budget());
        if (task.errorCode() != null) {
            view.put("errorCode", task.errorCode());
        }
        return view;
    }

    // ------------------------------------------------------------------ 内部辅助

    private void auditScenario(ConsoleRequestContext context, ConsoleScenarioDto result) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", ACTION_DEMO_SCENARIO);
        detail.put("scenarioId", result.scenarioId());
        detail.put("status", result.status());
        detail.put("summary", result.summary());
        detail.put("entities", result.entities());
        context.audit(auditService, "console-scenario-" + result.scenarioId(),
                ConsoleDemoSeedService.DEMO_AGENT_DOMAIN, "控制台触发演示场景: " + result.scenarioId(), detail);
    }

    private static ConsoleScenarioDto result(String scenarioId, String summary, Map<String, Object> entities,
                                             Map<String, Object> details) {
        return new ConsoleScenarioDto(scenarioId, ConsoleScenarioDto.STATUS_COMPLETED, summary, entities, details);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }
}
