package com.jn.harness.app.web;

import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.protocol.a2a.A2AChainCoordinator;
import com.jn.harness.protocol.a2a.A2AChainResult;
import com.jn.harness.protocol.a2a.A2ATask;
import com.jn.harness.protocol.a2a.A2ATaskService;
import com.jn.harness.protocol.a2a.AgentCardService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * A2A 协议入口：Agent Card 发现、任务发送与结果查询、以及“解析—测评—一致性—评分”链式协同。
 * 任务发送由 A2ATaskService 经 decay 收窄权限与预算并传播链路标识；
 * 所有查询强制按租户隔离，跨租户或缺失记录统一返回 404。
 */
@RestController
@RequestMapping("/api/protocol/a2a")
public class A2AController {

    private static final String DEFAULT_SOURCE_AGENT = "a2a-gateway";

    private final AgentCardService agentCardService;
    private final A2ATaskService taskService;
    private final A2AChainCoordinator chainCoordinator;

    public A2AController(AgentCardService agentCardService, A2ATaskService taskService,
                         A2AChainCoordinator chainCoordinator) {
        this.agentCardService = agentCardService;
        this.taskService = taskService;
        this.chainCoordinator = chainCoordinator;
    }

    @GetMapping("/agents")
    public Map<String, Object> agents(@RequestParam(value = "baseUrl", required = false) String baseUrl,
                                      HttpServletRequest http) {
        String tenantId = ProtocolRequestSupport.requireTenant(http);
        return agentCardService.discovery(tenantId, resolveBaseUrl(http, baseUrl));
    }

    @GetMapping("/agents/{agentId}/card")
    public Object card(@PathVariable String agentId,
                       @RequestParam(value = "baseUrl", required = false) String baseUrl,
                       HttpServletRequest http) {
        String tenantId = ProtocolRequestSupport.requireTenant(http);
        return agentCardService.card(tenantId, agentId, resolveBaseUrl(http, baseUrl));
    }

    @PostMapping("/tasks")
    public A2ATask sendTask(@RequestBody(required = false) SendTaskRequest body, HttpServletRequest http) {
        String tenantId = ProtocolRequestSupport.requireTenant(http);
        if (body == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "请求体不能为空", Map.of("field", "body"));
        }
        String userId = ProtocolRequestSupport.resolveUser(http);
        String traceId = firstNonBlank(body.traceId(), ProtocolRequestSupport.resolveTrace(http));
        String chainId = firstNonBlank(body.chainId(), "chain-" + UUID.randomUUID());
        String sourceAgentId = firstNonBlank(body.sourceAgentId(), DEFAULT_SOURCE_AGENT);
        long budget = body.budget() == null || body.budget() <= 0 ? 100L : body.budget();
        ActorRole role = ProtocolRequestSupport.parseRole(
                firstNonBlank(body.role(), ProtocolRequestSupport.headerOrNull(http, ProtocolRequestSupport.HEADER_ROLE)));
        Set<String> permissions = body.permissions() == null ? Set.of("*") : body.permissions();
        Set<String> allowedTools = body.allowedTools() == null ? Set.of("*") : body.allowedTools();

        ExecutionContext parent = ExecutionContext.builder()
                .executionId("exec-" + UUID.randomUUID())
                .tenantId(tenantId)
                .userId(userId)
                .agentId(sourceAgentId)
                .sessionId("a2a-" + chainId)
                .traceId(traceId)
                .chainId(chainId)
                .depth(0)
                .budget((int) Math.min(Integer.MAX_VALUE, budget))
                .role(role)
                .permissions(permissions)
                .allowedTools(allowedTools)
                .build();

        long requestedBudget = body.requestedBudget() == null ? budget : body.requestedBudget();
        Set<String> requestedTools = body.requestedTools() == null ? allowedTools : body.requestedTools();
        Set<String> requestedPermissions = body.requestedPermissions() == null ? permissions : body.requestedPermissions();
        return taskService.sendTask(parent, body.targetAgentId(), body.input(), requestedBudget,
                requestedTools, requestedPermissions, body.parentTaskId());
    }

    @GetMapping("/tasks/{taskId}")
    public A2ATask task(@PathVariable String taskId, HttpServletRequest http) {
        String tenantId = ProtocolRequestSupport.requireTenant(http);
        return taskService.requireTask(tenantId, taskId);
    }

    @PostMapping("/chains")
    public A2AChainResult runChain(@RequestBody(required = false) RunChainRequest body, HttpServletRequest http) {
        String tenantId = ProtocolRequestSupport.requireTenant(http);
        if (body == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "请求体不能为空", Map.of("field", "body"));
        }
        String userId = ProtocolRequestSupport.resolveUser(http);
        String traceId = firstNonBlank(body.traceId(), ProtocolRequestSupport.resolveTrace(http));
        long budget = body.budget() == null || body.budget() <= 0 ? 100L : body.budget();
        return chainCoordinator.runChain(tenantId, userId, body.input(), traceId,
                body.permissions(), body.allowedTools(), budget);
    }

    @GetMapping("/chains/{chainId}")
    public Map<String, Object> chain(@PathVariable String chainId, HttpServletRequest http) {
        String tenantId = ProtocolRequestSupport.requireTenant(http);
        List<A2ATask> tasks = taskService.chainTasks(tenantId, chainId);
        if (tasks.isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("chainId", chainId);
            details.put("tenantId", tenantId);
            throw new HarnessException(ErrorCode.NOT_FOUND,
                    "A2A 链路不存在或当前租户不可见: " + chainId, details);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("tenantId", tenantId);
        response.put("chainId", chainId);
        response.put("tasks", tasks);
        return response;
    }

    private static String resolveBaseUrl(HttpServletRequest http, String baseUrl) {
        if (baseUrl != null && !baseUrl.isBlank()) {
            return baseUrl.trim();
        }
        return ProtocolRequestSupport.resolveBaseUrl(http);
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return second;
    }

    /** 任务发送请求体；可选字段用于覆盖父上下文权限/预算与链路标识。 */
    public record SendTaskRequest(
            String targetAgentId,
            String input,
            String traceId,
            Long requestedBudget,
            Set<String> requestedTools,
            Set<String> requestedPermissions,
            String parentTaskId,
            String sourceAgentId,
            String chainId,
            String role,
            Set<String> permissions,
            Set<String> allowedTools,
            Long budget) {
    }

    /** 链式协同请求体。 */
    public record RunChainRequest(
            String input,
            String traceId,
            Set<String> permissions,
            Set<String> allowedTools,
            Long budget) {
    }
}
