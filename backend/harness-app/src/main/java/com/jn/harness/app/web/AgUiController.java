package com.jn.harness.app.web;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.protocol.agui.AgUiBridge;
import com.jn.harness.protocol.agui.AgUiCommand;
import com.jn.harness.protocol.agui.AgUiCommandResult;
import com.jn.harness.protocol.agui.AgUiEvent;
import com.jn.harness.protocol.agui.AgUiRunHandle;
import com.jn.harness.protocol.agui.AgUiRunRequest;
import com.jn.harness.protocol.agui.AgUiRunService;
import com.jn.harness.protocol.sse.ProtocolEvent;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * AG-UI 双向协议入口：工作台发起异步运行、查询/订阅事件流，并通过命令接口回传审核确认、拒绝与中断。
 * 下行事件流以 SSE 推送并按 Last-Event-ID 续传；执行在终态事件后自动结束连接；
 * 所有接口按租户隔离，跨租户访问统一返回 404。
 */
@RestController
@RequestMapping("/api/protocol/agui")
public class AgUiController {

    private final AgUiRunService runService;
    private final AgUiBridge bridge;
    private final AgentCatalog agentCatalog;
    private final MetricsService metricsService;

    public AgUiController(AgUiRunService runService, AgUiBridge bridge, AgentCatalog agentCatalog,
                          MetricsService metricsService) {
        this.runService = runService;
        this.bridge = bridge;
        this.agentCatalog = agentCatalog;
        this.metricsService = metricsService;
    }

