package com.jn.harness.app.console.service;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.ProtocolA2AChainDto;
import com.jn.harness.app.console.dto.ProtocolA2ATaskDto;
import com.jn.harness.app.console.dto.ProtocolAgUiApprovalDto;
import com.jn.harness.app.console.dto.ProtocolAgUiRunDto;
import com.jn.harness.app.console.dto.ProtocolDemoA2AChainRequest;
import com.jn.harness.app.console.dto.ProtocolDemoApprovalRequest;
import com.jn.harness.app.console.dto.ProtocolOverviewDto;
import com.jn.harness.app.console.dto.ProtocolSseConnectionsDto;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.protocol.a2a.A2AChainCoordinator;
import com.jn.harness.protocol.a2a.A2AChainResult;
import com.jn.harness.protocol.a2a.A2ATask;
import com.jn.harness.protocol.a2a.A2ATaskService;
import com.jn.harness.protocol.a2a.AgentCardService;
import com.jn.harness.protocol.agui.AgUiBridge;
import com.jn.harness.protocol.agui.AgUiEvent;
import com.jn.harness.protocol.agui.AgUiRunHandle;
import com.jn.harness.protocol.agui.AgUiRunRequest;
import com.jn.harness.protocol.mcp.McpRequestContext;
import com.jn.harness.protocol.mcp.McpServer;
import com.jn.harness.protocol.sse.SsePushService;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 协议适配控制台服务：汇总 MCP/A2A/AG-UI/SSE 协议视图与租户级业务数据，
 * 并通过既有 A2A 链式协同与脚本化 AG-UI 运行触发演示；所有查询强制租户隔离，
 * 跨租户任务、链路与运行不可见，单资源统一返回 NOT_FOUND。
 */
@Service
public class ConsoleProtocolService {

    public static final String MCP_ENDPOINT = "/api/protocol/mcp";
    public static final String AGUI_ENDPOINT = "/api/protocol/agui";
    public static final String SSE_ENDPOINT = "/api/protocol/sse/{executionId}";
    /** 控制台审批演示使用的 Agent 标识，需由租户在 Agent 目录中启用。 */
    public static final String DEMO_APPROVAL_AGENT = "console-approval-agent";

    private static final List<String> ENABLED_PROTOCOLS = List.of("MCP", "A2A", "AG-UI", "SSE");
    private static final String DEFAULT_APPROVAL_INPUT = "审批演示：为订单 ORD-2026-DEMO-001 发起退款审批";
    private static final String DEFAULT_A2A_INPUT = "A2A 链式协同演示：解析测评材料并输出综合评分结论";
    private static final long DEFAULT_A2A_BUDGET = 100L;
    private static final Duration DEMO_APPROVAL_TIMEOUT = Duration.ofSeconds(60);
    private static final String ACTION_A2A_CHAIN_DEMO = "protocol.demo.a2a-chain";
    private static final String ACTION_AGUI_APPROVAL_DEMO = "protocol.demo.agui-approval";

    private final AgentCatalog agentCatalog;
    private final AgentToolRegistry agentToolRegistry;
    private final AgentCardService agentCardService;
    private final A2ATaskService a2aTaskService;
    private final A2AChainCoordinator a2aChainCoordinator;
    private final AgUiBridge agUiBridge;
    private final ExecutionEventStream executionEventStream;
    private final SsePushService ssePushService;
    private final MetricsService metricsService;
    private final ConsoleDemoRuntime demoRuntime;
    private final AuditService auditService;

    public ConsoleProtocolService(AgentCatalog agentCatalog, AgentToolRegistry agentToolRegistry,
                                  AgentCardService agentCardService, A2ATaskService a2aTaskService,
                                  A2AChainCoordinator a2aChainCoordinator, AgUiBridge agUiBridge,
                                  ExecutionEventStream executionEventStream, SsePushService ssePushService,
                                  MetricsService metricsService, ConsoleDemoRuntime demoRuntime,
                                  AuditService auditService) {
        this.agentCatalog = agentCatalog;
        this.agentToolRegistry = agentToolRegistry;
        this.agentCardService = agentCardService;
        this.a2aTaskService = a2aTaskService;
        this.a2aChainCoordinator = a2aChainCoordinator;
        this.agUiBridge = agUiBridge;
        this.executionEventStream = executionEventStream;
        this.ssePushService = ssePushService;
        this.metricsService = metricsService;
        this.demoRuntime = demoRuntime;
        this.auditService = auditService;
    }

    // ------------------------------------------------------------------ 协议总览

