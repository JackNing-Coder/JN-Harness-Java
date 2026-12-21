package com.jn.harness.app.console.service;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.app.console.dto.AgentDto;
import com.jn.harness.app.console.dto.AgentEventDto;
import com.jn.harness.app.console.dto.AgentEventsDto;
import com.jn.harness.app.console.dto.AgentExecutionDto;
import com.jn.harness.app.console.dto.AgentExecutionRequest;
import com.jn.harness.app.console.dto.AgentExecutionSummaryDto;
import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.llm.LlmGatewayService;
import com.jn.harness.llm.routing.ModelRegistry;
import com.jn.harness.observability.audit.AuditService;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Agent 控制台服务：当前租户 Agent 目录、执行记录摘要与详情、演示触发执行与按序号事件查询。
 * 触发执行经 ConsoleDemoRuntime 脚本化运行时同步执行并写入共享 ExecutionStore 与事件流；
 * 所有查询强制租户隔离，跨租户访问与记录不存在统一返回 404。
 */
@Service
public class ConsoleAgentService {

    private static final String DEFAULT_AGENT_ID = AgentCatalog.REPORT_GEN;

    private final AgentCatalog agentCatalog;
    private final AgentRuntimeService agentRuntimeService;
    private final ExecutionEventStream executionEventStream;
    private final ConsoleDemoRuntime demoRuntime;
    private final AuditService auditService;
    private final ConsoleModelConfigStore configStore;
    private final LlmGatewayService gateway;

    public ConsoleAgentService(AgentCatalog agentCatalog, AgentRuntimeService agentRuntimeService,
                               ExecutionEventStream executionEventStream, ConsoleDemoRuntime demoRuntime,
                               AuditService auditService, ConsoleModelConfigStore configStore,
                               LlmGatewayService gateway) {
        this.agentCatalog = agentCatalog;
        this.agentRuntimeService = agentRuntimeService;
        this.executionEventStream = executionEventStream;
        this.demoRuntime = demoRuntime;
        this.auditService = auditService;
        this.configStore = configStore;
        this.gateway = gateway;
    }

    // ------------------------------------------------------------------ 目录与列表

    public ConsoleListDto<AgentDto> list(ConsoleRequestContext context) {
        List<AgentDto> items = agentCatalog.listForTenant(context.tenantId()).stream()
                .map(definition -> AgentDto.from(definition, true))
                .toList();
        return ConsoleListDto.of(items);
    }

