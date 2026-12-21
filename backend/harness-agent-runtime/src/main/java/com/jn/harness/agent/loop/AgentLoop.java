package com.jn.harness.agent.loop;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.middleware.ActingContext;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.middleware.ReasoningContext;
import com.jn.harness.agent.middleware.SystemPromptContext;
import com.jn.harness.agent.middleware.ToolGovernanceMiddleware;
import com.jn.harness.agent.middleware.ToolObservation;
import com.jn.harness.agent.model.AgentMessage;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ModelRequest;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.model.ToolDescriptor;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.common.trace.TraceContext;
import com.jn.harness.governance.gateway.DownstreamContext;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.log.StructuredLogCollector;
import com.jn.harness.observability.trace.Tracer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Agent Loop 引擎：以“规划—模型—工具—观察—结论”的自主迭代循环驱动垂直 Agent 执行，
 * 不依赖硬编码流程；施加最大迭代、token 预算、超时与取消四类终止约束；
 * 六阶段 Middleware 钩子链贯穿执行过程，每一步产生结构化事件并通过事件流对外推送。
 */
public class AgentLoop {

    /** 结构化日志组件标识：各执行阶段事件以非敏感元数据写入日志收集器。 */
    public static final String LOG_COMPONENT = "agent-loop";
    /** 允许写入结构化日志的事件负载字段白名单：排除输入、参数、结论、证据等可能敏感的内容。 */
    private static final List<String> LOG_SAFE_KEYS = List.of(
            "iteration", "maxIterations", "logicalModel", "scene", "attempt", "maxAttempts",
            "messageCount", "toolCount", "callId", "toolId", "index", "success", "errorCode",
            "stage", "finishReason", "approvalTaskId", "status", "iterations", "inputTokens",
            "outputTokens", "totalTokens", "elapsedMs", "retryable", "willRetry");

    private final AgentCatalog catalog;
    private final AgentModel model;
    private final AgentToolRegistry tools;
    private final MiddlewareChain middlewares;
    private final ExecutionEventStream events;
    private final RetryPolicy retryPolicy;
    private final Tracer tracer;
    private final AuditService auditService;
    private final StructuredLogCollector logCollector;

    public AgentLoop(AgentCatalog catalog, AgentModel model, AgentToolRegistry tools,
                     MiddlewareChain middlewares, ExecutionEventStream events, RetryPolicy retryPolicy) {
        this(catalog, model, tools, middlewares, events, retryPolicy, null, null);
    }

    public AgentLoop(AgentCatalog catalog, AgentModel model, AgentToolRegistry tools,
                     MiddlewareChain middlewares, ExecutionEventStream events, RetryPolicy retryPolicy,
                     Tracer tracer, AuditService auditService) {
        this(catalog, model, tools, middlewares, events, retryPolicy, tracer, auditService, null);
    }

