package com.jn.harness.app;

import com.jn.harness.app.web.TraceFilter;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.common.context.ExecutionContextHolder;
import com.jn.harness.common.event.DomainEvent;
import com.jn.harness.common.event.EventBus;
import com.jn.harness.common.event.LocalEventBus;
import com.jn.harness.common.trace.TraceContext;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.log.LogEntry;
import com.jn.harness.observability.log.StructuredLogCollector;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class TraceFilterTest {

    @Test
    void incomingTraceIdPropagatesToLogsEventsAndResponseHeader() throws Exception {
        TraceFilter filter = new TraceFilter();
        StructuredLogCollector collector = new StructuredLogCollector();
        AuditService audit = new AuditService();

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/agents/execute");
        request.addHeader(TraceFilter.HEADER_TRACE_ID, "trace-abc-123");
        request.addHeader(TraceFilter.HEADER_TENANT_ID, "tenant-a");
        request.addHeader(TraceFilter.HEADER_USER_ID, "u1");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<String> seenTrace = new AtomicReference<>();
        EventBus eventBus = new LocalEventBus();
        AtomicReference<DomainEvent> published = new AtomicReference<>();
        eventBus.subscribe("request.received", published::set);
        ExecutionContext ctx = ExecutionContext.root("tenant-a", "u1", "report-agent", "s1");
        FilterChain chain = (req, res) -> {
            seenTrace.set(TraceContext.currentTraceId());
            ExecutionContextHolder.runWith(ctx, () ->
                    collector.info("agent", "开始执行任务", Map.of("step", "plan")));
            audit.appendSimple("exec-1", "tenant-a", "u1", "report-agent",
                    AuditService.CATEGORY_PLAN, "规划", Map.of("traceBound", true));
            eventBus.publish(DomainEvent.of("request.received", "tenant-a", TraceContext.currentTraceId(),
                    Map.of("path", "/api/agents/execute")));
        };

        filter.doFilter(request, response, chain);

        assertThat(seenTrace.get()).isEqualTo("trace-abc-123");
        assertThat(response.getHeader(TraceFilter.HEADER_TRACE_ID)).isEqualTo("trace-abc-123");
        assertThat(request.getAttribute(TraceFilter.ATTR_TRACE_ID)).isEqualTo("trace-abc-123");
        assertThat(request.getAttribute(TraceFilter.ATTR_TENANT_ID)).isEqualTo("tenant-a");

        LogEntry entry = collector.queryByTrace("trace-abc-123", "tenant-a", ActorRole.TENANT_USER).get(0);
        assertThat(entry.traceId()).isEqualTo("trace-abc-123");
        assertThat(entry.tenantId()).isEqualTo("tenant-a");
        assertThat(published.get()).isNotNull();
        assertThat(published.get().traceId()).isEqualTo("trace-abc-123");

        // 请求结束后 Trace 上下文被清理，不泄漏到后续请求
        assertThat(TraceContext.currentTraceId()).isNull();
    }

    @Test
    void missingTraceIdIsGenerated() throws Exception {
        TraceFilter filter = new TraceFilter();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/actuator/health");
        MockHttpServletResponse response = new MockHttpServletResponse();

        AtomicReference<String> seenTrace = new AtomicReference<>();
        filter.doFilter(request, response, (req, res) -> seenTrace.set(TraceContext.currentTraceId()));

        assertThat(seenTrace.get()).isNotBlank();
        assertThat(response.getHeader(TraceFilter.HEADER_TRACE_ID)).isEqualTo(seenTrace.get());
    }
}