    public ProtocolOverviewDto overview(ConsoleRequestContext context) {
        String tenantId = context.tenantId();
        List<A2ATask> tasks = a2aTaskService.tasksForTenant(tenantId);
        long chainCount = tasks.stream()
                .map(A2ATask::chainId)
                .filter(chainId -> chainId != null && !chainId.isBlank())
                .distinct()
                .count();
        List<ProtocolAgUiRunDto> runs = tenantRuns(tenantId);
        long pendingApprovalCount = runs.stream()
                .filter(ProtocolAgUiRunDto::pendingApproval)
                .count();
        return new ProtocolOverviewDto(
                tenantId,
                ENABLED_PROTOCOLS,
                MCP_ENDPOINT,
                McpServer.PROTOCOL_VERSION,
                visibleMcpToolCount(context),
                agentCardService.cards(tenantId).size(),
                tasks.size(),
                (int) chainCount,
                runs.size(),
                (int) pendingApprovalCount,
                ssePushService.activeSubscriberCount(),
                metricsService.currentSseConnections(tenantId));
    }

    // ------------------------------------------------------------------ A2A 任务与链

    public ConsoleListDto<ProtocolA2ATaskDto> a2aTasks(ConsoleRequestContext context) {
        List<ProtocolA2ATaskDto> items = a2aTaskService.tasksForTenant(context.tenantId()).stream()
                .map(ProtocolA2ATaskDto::from)
                .toList();
        return ConsoleListDto.of(items);
    }

    public ConsoleListDto<ProtocolA2AChainDto> a2aChains(ConsoleRequestContext context) {
        Map<String, List<A2ATask>> grouped = new LinkedHashMap<>();
        for (A2ATask task : a2aTaskService.tasksForTenant(context.tenantId())) {
            if (task.chainId() == null || task.chainId().isBlank()) {
                continue;
            }
            grouped.computeIfAbsent(task.chainId(), key -> new ArrayList<>()).add(task);
        }
        List<ProtocolA2AChainDto> items = new ArrayList<>();
        grouped.forEach((chainId, tasks) ->
                items.add(ProtocolA2AChainDto.from(context.tenantId(), chainId, tasks)));
        items.sort(Comparator.comparingLong(ProtocolA2AChainDto::createdAtMillis).reversed()
                .thenComparing(ProtocolA2AChainDto::chainId));
        return ConsoleListDto.of(items);
    }

    public ProtocolA2AChainDto a2aChain(ConsoleRequestContext context, String chainId) {
        String id = requireText(chainId, "chainId", "链标识不能为空");
        List<A2ATask> tasks = a2aTaskService.chainTasks(context.tenantId(), id);
        if (tasks.isEmpty()) {
            throw ConsoleRequestContext.notFound("A2A 链", id);
        }
        return ProtocolA2AChainDto.from(context.tenantId(), id, tasks);
    }

    public ProtocolA2AChainDto triggerDemoA2AChain(ConsoleRequestContext context,
                                                  ProtocolDemoA2AChainRequest request) {
        String input = request != null && hasText(request.input())
                ? request.input().trim() : DEFAULT_A2A_INPUT;
        long budget = resolveBudget(request == null ? null : request.budget());
        A2AChainResult result = a2aChainCoordinator.runChain(context.tenantId(), context.userId(), input,
                context.traceId(), Set.of(), Set.of("*"), budget);
        ProtocolA2AChainDto dto = ProtocolA2AChainDto.from(result);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", ACTION_A2A_CHAIN_DEMO);
        detail.put("success", result.succeeded());
        detail.put("chainId", result.chainId());
        putIfPresent(detail, "traceId", result.traceId());
        putIfPresent(detail, "status", dto == null ? null : dto.status());
        putIfPresent(detail, "taskCount", dto == null ? null : dto.taskCount());
        context.audit(auditService, result.chainId(), A2AChainCoordinator.ORCHESTRATOR,
                "控制台触发 A2A 链式协同演示", detail);
        return dto;
    }

    // ------------------------------------------------------------------ AG-UI 运行与审批演示

    public ConsoleListDto<ProtocolAgUiRunDto> aguiRuns(ConsoleRequestContext context) {
        return ConsoleListDto.of(tenantRuns(context.tenantId()));
    }

