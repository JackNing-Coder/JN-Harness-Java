package com.jn.harness.common.trace;

import org.slf4j.MDC;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * 轻量 Trace 上下文：维护当前线程的 trace_id，并同步到 SLF4J MDC，
 * 使日志、事件与 span 可沿同一 trace_id 关联。
 */
public final class TraceContext {

    public static final String TRACE_ID = "trace_id";
    public static final String TENANT_ID = "tenant_id";
    public static final String AGENT_ID = "agent_id";
    public static final String EXECUTION_ID = "execution_id";
    public static final String COMPONENT = "component";

    private static final ThreadLocal<String> CURRENT_TRACE = new ThreadLocal<>();

    private TraceContext() {
    }

    public static String newTraceId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    public static String currentTraceId() {
        String traceId = CURRENT_TRACE.get();
        if (traceId != null) {
            return traceId;
        }
        return MDC.get(TRACE_ID);
    }

    public static String currentOrNew() {
        String traceId = currentTraceId();
        return traceId != null ? traceId : newTraceId();
    }

    public static Scope open(String traceId) {
        String effective = (traceId == null || traceId.isBlank()) ? newTraceId() : traceId;
        String previousTrace = CURRENT_TRACE.get();
        String previousMdc = MDC.get(TRACE_ID);
        CURRENT_TRACE.set(effective);
        MDC.put(TRACE_ID, effective);
        return new Scope(previousTrace, previousMdc);
    }

    public static Scope open() {
        return open(currentOrNew());
    }

    public static void put(String key, String value) {
        if (key != null && value != null) {
            MDC.put(key, value);
        }
    }

    public static void remove(String key) {
        MDC.remove(key);
    }

    public static void runWith(String traceId, Runnable action) {
        try (Scope ignored = open(traceId)) {
            action.run();
        }
    }

    public static <T> T callWith(String traceId, Supplier<T> action) {
        try (Scope ignored = open(traceId)) {
            return action.get();
        }
    }

    /** 打开 Trace 作用域，关闭时恢复先前 trace 与 MDC。 */
    public static final class Scope implements AutoCloseable {
        private final String previousTrace;
        private final String previousMdc;
        private boolean closed;

        private Scope(String previousTrace, String previousMdc) {
            this.previousTrace = previousTrace;
            this.previousMdc = previousMdc;
        }

        public String traceId() {
            return CURRENT_TRACE.get();
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (previousTrace == null) {
                CURRENT_TRACE.remove();
            } else {
                CURRENT_TRACE.set(previousTrace);
            }
            if (previousMdc == null) {
                MDC.remove(TRACE_ID);
            } else {
                MDC.put(TRACE_ID, previousMdc);
            }
        }
    }
}
