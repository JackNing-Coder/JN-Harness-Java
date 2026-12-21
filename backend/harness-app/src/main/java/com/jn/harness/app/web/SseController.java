package com.jn.harness.app.web;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.protocol.sse.ProtocolEvent;
import com.jn.harness.protocol.sse.SsePushService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 通用 SSE 协议入口：按执行标识订阅外部协议事件流，支持 Last-Event-ID 断线续传。
 * 历史已结束的执行直接回放缺失事件并结束；仍在执行的先回放缺口再推送实时事件，直至终态事件。
 */
@RestController
@RequestMapping("/api/protocol/sse")
public class SseController {

    private final SsePushService pushService;
    private final MetricsService metricsService;

    public SseController(SsePushService pushService, MetricsService metricsService) {
        this.pushService = pushService;
        this.metricsService = metricsService;
    }

    @GetMapping(value = "/{executionId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(
            @PathVariable String executionId,
            @RequestHeader(value = ProtocolRequestSupport.HEADER_LAST_EVENT_ID, required = false) String lastEventIdHeader,
            @RequestParam(value = "lastEventId", required = false) String lastEventIdParam,
            HttpServletRequest http) {
        String tenantId = ProtocolRequestSupport.requireTenant(http);
        String lastEventId = firstNonBlank(lastEventIdHeader, lastEventIdParam);
        long afterSeq = ProtocolEvent.parseSeq(lastEventId, executionId);
        List<ProtocolEvent> history = pushService.history(executionId);
        verifyTenant(history, tenantId, executionId);

        SseEmitter emitter = new SseEmitter(0L);
        SseEmitterChannel channel = new SseEmitterChannel(emitter, metricsService, tenantId).bindLifecycle();

        if (history.stream().anyMatch(ProtocolEvent::isTerminal)) {
            // 已结束执行：回放缺口事件后立即完成，不再建立实时订阅
            for (ProtocolEvent event : history) {
                if (event.seq() <= afterSeq) {
                    continue;
                }
                if (tenantMismatch(event.tenantId(), tenantId)) {
                    break;
                }
                if (!channel.send(event.eventId(), event.type(), JsonUtils.toJson(event.data()))) {
                    channel.close();
                    break;
                }
                if (event.isTerminal()) {
                    channel.finish();
                    break;
                }
            }
            channel.finish();
            return emitter;
        }

        Consumer<ProtocolEvent> listener = event -> {
            if (event.seq() <= afterSeq) {
                return;
            }
            if (tenantMismatch(event.tenantId(), tenantId)) {
                channel.finish();
                return;
            }
            if (!channel.send(event.eventId(), event.type(), JsonUtils.toJson(event.data()))) {
                return;
            }
            if (event.isTerminal()) {
                channel.finish();
            }
        };
        AutoCloseable handle = pushService.subscribe(executionId, lastEventId, listener);
        channel.attach(handle);
        return emitter;
    }

    private static void verifyTenant(List<ProtocolEvent> history, String tenantId, String executionId) {
        for (ProtocolEvent event : history) {
            if (tenantMismatch(event.tenantId(), tenantId)) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("executionId", executionId);
                details.put("tenantId", tenantId);
                throw new HarnessException(ErrorCode.NOT_FOUND,
                        "执行记录不存在或当前租户不可见: " + executionId, details);
            }
        }
    }

    private static boolean tenantMismatch(String eventTenant, String tenantId) {
        return eventTenant != null && !eventTenant.isBlank() && !tenantId.equals(eventTenant);
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second == null || second.isBlank() ? null : second;
    }
}