    public ConsoleListDto<AgentExecutionSummaryDto> executions(ConsoleRequestContext context) {
        List<AgentExecutionSummaryDto> items = agentRuntimeService.store()
                .listForTenant(context.tenantId()).stream()
                .sorted(Comparator
                        .comparing(AgentResult::startedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(AgentResult::executionId, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(AgentExecutionSummaryDto::from)
                .toList();
        return ConsoleListDto.of(items);
    }

    // ------------------------------------------------------------------ 触发执行与详情

    public AgentExecutionDto submit(ConsoleRequestContext context, AgentExecutionRequest request) {
        if (request == null) {
            throw validation("body", "请求体不能为空");
        }
        String agentId = blankToNull(request.agentId());
        if (agentId == null) {
            agentId = DEFAULT_AGENT_ID;
        }
        String input = requireText(request.input(), "input", "执行输入不能为空");
        AgentRequest.Builder builder = AgentRequest.builder()
                .tenantId(context.tenantId())
                .userId(context.userId())
                .agentId(agentId)
                .input(input)
                .traceId(context.traceId())
                .role(context.role());
        String sessionId = blankToNull(request.sessionId());
        if (sessionId != null) {
            builder.sessionId(sessionId);
        }
        String executionId = blankToNull(request.executionId());
        if (executionId != null) {
            builder.executionId(executionId);
        }
        if (request.maxIterations() != null) {
            if (request.maxIterations() <= 0) {
                throw validation("maxIterations", "最大迭代次数必须大于 0");
            }
            builder.maxIterations(request.maxIterations());
        }
        if (request.tokenBudget() != null) {
            if (request.tokenBudget() <= 0) {
                throw validation("tokenBudget", "Token 预算必须大于 0");
            }
            builder.tokenBudget(request.tokenBudget());
        }
        if (request.timeoutMs() != null) {
            if (request.timeoutMs() <= 0) {
                throw validation("timeoutMs", "超时时间必须大于 0");
            }
            builder.timeout(Duration.ofMillis(request.timeoutMs()));
        }
        String logicalModel = resolveLogicalModel(context, request.logicalModel());
        if (logicalModel != null) {
            builder.logicalModel(logicalModel);
        }

        AgentResult result = demoRuntime.execute(builder.build());
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", "AGENT_EXECUTION");
        detail.put("agentId", result.agentId());
        detail.put("status", result.status() == null ? null : result.status().name());
        detail.put("iterations", result.iterations());
        if (logicalModel != null) {
            detail.put("logicalModel", logicalModel);
        }
        context.audit(auditService, result.executionId(), result.agentId(), "控制台触发 Agent 执行", detail);
        return AgentExecutionDto.from(result, orderedEvents(result.executionId(), result.events()));
    }

    public AgentExecutionDto detail(ConsoleRequestContext context, String executionId) {
        String id = requireText(executionId, "executionId", "执行标识不能为空");
        AgentResult result = agentRuntimeService.findExecution(context.tenantId(), id)
                .orElseThrow(() -> ConsoleRequestContext.notFound("执行记录", id));
        return AgentExecutionDto.from(result, orderedEvents(id, result.events()));
    }

    public AgentEventsDto events(ConsoleRequestContext context, String executionId, Long afterSeq) {
        String id = requireText(executionId, "executionId", "执行标识不能为空");
        long threshold = afterSeq == null ? 0L : afterSeq;
        if (threshold < 0) {
            throw validation("afterSeq", "afterSeq 不能为负数");
        }
        List<AgentEvent> source = resolveEvents(context, id);
        List<AgentEventDto> filtered = source.stream()
                .filter(event -> event.seq() > threshold)
                .sorted(Comparator.comparingLong(AgentEvent::seq))
                .map(AgentEventDto::from)
                .toList();
        long maxSeq = source.stream().mapToLong(AgentEvent::seq).max().orElse(0L);
        return new AgentEventsDto(id, threshold, maxSeq, filtered);
    }

    // ------------------------------------------------------------------ 内部辅助

    /** 校验可选逻辑模型覆盖：custom: 前缀须属于当前租户且配置存在并启用，内置模型须已注册。 */
    private String resolveLogicalModel(ConsoleRequestContext context, String rawLogicalModel) {
        String logicalModel = blankToNull(rawLogicalModel);
        if (logicalModel == null) {
            return null;
        }
        String tenantId = context.tenantId();
        if (logicalModel.startsWith(ModelRegistry.CUSTOM_LOGICAL_MODEL_PREFIX)) {
            String[] parts = logicalModel.split(":", 3);
            if (parts.length < 3 || parts[2].isBlank()) {
                throw ConsoleRequestContext.notFound("自定义逻辑模型", logicalModel);
            }
            if (!tenantId.equals(parts[1])) {
                throw new HarnessException(ErrorCode.FORBIDDEN,
                        "无权使用其他租户的自定义逻辑模型: " + logicalModel,
                        Map.<String, Object>of("logicalModel", logicalModel));
            }
            String configId = parts[2];
            ModelConfigRecord record = configStore.find(configId)
                    .filter(found -> tenantId.equals(found.tenantId()))
                    .orElseThrow(() -> ConsoleRequestContext.notFound("大模型配置", configId));
            if (!record.enabled()) {
                throw ConsoleRequestContext.notFound("大模型配置", configId);
            }
            if (gateway.registry().logicalModel(logicalModel).isEmpty()) {
                throw ConsoleRequestContext.notFound("大模型配置", configId);
            }
            return logicalModel;
        }
        if (gateway.registry().logicalModel(logicalModel).isEmpty()) {
            throw ConsoleRequestContext.notFound("逻辑模型", logicalModel);
        }
        return logicalModel;
    }

    private List<AgentEvent> resolveEvents(ConsoleRequestContext context, String executionId) {
        Optional<AgentResult> stored = agentRuntimeService.findExecution(context.tenantId(), executionId);
        if (stored.isPresent()) {
            return orderedEvents(executionId, stored.get().events());
        }
        List<AgentEvent> streamed = executionEventStream.history(executionId);
        if (!streamed.isEmpty()) {
            AgentEvent first = streamed.get(0);
            if (context.tenantId().equals(first.tenantId())) {
                return streamed.stream().sorted(Comparator.comparingLong(AgentEvent::seq)).toList();
            }
        }
        throw ConsoleRequestContext.notFound("执行记录", executionId);
    }

    private List<AgentEvent> orderedEvents(String executionId, List<AgentEvent> fallback) {
        List<AgentEvent> streamed = executionEventStream.history(executionId);
        List<AgentEvent> source = streamed.isEmpty()
                ? (fallback == null ? List.of() : fallback)
                : streamed;
        return source.stream().sorted(Comparator.comparingLong(AgentEvent::seq)).toList();
    }

    private static String requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw validation(field, message);
        }
        return value.trim();
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