    @PostMapping("/runs")
    public Map<String, Object> startRun(@RequestBody(required = false) StartRunRequest body, HttpServletRequest http) {
        String tenantId = ProtocolRequestSupport.requireTenant(http);
        if (body == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "请求体不能为空", Map.of("field", "body"));
        }
        if (body.agentId() == null || body.agentId().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "执行请求缺少 Agent 标识",
                    Map.of("field", "agentId"));
        }
        if (body.input() == null || body.input().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "执行请求缺少任务输入",
                    Map.of("field", "input"));
        }
        String userId = ProtocolRequestSupport.resolveUser(http);
        String traceId = firstNonBlank(body.traceId(), ProtocolRequestSupport.resolveTrace(http));
        ActorRole role = ProtocolRequestSupport.parseRole(
                firstNonBlank(body.role(), ProtocolRequestSupport.headerOrNull(http, ProtocolRequestSupport.HEADER_ROLE)));
        Set<String> permissions = body.permissions() == null ? Set.of() : body.permissions();
        Set<String> allowedTools = body.allowedTools() == null ? Set.of("*") : body.allowedTools();
        // 提前校验 Agent 已注册且租户已启用，与同步执行接口保持一致的前置错误语义
        agentCatalog.require(tenantId, body.agentId());

        AgUiRunRequest.Builder builder = AgUiRunRequest.builder()
                .tenantId(tenantId)
                .userId(userId)
                .agentId(body.agentId())
                .input(body.input())
                .traceId(traceId)
                .role(role)
                .permissions(permissions)
                .allowedTools(allowedTools);
        if (body.sessionId() != null && !body.sessionId().isBlank()) {
            builder.sessionId(body.sessionId());
        }
        if (body.executionId() != null && !body.executionId().isBlank()) {
            builder.executionId(body.executionId());
        }
        if (body.maxIterations() != null) {
            builder.maxIterations(body.maxIterations());
        }
        if (body.tokenBudget() != null) {
            builder.tokenBudget(body.tokenBudget());
        }
        if (body.timeoutMs() != null) {
            builder.timeout(Duration.ofMillis(body.timeoutMs()));
        }
        AgUiRunHandle handle = runService.startAsync(builder.build());

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("executionId", handle.executionId());
        response.put("agentId", handle.agentId());
        response.put("sessionId", handle.sessionId());
        response.put("tenantId", handle.tenantId());
        response.put("traceId", traceId);
        response.put("status", "RUNNING");
        return response;
    }

    @GetMapping("/runs/{executionId}/events")
    public Map<String, Object> events(@PathVariable String executionId, HttpServletRequest http) {
        String tenantId = ProtocolRequestSupport.requireTenant(http);
        List<AgUiEvent> history = bridge.history(executionId);
        verifyTenant(history, tenantId, executionId);
        boolean finished = history.stream().anyMatch(AgUiEvent::terminal);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("executionId", executionId);
        response.put("tenantId", tenantId);
        response.put("active", !finished);
        response.put("pendingApproval", bridge.hasPendingApproval(executionId));
        response.put("events", history);
        return response;
    }

    @GetMapping(value = "/runs/{executionId}/events/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(
            @PathVariable String executionId,
            @RequestHeader(value = ProtocolRequestSupport.HEADER_LAST_EVENT_ID, required = false) String lastEventIdHeader,
            @RequestParam(value = "lastEventId", required = false) String lastEventIdParam,
            HttpServletRequest http) {
        String tenantId = ProtocolRequestSupport.requireTenant(http);
        String lastEventId = firstNonBlank(lastEventIdHeader, lastEventIdParam);
        long afterSeq = ProtocolEvent.parseSeq(lastEventId, executionId);
        List<AgUiEvent> history = bridge.history(executionId);
        verifyTenant(history, tenantId, executionId);

        SseEmitter emitter = new SseEmitter(0L);
        SseEmitterChannel channel = new SseEmitterChannel(emitter, metricsService, tenantId).bindLifecycle();

        if (history.stream().anyMatch(AgUiEvent::terminal)) {
            // 已结束执行：回放缺口事件后立即完成，不再建立实时订阅
            for (AgUiEvent event : history) {
                if (event.seq() <= afterSeq) {
                    continue;
                }
                if (tenantMismatch(event, tenantId)) {
                    break;
                }
                if (!channel.send(event.eventId(), event.type(), JsonUtils.toJson(event.data()))) {
                    channel.close();
                    break;
                }
                if (event.terminal()) {
                    channel.finish();
                    break;
                }
            }
            channel.finish();
            return emitter;
        }

        Consumer<AgUiEvent> listener = event -> {
            if (event.seq() <= afterSeq) {
                return;
            }
            if (tenantMismatch(event, tenantId)) {
                channel.finish();
                return;
            }
            if (!channel.send(event.eventId(), event.type(), JsonUtils.toJson(event.data()))) {
                return;
            }
            if (event.terminal()) {
                channel.finish();
            }
        };
        AutoCloseable handle = bridge.subscribe(executionId, listener);
        channel.attach(handle);
        return emitter;
    }

    @PostMapping("/runs/{executionId}/commands")
    public AgUiCommandResult command(@PathVariable String executionId,
                                     @RequestBody(required = false) String rawJson,
                                     HttpServletRequest http) {
        String tenantId = ProtocolRequestSupport.requireTenant(http);
        verifyTenant(bridge.history(executionId), tenantId, executionId);
        AgUiCommand command = bridge.commandParser().parseJson(rawJson);
        return bridge.handleCommand(executionId, command);
    }

    private static void verifyTenant(List<AgUiEvent> history, String tenantId, String executionId) {
        for (AgUiEvent event : history) {
            if (tenantMismatch(event, tenantId)) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("executionId", executionId);
                details.put("tenantId", tenantId);
                throw new HarnessException(ErrorCode.NOT_FOUND,
                        "AG-UI 执行不存在或当前租户不可见: " + executionId, details);
            }
        }
    }

    private static boolean tenantMismatch(AgUiEvent event, String tenantId) {
        Object value = event.data().get("tenantId");
        return value instanceof String text && !text.isBlank() && !tenantId.equals(text);
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        return second;
    }

    /** AG-UI 异步运行请求体。 */
    public record StartRunRequest(
            String agentId,
            String input,
            String sessionId,
            String executionId,
            String traceId,
            String role,
            Set<String> permissions,
            Set<String> allowedTools,
            Integer maxIterations,
            Integer tokenBudget,
            Long timeoutMs) {
    }
}
