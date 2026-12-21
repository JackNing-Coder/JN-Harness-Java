package com.jn.harness.observability.trace;

import com.jn.harness.common.context.ExecutionContext;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 轻量 Tracer：基于当前线程 span 栈自动建立父子关系，并支持跨 Agent/工具子调用通过显式 traceId 与
 * parentSpanId 串联链路。
 */
public class Tracer {

    public static final String SPAN_AGENT_EXECUTION = "agent-execution";
    public static final String SPAN_PLANNING = "planning";
    public static final String SPAN_MODEL_REQUEST = "model-request";
    public static final String SPAN_TOOL_DECISION = "tool-decision";
    public static final String SPAN_TOOL_CALL = "tool-call";
    public static final String SPAN_EVIDENCE_RETRIEVAL = "evidence-retrieval";
    public static final String SPAN_APPROVAL_CONFIRM = "approval-confirm";
    public static final String SPAN_CONCLUSION = "conclusion";
    public static final String SPAN_A2A_CALL = "a2a-call";
    public static final String SPAN_MCP_CALL = "mcp-call";
    public static final String SPAN_MCP_SERVER = "mcp-server-call";

    private final SpanStore store;
    private final Clock clock;
    private final ThreadLocal<Deque<String>> spanStack = ThreadLocal.withInitial(ArrayDeque::new);

    public Tracer(SpanStore store) {
        this(store, Clock.systemUTC());
    }

    public Tracer(SpanStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public SpanHandle start(String name, ExecutionContext ctx) {
        Deque<String> stack = spanStack.get();
        String parent = stack.isEmpty() ? null : stack.peek();
        return doStart(name, ctx.traceId(), parent, ctx.tenantId(), ctx.executionId(), ctx.agentId(), true);
    }

    /** 跨 Agent / 跨协议子调用：显式传入 traceId 与 parentSpanId，使链路沿同一 trace 串联。 */
    public SpanHandle startDetached(String name, String traceId, String parentSpanId,
                                    String tenantId, String executionId, String agentId) {
        return doStart(name, traceId, parentSpanId, tenantId, executionId, agentId, false);
    }

    public SpanHandle startChild(String name, String traceId, String parentSpanId,
                                 String tenantId, String executionId, String agentId) {
        return doStart(name, traceId, parentSpanId, tenantId, executionId, agentId, true);
    }

    public String currentSpanId() {
        Deque<String> stack = spanStack.get();
        return stack.isEmpty() ? null : stack.peek();
    }

    public <T> T inSpan(String name, ExecutionContext ctx, Supplier<T> action) {
        try (SpanHandle span = start(name, ctx)) {
            try {
                T result = action.get();
                span.attribute("outcome", "ok");
                return result;
            } catch (RuntimeException ex) {
                span.error(ex.getMessage());
                throw ex;
            }
        }
    }

    public void inSpan(String name, ExecutionContext ctx, Runnable action) {
        inSpan(name, ctx, () -> {
            action.run();
            return null;
        });
    }

    public SpanHandle doStart(String name, String traceId, String parentSpanId,
                              String tenantId, String executionId, String agentId, boolean trackStack) {
        String spanId = "span-" + UUID.randomUUID().toString().substring(0, 12);
        long startMillis = clock.millis();
        if (trackStack) {
            spanStack.get().push(spanId);
        }
        return new SpanHandle(spanId, traceId, parentSpanId, name, startMillis,
                tenantId, executionId, agentId, trackStack);
    }

    /** 可关闭的 span 句柄，关闭时落库。 */
    public final class SpanHandle implements AutoCloseable {

        private final String spanId;
        private final String traceId;
        private final String parentSpanId;
        private final String name;
        private final long startMillis;
        private final String tenantId;
        private final String executionId;
        private final String agentId;
        private final boolean trackStack;
        private final Map<String, Object> attributes = new LinkedHashMap<>();
        private String status = "OK";
        private boolean ended;

        private SpanHandle(String spanId, String traceId, String parentSpanId, String name, long startMillis,
                           String tenantId, String executionId, String agentId, boolean trackStack) {
            this.spanId = spanId;
            this.traceId = traceId;
            this.parentSpanId = parentSpanId;
            this.name = name;
            this.startMillis = startMillis;
            this.tenantId = tenantId;
            this.executionId = executionId;
            this.agentId = agentId;
            this.trackStack = trackStack;
        }

        public String spanId() { return spanId; }
        public String traceId() { return traceId; }
        public String parentSpanId() { return parentSpanId; }

        public SpanHandle attribute(String key, Object value) {
            if (key != null && value != null) {
                attributes.put(key, value);
            }
            return this;
        }

        public SpanHandle error(String reason) {
            this.status = "ERROR";
            if (reason != null) {
                attributes.put("error", reason);
            }
            return this;
        }

        @Override
        public void close() {
            if (ended) {
                return;
            }
            ended = true;
            long endMillis = clock.millis();
            if (trackStack) {
                Deque<String> stack = spanStack.get();
                stack.remove(spanId);
                if (stack.isEmpty()) {
                    spanStack.remove();
                }
            }
            store.save(new SpanRecord(spanId, traceId, parentSpanId, name, startMillis, endMillis,
                    Math.max(0, endMillis - startMillis), status, tenantId, executionId, agentId,
                    Map.copyOf(attributes)));
        }
    }
}