    public ProtocolAgUiApprovalDto startDemoAgUiApproval(ConsoleRequestContext context,
                                                         ProtocolDemoApprovalRequest request) {
        String agentId = request != null && hasText(request.agentId())
                ? request.agentId().trim() : DEMO_APPROVAL_AGENT;
        String input = request != null && hasText(request.input())
                ? request.input().trim() : DEFAULT_APPROVAL_INPUT;
        String executionId = request != null && hasText(request.executionId())
                ? request.executionId().trim() : "exec-console-approval-" + UUID.randomUUID();
        agentCatalog.require(context.tenantId(), agentId);

        // L2 写操作默认仅允许 TENANT_ADMIN 触发，审批等待由既有 AG-UI 命令端点解除
        AgUiRunRequest runRequest = AgUiRunRequest.builder()
                .tenantId(context.tenantId())
                .userId(context.userId())
                .agentId(agentId)
                .input(input)
                .executionId(executionId)
                .traceId(context.traceId())
                .role(ActorRole.TENANT_ADMIN)
                .permissions(Set.of())
                .allowedTools(Set.of("*"))
                .maxIterations(4)
                .tokenBudget(2048)
                .timeout(DEMO_APPROVAL_TIMEOUT)
                .build();
        AgUiRunHandle handle = demoRuntime.startAsync(runRequest);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", ACTION_AGUI_APPROVAL_DEMO);
        detail.put("success", true);
        detail.put("executionId", handle.executionId());
        detail.put("agentId", handle.agentId());
        putIfPresent(detail, "sessionId", handle.sessionId());
        putIfPresent(detail, "traceId", context.traceId());
        detail.put("status", ProtocolAgUiRunDto.STATUS_RUNNING);
        context.audit(auditService, handle.executionId(), handle.agentId(),
                "控制台启动 AG-UI 人工审批演示运行", detail);
        return new ProtocolAgUiApprovalDto(handle.executionId(), handle.agentId(), handle.sessionId(),
                context.traceId(), handle.tenantId(), ProtocolAgUiRunDto.STATUS_RUNNING);
    }

    // ------------------------------------------------------------------ SSE 连接统计

    public ProtocolSseConnectionsDto sseConnections(ConsoleRequestContext context) {
        return new ProtocolSseConnectionsDto(
                context.tenantId(),
                SSE_ENDPOINT,
                ssePushService.activeSubscriberCount(),
                metricsService.currentSseConnections(context.tenantId()));
    }

    // ------------------------------------------------------------------ 内部辅助

    private List<ProtocolAgUiRunDto> tenantRuns(String tenantId) {
        List<ProtocolAgUiRunDto> runs = new ArrayList<>();
        for (String executionId : agUiBridge.executionIds()) {
            List<AgentEvent> source = executionEventStream.history(executionId);
            if (source.isEmpty() || !tenantId.equals(source.get(0).tenantId())) {
                continue;
            }
            List<AgUiEvent> events = agUiBridge.history(executionId);
            if (events.isEmpty()) {
                continue;
            }
            runs.add(ProtocolAgUiRunDto.from(executionId, events, agUiBridge.hasPendingApproval(executionId)));
        }
        runs.sort(Comparator.comparingLong(ProtocolAgUiRunDto::lastEventTimestampMillis).reversed()
                .thenComparing(ProtocolAgUiRunDto::executionId));
        return runs;
    }

    private int visibleMcpToolCount(ConsoleRequestContext context) {
        String executionId = "exec-console-protocol-overview-" + UUID.randomUUID();
        McpRequestContext mcpContext = McpRequestContext.builder()
                .tenantId(context.tenantId())
                .userId(context.userId())
                .role(context.role())
                .traceId(context.traceId())
                .executionId(executionId)
                .build();
        List<ToolDefinition> visible = agentToolRegistry.facade()
                .visibleTools(mcpContext.subject(), context.traceId(), executionId);
        int count = 0;
        for (ToolDefinition definition : visible) {
            Optional<AgentToolRegistry.Entry> entry = agentToolRegistry.find(definition.toolId());
            if (entry.isEmpty() || !AgentToolRegistry.isTenantOwned(entry.get(), context.tenantId())) {
                continue;
            }
            if (!mcpContext.isToolAllowed(definition.toolId())) {
                continue;
            }
            count++;
        }
        return count;
    }

    private static long resolveBudget(Long budget) {
        if (budget == null) {
            return DEFAULT_A2A_BUDGET;
        }
        if (budget <= 0) {
            throw validation("budget", "链式协同预算必须大于 0");
        }
        return budget;
    }

    private static String requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw validation(field, message);
        }
        return value.trim();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (key != null && value != null) {
            target.put(key, value);
        }
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