    public AgentLoop(AgentCatalog catalog, AgentModel model, AgentToolRegistry tools,
                     MiddlewareChain middlewares, ExecutionEventStream events, RetryPolicy retryPolicy,
                     Tracer tracer, AuditService auditService, StructuredLogCollector logCollector) {
        if (catalog == null || model == null || tools == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "Agent Loop 缺少目录、模型或工具注册表");
        }
        this.catalog = catalog;
        this.model = model;
        this.tools = tools;
        this.middlewares = middlewares == null ? new MiddlewareChain() : middlewares;
        this.events = events == null ? new ExecutionEventStream() : events;
        this.retryPolicy = retryPolicy == null ? RetryPolicy.defaults() : retryPolicy;
        this.tracer = tracer;
        this.auditService = auditService;
        this.logCollector = logCollector;
    }

    public AgentCatalog catalog() { return catalog; }
    public AgentToolRegistry tools() { return tools; }
    public ExecutionEventStream events() { return events; }
    public MiddlewareChain middlewares() { return middlewares; }

    /** 执行一次 Agent 任务，返回包含终止状态、结论、轨迹与事件的完整结果。 */
    public AgentResult execute(AgentRequest request) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "执行请求不能为空");
        }
        AgentDefinition definition = catalog.require(request.tenantId(), request.agentId());
        String traceId = request.traceId() == null || request.traceId().isBlank()
                ? TraceContext.currentOrNew() : request.traceId();
        try (TraceContext.Scope ignored = TraceContext.open(traceId)) {
            return doExecute(request, definition, traceId);
        }
    }

    private AgentResult doExecute(AgentRequest request, AgentDefinition definition, String traceId) {
        String executionId = request.executionId() == null || request.executionId().isBlank()
                ? "exec-" + UUID.randomUUID() : request.executionId();
        String chainId = request.chainId() == null || request.chainId().isBlank()
                ? "chain-" + UUID.randomUUID() : request.chainId();
        ExecutionContext context = ExecutionContext.builder()
                .executionId(executionId)
                .tenantId(request.tenantId())
                .userId(request.userId())
                .agentId(request.agentId())
                .sessionId(request.sessionId())
                .traceId(traceId)
                .chainId(chainId)
                .depth(request.depth())
                .budget(request.budget())
                .permissions(request.permissions())
                .allowedTools(request.allowedTools())
                .role(request.role())
                .build();
        String logicalModel = effectiveLogicalModel(request, definition);
        Instant startedAt = Instant.now();
        List<ToolDescriptor> availableTools = tools.visibleDescriptors(context, definition.tools());
        AgentState state = new AgentState(context, request, definition, definition.systemPrompt(),
                availableTools, startedAt);
        Tracer.SpanHandle rootSpan = tracer == null ? null : tracer.start(Tracer.SPAN_AGENT_EXECUTION, context);
        if (rootSpan != null) {
            rootSpan.attribute("agentId", definition.agentId())
                    .attribute("logicalModel", logicalModel)
                    .attribute("inputPreview", preview(request.input()));
        }

        Map<String, Object> startedPayload = new LinkedHashMap<>();
        startedPayload.put("input", request.input());
        startedPayload.put("agentId", definition.agentId());
        startedPayload.put("logicalModel", logicalModel);
        startedPayload.put("availableTools", toolIds(availableTools));
        emit(state, AgentEventType.EXECUTION_STARTED, startedPayload);
        step(state, "EXECUTION_STARTED", "执行开始: " + definition.displayName(), true, startedPayload);

        AgentResult result = null;
        try {
            middlewares.onAgentStateReady(state);
            SystemPromptContext promptContext = new SystemPromptContext(state, state.systemPrompt());
            middlewares.onSystemPrompt(promptContext);
            state.setSystemPrompt(promptContext.systemPrompt());

            result = runLoop(state, definition);
        } catch (ModelCallFailure failure) {
            if (state.isCancelled()) {
                result = finish(state, AgentStatus.CANCELLED, ErrorCode.CANCELLED, "执行已取消",
                        state.lastContent());
            } else {
                String message = failure.error.getMessage() == null
                        ? failure.error.errorCode().defaultMessage() : failure.error.getMessage();
                result = finish(state, AgentStatus.FAILED, failure.error.errorCode(), "模型调用失败: " + message,
                        state.lastContent());
            }
        } catch (HarnessException ex) {
            String message = ex.getMessage() == null ? ex.errorCode().defaultMessage() : ex.getMessage();
            result = finish(state, AgentStatus.FAILED, ex.errorCode(), "执行异常: " + message, state.lastContent());
        } catch (RuntimeException ex) {
            String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            result = finish(state, AgentStatus.FAILED, ErrorCode.INTERNAL_ERROR, "执行异常: " + message,
                    state.lastContent());
        } finally {
            if (rootSpan != null) {
                if (result == null) {
                    rootSpan.error("执行异常终止");
                } else {
                    rootSpan.attribute("status", result.status().name())
                            .attribute("iterations", result.iterations())
                            .attribute("totalTokens", result.totalTokens());
                    if (result.status() != AgentStatus.COMPLETED) {
                        rootSpan.error(result.terminationReason());
                    }
                }
                rootSpan.close();
            }
        }
        return result;
    }

    private AgentResult runLoop(AgentState state, AgentDefinition definition) {
        int maxIterations = state.maxIterations();
        int tokenBudget = state.tokenBudget();
        while (true) {
            if (state.isCancelled()) {
                return finish(state, AgentStatus.CANCELLED, ErrorCode.CANCELLED, "执行已取消", state.lastContent());
            }
            if (state.isTimedOut()) {
                return finishTimeout(state);
            }
            if (state.totalTokens() >= tokenBudget) {
                return finish(state, AgentStatus.BUDGET_EXHAUSTED, ErrorCode.BUDGET_EXHAUSTED,
                        "token 预算已耗尽: " + state.totalTokens() + "/" + tokenBudget, state.lastContent());
            }
            if (state.iteration() >= maxIterations) {
                String interim = state.lastContent().isBlank()
                        ? "未得出结论，已累积 " + state.steps().size() + " 条执行轨迹"
                        : state.lastContent();
                return finish(state, AgentStatus.MAX_ITERATIONS, ErrorCode.HIT_MAX_ITERATIONS,
                        "达到最大迭代上限: " + maxIterations, interim);
            }

            int iteration = state.incrementIteration();
            middlewares.onReasoning(new ReasoningContext(state, iteration));
            ExecutionContext ctx = state.executionContext();
            Map<String, Object> planPayload = new LinkedHashMap<>();
            planPayload.put("iteration", iteration);
            planPayload.put("maxIterations", maxIterations);
            planPayload.put("availableTools", toolIds(state.availableTools()));
            try (Tracer.SpanHandle planSpan = tracer == null ? null
                    : tracer.start(Tracer.SPAN_PLANNING, ctx)) {
                if (planSpan != null) {
                    planSpan.attribute("iteration", iteration).attribute("maxIterations", maxIterations);
                }
                emit(state, AgentEventType.PLANNING, planPayload);
                step(state, "PLANNING", "第 " + iteration + " 轮自主规划", true, planPayload);
            }
            audit(ctx, AuditService.CATEGORY_PLAN, null, null,
                    "第 " + iteration + " 轮自主规划", planPayload, List.of(), null, null, null);

            ModelRequest modelRequest = new ModelRequest(effectiveLogicalModel(state.request(), definition),
                    state.systemPrompt(), state.messages(), state.availableTools(), ctx.traceId(),
                    ctx.executionId(), ctx.agentId(), ctx.tenantId(), ctx.userId(), definition.domain());
            modelRequest = middlewares.onModelCall(modelRequest);

            ModelReply reply = callModelWithRetry(state, modelRequest);
            state.addTokens(reply.inputTokens(), reply.outputTokens());
            Map<String, Object> replyDetail = new LinkedHashMap<>();
            replyDetail.put("finishReason", reply.finishReason());
            replyDetail.put("inputTokens", reply.inputTokens());
            replyDetail.put("outputTokens", reply.outputTokens());
            replyDetail.put("toolCallCount", reply.toolCalls().size());
            replyDetail.put("contentPreview", preview(reply.content()));
            step(state, "MODEL_REQUEST", "模型响应: " + summarizeReply(reply), true, replyDetail);

            if (state.isCancelled()) {
                return finish(state, AgentStatus.CANCELLED, ErrorCode.CANCELLED, "执行已取消", state.lastContent());
            }
            if (state.isTimedOut()) {
                return finishTimeout(state);
            }
            if (state.totalTokens() > tokenBudget) {
                return finish(state, AgentStatus.BUDGET_EXHAUSTED, ErrorCode.BUDGET_EXHAUSTED,
                        "token 预算已耗尽: 已消耗 " + state.totalTokens() + " 超出预算 " + tokenBudget,
                        state.lastContent());
            }

            if (!reply.hasToolCalls()) {
                String conclusion = reply.content();
                boolean truncated = "length".equalsIgnoreCase(reply.finishReason());
                boolean blankConclusion = conclusion == null || conclusion.isBlank();
                if (truncated || blankConclusion) {
                    String reason = truncated
                            ? "模型输出被截断(finishReason=" + reply.finishReason() + ")，未形成完整结论"
                            : "模型未返回结论内容(finishReason=" + reply.finishReason() + ")";
                    Map<String, Object> errorPayload = new LinkedHashMap<>();
                    errorPayload.put("stage", "CONCLUSION");
                    errorPayload.put("logicalModel", modelRequest.logicalModel());
                    errorPayload.put("errorCode", ErrorCode.MODEL_UPSTREAM_ERROR.name());
                    errorPayload.put("finishReason", reply.finishReason());
                    errorPayload.put("message", reason);
                    errorPayload.put("retryable", ErrorCode.MODEL_UPSTREAM_ERROR.retryable());
                    errorPayload.put("willRetry", false);
                    emit(state, AgentEventType.ERROR, errorPayload);
                    step(state, "ERROR", "结论生成失败: " + reason, false, errorPayload);
                    String partial = blankConclusion ? state.lastContent() : conclusion;
                    return finish(state, AgentStatus.FAILED, ErrorCode.MODEL_UPSTREAM_ERROR, reason, partial);
                }
                state.addMessage(AgentMessage.assistant(conclusion));
                state.setLastContent(conclusion);
                Map<String, Object> conclusionPayload = new LinkedHashMap<>();
                conclusionPayload.put("conclusion", conclusion);
                conclusionPayload.put("iteration", iteration);
                conclusionPayload.put("totalTokens", state.totalTokens());
                try (Tracer.SpanHandle conclusionSpan = tracer == null ? null
                        : tracer.start(Tracer.SPAN_CONCLUSION, ctx)) {
                    if (conclusionSpan != null) {
                        conclusionSpan.attribute("iteration", iteration)
                                .attribute("totalTokens", state.totalTokens())
                                .attribute("conclusionPreview", preview(conclusion));
                    }
                    emit(state, AgentEventType.CONCLUSION, conclusionPayload);
                    step(state, "CONCLUSION", "模型自主得出结论", true, conclusionPayload);
                }
                return finish(state, AgentStatus.COMPLETED, null, "模型自主得出结论", conclusion);
            }

            state.addMessage(AgentMessage.assistant(reply.content(), reply.toolCalls()));
            if (reply.content() != null && !reply.content().isBlank()) {
                state.setLastContent(reply.content());
            }
            for (ToolCallRequest call : reply.toolCalls()) {
                Map<String, Object> callPayload = new LinkedHashMap<>();
                callPayload.put("callId", call.callId());
                callPayload.put("toolId", call.toolId());
                callPayload.put("arguments", call.arguments());
                callPayload.put("iteration", iteration);
                emit(state, AgentEventType.TOOL_CALL, callPayload);
                step(state, "TOOL_CALL", "调用工具: " + call.toolId(), true, callPayload);
            }
            if (state.isCancelled()) {
                return finish(state, AgentStatus.CANCELLED, ErrorCode.CANCELLED, "执行已取消", state.lastContent());
            }

            ActingContext acting = new ActingContext(state, reply.toolCalls());
            middlewares.onActing(acting);
            List<ToolObservation> observations = acting.isHandled()
                    ? acting.observations()
                    : executeDirectFallback(state, acting.requests());

            List<ToolCallRequest> calls = reply.toolCalls();
            for (int i = 0; i < calls.size(); i++) {
                ToolCallRequest call = calls.get(i);
                ToolObservation observation = i < observations.size()
                        ? observations.get(i)
                        : ToolObservation.failed(call.callId(), call.toolId(),
                        ErrorCode.INTERNAL_ERROR.name(), "未产生工具观察结果", Map.of());
                publishToolObservation(state, call, observation);
            }
        }
    }

    private void publishToolObservation(AgentState state, ToolCallRequest call, ToolObservation observation) {
        Map<String, Object> resultPayload = new LinkedHashMap<>();
        resultPayload.put("callId", call.callId());
        resultPayload.put("toolId", call.toolId());
        resultPayload.put("success", observation.success());
        resultPayload.put("content", observation.content());
        resultPayload.put("errorCode", observation.errorCode());
        resultPayload.put("metadata", observation.metadata());
        emit(state, AgentEventType.TOOL_RESULT, resultPayload);
        step(state, "TOOL_RESULT",
                observation.success()
                        ? "工具调用成功: " + call.toolId()
                        : "工具调用失败: " + call.toolId() + " [" + observation.errorCode() + "]",
                observation.success(), resultPayload);
        String toolMessageContent = observation.success()
                ? observation.content()
                : "ERROR[" + observation.errorCode() + "] " + observation.content();
        state.addMessage(AgentMessage.toolResult(call.callId(), call.toolId(), toolMessageContent));

        String approvalTaskId = observation.metadataString("approvalTaskId");
        if (approvalTaskId != null) {
            Map<String, Object> waitingPayload = new LinkedHashMap<>();
            waitingPayload.put("callId", call.callId());
            waitingPayload.put("toolId", call.toolId());
            waitingPayload.put("approvalTaskId", approvalTaskId);
            waitingPayload.put("status", observation.metadataString("approvalStatus"));
            emit(state, AgentEventType.APPROVAL_WAITING, waitingPayload);
            step(state, "APPROVAL_WAITING", "等待人工审批: " + approvalTaskId, false, waitingPayload);
        }
        Object evidence = observation.metadata().get("evidence");
        if (evidence instanceof List<?> items) {
            ExecutionContext ctx = state.executionContext();
            List<String> evidenceIds = new ArrayList<>();
            try (Tracer.SpanHandle evidenceSpan = tracer == null ? null
                    : tracer.start(Tracer.SPAN_EVIDENCE_RETRIEVAL, ctx)) {
                if (evidenceSpan != null) {
                    evidenceSpan.attribute("toolId", call.toolId())
                            .attribute("evidenceCount", items.size());
                }
                int index = 0;
                for (Object item : items) {
                    index++;
                    String evidenceId = evidenceIdOf(item, call.toolId(), index);
                    if (evidenceId != null) {
                        evidenceIds.add(evidenceId);
                    }
                    Map<String, Object> evidencePayload = new LinkedHashMap<>();
                    evidencePayload.put("callId", call.callId());
                    evidencePayload.put("toolId", call.toolId());
                    evidencePayload.put("index", index);
                    evidencePayload.put("evidence", item);
                    emit(state, AgentEventType.EVIDENCE_REFERENCE, evidencePayload);
                    step(state, "EVIDENCE_REFERENCE", "引用证据: " + call.toolId() + "#" + index, true,
                            evidencePayload);
                }
            }
            Map<String, Object> evidenceDetail = new LinkedHashMap<>();
            evidenceDetail.put("toolId", call.toolId());
            evidenceDetail.put("evidenceCount", items.size());
            evidenceDetail.put("evidenceIds", evidenceIds);
            audit(ctx, AuditService.CATEGORY_EVIDENCE, null, null,
                    "证据检索: " + call.toolId() + " 引用 " + items.size() + " 条证据",
                    evidenceDetail, evidenceIds, null, null, null);
        }
    }

    private static String evidenceIdOf(Object item, String toolId, int index) {
        if (item == null) {
            return null;
        }
        if (item instanceof Map<?, ?> map) {
            for (String key : List.of("id", "evidenceId", "documentId", "sourceId", "contextId")) {
                Object value = map.get(key);
                if (value != null && !String.valueOf(value).isBlank()) {
                    return String.valueOf(value);
                }
            }
        }
        return toolId + "#" + index;
    }

    private ModelReply callModelWithRetry(AgentState state, ModelRequest request) {
        int maxAttempts = retryPolicy.maxAttempts();
        HarnessException lastError = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (state.isCancelled()) {
                throw new ModelCallFailure(new HarnessException(ErrorCode.CANCELLED, "执行已取消"));
            }
            Map<String, Object> requestPayload = new LinkedHashMap<>();
            requestPayload.put("logicalModel", request.logicalModel());
            requestPayload.put("attempt", attempt);
            requestPayload.put("maxAttempts", maxAttempts);
            requestPayload.put("scene", request.scene());
            requestPayload.put("messageCount", request.messages().size());
            requestPayload.put("toolCount", request.tools().size());
            requestPayload.put("tools", request.tools().stream().map(ToolDescriptor::toolId).toList());
            emit(state, AgentEventType.MODEL_REQUEST, requestPayload);
            step(state, "MODEL_REQUEST",
                    "调用模型(第 " + attempt + "/" + maxAttempts + " 次): " + request.logicalModel(),
                    true, requestPayload);
            try {
                ModelReply reply;
                try (Tracer.SpanHandle span = tracer == null ? null
                        : tracer.start(Tracer.SPAN_MODEL_REQUEST, state.executionContext())) {
                    if (span != null) {
                        span.attribute("logicalModel", request.logicalModel())
                                .attribute("attempt", attempt)
                                .attribute("scene", request.scene());
                    }
                    try {
                        reply = model.call(request);
                        if (reply == null) {
                            throw new HarnessException(ErrorCode.MODEL_UPSTREAM_ERROR, "模型返回空响应");
                        }
                        if (span != null) {
                            span.attribute("inputTokens", reply.inputTokens())
                                    .attribute("outputTokens", reply.outputTokens())
                                    .attribute("finishReason", reply.finishReason())
                                    .attribute("toolCallCount", reply.toolCalls().size());
                        }
                    } catch (RuntimeException ex) {
                        if (span != null) {
                            span.error(ex.getMessage());
                        }
                        throw ex;
                    }
                }
                return reply;
            } catch (HarnessException ex) {
                lastError = ex;
                boolean retryable = ex.errorCode().retryable();
                boolean willRetry = retryable && attempt < maxAttempts && !state.isCancelled();
                publishModelFailure(state, request, attempt, maxAttempts, ex.errorCode(),
                        ex.getMessage() == null ? ex.errorCode().defaultMessage() : ex.getMessage(),
                        retryable, willRetry);
                if (!willRetry) {
                    throw new ModelCallFailure(ex);
                }
                retryPolicy.pause(attempt);
            } catch (RuntimeException ex) {
                String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                HarnessException wrapped = new HarnessException(ErrorCode.INTERNAL_ERROR, message);
                lastError = wrapped;
                publishModelFailure(state, request, attempt, maxAttempts, ErrorCode.INTERNAL_ERROR,
                        message, false, false);
                throw new ModelCallFailure(wrapped);
            }
        }
        throw new ModelCallFailure(lastError == null
                ? new HarnessException(ErrorCode.INTERNAL_ERROR, "模型调用失败") : lastError);
    }

    private void publishModelFailure(AgentState state, ModelRequest request, int attempt, int maxAttempts,
                                     ErrorCode errorCode, String message, boolean retryable, boolean willRetry) {
        Map<String, Object> errorPayload = new LinkedHashMap<>();
        errorPayload.put("stage", "MODEL");
        errorPayload.put("logicalModel", request.logicalModel());
        errorPayload.put("attempt", attempt);
        errorPayload.put("maxAttempts", maxAttempts);
        errorPayload.put("errorCode", errorCode.name());
        errorPayload.put("message", message);
        errorPayload.put("retryable", retryable);
        errorPayload.put("willRetry", willRetry);
        emit(state, AgentEventType.ERROR, errorPayload);
        step(state, "ERROR", "模型调用失败(第 " + attempt + " 次): " + message, false, errorPayload);
    }

    private List<ToolObservation> executeDirectFallback(AgentState state, List<ToolCallRequest> calls) {
        List<ToolObservation> observations = new ArrayList<>();
        for (ToolCallRequest call : calls) {
            observations.add(executeDirect(state, call));
        }
        return observations;
    }

    /** 未挂载治理中间件时的内置直连执行：仍校验注册、租户、启停、L3 与可见性，并施加有限重试。 */
    private ToolObservation executeDirect(AgentState state, ToolCallRequest call) {
        String toolId = call.toolId();
        if (state.isCancelled()) {
            return ToolObservation.failed(call.callId(), toolId, ErrorCode.CANCELLED.name(),
                    "执行已取消，跳过工具调用", Map.of("toolId", toolId));
        }
        Optional<AgentToolRegistry.Entry> entryOpt = tools.find(toolId);
        if (entryOpt.isEmpty()
                || !AgentToolRegistry.isTenantOwned(entryOpt.get(), state.executionContext().tenantId())) {
            return ToolObservation.failed(call.callId(), toolId, ErrorCode.TOOL_NOT_REGISTERED.name(),
                    "工具不存在或当前租户不可用: " + toolId, Map.of("toolId", toolId));
        }
        if (tools.isPlanOnly(toolId)) {
            return ToolObservation.failed(call.callId(), toolId, ErrorCode.TOOL_L3_FORBIDDEN.name(),
                    "L3 高危工具仅计划输出，禁止执行: " + toolId, Map.of("toolId", toolId));
        }
        Optional<ToolDefinition> currentOpt = tools.currentDefinition(toolId);
        if (currentOpt.isEmpty()) {
            return ToolObservation.failed(call.callId(), toolId, ErrorCode.TOOL_NOT_REGISTERED.name(),
                    "工具不存在或未注册: " + toolId, Map.of("toolId", toolId));
        }
        if (!currentOpt.get().enabled()) {
            return ToolObservation.failed(call.callId(), toolId, ErrorCode.TOOL_DISABLED.name(),
                    "工具已停用，禁止调用: " + toolId, Map.of("toolId", toolId));
        }
        if (!state.isToolAvailable(toolId)) {
            return ToolObservation.failed(call.callId(), toolId, ErrorCode.TOOL_REJECTED.name(),
                    "工具不在当前 Agent 可见工具集合内: " + toolId, Map.of("toolId", toolId));
        }
        ExecutionContext ctx = state.executionContext();
        DownstreamContext downstream = new DownstreamContext(ctx.userId(), ctx.agentId(), ctx.tenantId(),
                ctx.traceId(), ctx.chainId(), ctx.depth(), ctx.executionId());
        AgentToolRegistry.Entry entry = entryOpt.get();
        int attempt = 0;
        while (true) {
            attempt++;
            try {
                Object result = entry.handler().execute(call.arguments(), downstream);
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("toolId", toolId);
                metadata.put("mode", "direct");
                metadata.put("attempts", attempt);
                if (result instanceof Map<?, ?> resultMap
                        && resultMap.get("evidence") instanceof List<?> evidence && !evidence.isEmpty()) {
                    List<Object> cleaned = new ArrayList<>();
                    for (Object item : evidence) {
                        if (item != null) {
                            cleaned.add(item);
                        }
                    }
                    if (!cleaned.isEmpty()) {
                        metadata.put("evidence", List.copyOf(cleaned));
                    }
                }
                return ToolObservation.succeeded(call.callId(), toolId,
                        ToolGovernanceMiddleware.renderResult(result), metadata);
            } catch (HarnessException ex) {
                if (ex.errorCode().retryable() && attempt < retryPolicy.maxAttempts()
                        && !state.isCancelled()) {
                    retryPolicy.pause(attempt);
                    continue;
                }
                return ToolObservation.failed(call.callId(), toolId, ex.errorCode().name(),
                        ex.getMessage() == null ? ex.errorCode().defaultMessage() : ex.getMessage(),
                        Map.of("toolId", toolId, "attempts", attempt));
            } catch (RuntimeException ex) {
                String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                return ToolObservation.failed(call.callId(), toolId, ErrorCode.INTERNAL_ERROR.name(), message,
                        Map.of("toolId", toolId, "attempts", attempt));
            }
        }
    }

    private AgentResult finishTimeout(AgentState state) {
        return finish(state, AgentStatus.TIMEOUT, ErrorCode.TIMEOUT,
                "执行超时: 已超过 " + state.timeout().toMillis() + "ms", state.lastContent());
    }

    private AgentResult finish(AgentState state, AgentStatus status, ErrorCode errorCode,
                               String terminationReason, String conclusion) {
        Instant finishedAt = Instant.now();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", status.name());
        payload.put("terminationReason", terminationReason);
        payload.put("iterations", state.iteration());
        payload.put("inputTokens", state.inputTokens());
        payload.put("outputTokens", state.outputTokens());
        payload.put("totalTokens", state.totalTokens());
        payload.put("elapsedMs", state.elapsedMillis());
        if (errorCode != null) {
            payload.put("errorCode", errorCode.name());
        }
        emit(state, AgentEventType.EXECUTION_FINISHED, payload);
        step(state, "EXECUTION_FINISHED", "执行结束: " + status + " - " + terminationReason,
                status == AgentStatus.COMPLETED, payload);

        ExecutionContext ctx = state.executionContext();
        if (auditService != null) {
            Map<String, Object> auditDetail = new LinkedHashMap<>();
            auditDetail.put("status", status.name());
            auditDetail.put("terminationReason", terminationReason);
            auditDetail.put("iterations", state.iteration());
            auditDetail.put("inputTokens", state.inputTokens());
            auditDetail.put("outputTokens", state.outputTokens());
            auditDetail.put("totalTokens", state.totalTokens());
            if (errorCode != null) {
                auditDetail.put("errorCode", errorCode.name());
            }
            auditService.append(new AuditRecord(null, ctx.executionId(), ctx.tenantId(), ctx.userId(),
                    ctx.agentId(), ctx.traceId(), AuditService.CATEGORY_CONCLUSION, null, null,
                    "执行结论[" + status + "]: " + terminationReason, auditDetail, List.of(),
                    null, null, conclusion == null ? "" : conclusion, null));
        }
        List<AgentEvent> eventsSnapshot = events.history(ctx.executionId());
        AgentResult result = new AgentResult(
                ctx.executionId(),
                ctx.sessionId(),
                ctx.tenantId(),
                ctx.agentId(),
                ctx.traceId(),
                status,
                terminationReason,
                conclusion == null ? "" : conclusion,
                state.iteration(),
                state.inputTokens(),
                state.outputTokens(),
                state.totalTokens(),
                errorCode == null ? null : errorCode.name(),
                errorCode == null ? null : terminationReason,
                state.startedAt(),
                finishedAt,
                state.steps(),
                eventsSnapshot);
        try {
            middlewares.onAgent(result);
        } catch (RuntimeException ignored) {
            // 收尾钩子异常不得影响执行结果返回
        }
        return result;
    }

    private void audit(ExecutionContext ctx, String category, String logicalModel, String actualModel,
                       String summary, Map<String, Object> detail, List<String> evidenceIds,
                       String approver, String approvalDecision, String conclusion) {
        if (auditService == null) {
            return;
        }
        try {
            auditService.append(new AuditRecord(null, ctx.executionId(), ctx.tenantId(), ctx.userId(),
                    ctx.agentId(), ctx.traceId(), category, logicalModel, actualModel, summary,
                    detail == null ? Map.of() : detail, evidenceIds == null ? List.of() : evidenceIds,
                    approver, approvalDecision, conclusion, null));
        } catch (RuntimeException ignored) {
            // 审计写入失败不影响 Agent 执行主流程
        }
    }

    private AgentEvent emit(AgentState state, AgentEventType type, Map<String, Object> payload) {
        ExecutionContext ctx = state.executionContext();
        AgentEvent event = AgentEvent.builder()
                .executionId(ctx.executionId())
                .sessionId(ctx.sessionId())
                .tenantId(ctx.tenantId())
                .agentId(ctx.agentId())
                .traceId(ctx.traceId())
                .type(type)
                .payload(payload)
                .build();
        AgentEvent published = events.publish(event);
        logEvent(ctx, type, payload);
        return published;
    }

    /** 每个执行阶段事件同步写入一条结构化日志，携带 traceId/租户并与事件、span 关联；仅记录白名单元数据。 */
    private void logEvent(ExecutionContext ctx, AgentEventType type, Map<String, Object> payload) {
        if (logCollector == null) {
            return;
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("eventType", type.name());
        fields.put("executionId", ctx.executionId());
        fields.put("agentId", ctx.agentId());
        if (payload != null) {
            for (String key : LOG_SAFE_KEYS) {
                Object value = payload.get(key);
                if (value != null) {
                    fields.put(key, value);
                }
            }
        }
        String level = "INFO";
        if (type == AgentEventType.ERROR) {
            level = "ERROR";
        } else if (type == AgentEventType.EXECUTION_FINISHED
                && !AgentStatus.COMPLETED.name().equals(String.valueOf(payload == null ? null : payload.get("status")))) {
            level = "WARN";
        }
        try {
            logCollector.log(ctx.traceId(), ctx.tenantId(), LOG_COMPONENT, level,
                    "Agent 执行事件: " + type.name(), fields);
        } catch (RuntimeException ignored) {
            // 结构化日志写入失败不影响 Agent 执行主流程
        }
    }

    private void step(AgentState state, String phase, String summary, boolean success,
                      Map<String, Object> detail) {
        state.addStep(new AgentStep(state.iteration(), phase, summary, success, detail));
    }

    /** 优先使用执行请求指定的逻辑模型覆盖，缺省回退到 Agent 定义的默认逻辑模型。 */
    private static String effectiveLogicalModel(AgentRequest request, AgentDefinition definition) {
        String override = request == null ? null : request.logicalModel();
        return override == null || override.isBlank() ? definition.logicalModel() : override;
    }

    private static List<String> toolIds(List<ToolDescriptor> descriptors) {
        return descriptors.stream().map(ToolDescriptor::toolId).toList();
    }

    private static String summarizeReply(ModelReply reply) {
        if (reply.hasToolCalls()) {
            return "请求调用 " + reply.toolCalls().size() + " 个工具";
        }
        return "生成结论(" + preview(reply.content()) + ")";
    }

    private static String preview(String content) {
        if (content == null) {
            return "";
        }
        String singleLine = content.replace('\n', ' ').trim();
        return singleLine.length() <= 60 ? singleLine : singleLine.substring(0, 60) + "...";
    }

    private static final class ModelCallFailure extends RuntimeException {
        private final HarnessException error;

        private ModelCallFailure(HarnessException error) {
            super(error.getMessage());
            this.error = error;
        }
    }
}
