package com.jn.harness.common;

import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.common.context.ExecutionContextHolder;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.common.event.DomainEvent;
import com.jn.harness.common.event.LocalEventBus;
import com.jn.harness.common.trace.TraceContext;
import com.jn.harness.common.util.IdempotencyKeys;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.common.util.SensitiveDataMasker;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CommonKernelTest {

    @Test
    void executionContext_isImmutableAndIsolatedAcrossExecutions() {
        ExecutionContext root = ExecutionContext.root("tenant-a", "user-1", "report-agent", "session-1");
        assertThat(root.executionId()).isNotBlank();
        assertThat(root.traceId()).isNotBlank();
        assertThat(root.depth()).isZero();
        assertThat(root.tenantId()).isEqualTo("tenant-a");

        ExecutionContext child = root.derive().agentId("child-agent").depth(root.depth() + 1).budget(40).build();
        assertThat(child.executionId()).isNotEqualTo(root.executionId());
        assertThat(child.traceId()).isEqualTo(root.traceId());
        assertThat(child.chainId()).isEqualTo(root.chainId());
        assertThat(root.agentId()).isEqualTo("report-agent");
        assertThat(root.derive().build().executionId()).isNotEqualTo(child.executionId());

        // 线程级绑定在作用域结束后必须清理，不能泄漏到下一次执行
        ExecutionContextHolder.runWith(root, () -> assertThat(ExecutionContextHolder.require()).isSameAs(root));
        assertThat(ExecutionContextHolder.current()).isEmpty();
        ExecutionContextHolder.runWith(child, () -> assertThat(ExecutionContextHolder.require().agentId()).isEqualTo("child-agent"));
        assertThat(ExecutionContextHolder.current()).isEmpty();
        assertThatThrownBy(ExecutionContextHolder::require).isInstanceOf(IllegalStateException.class);

        // 不同线程之间上下文互不可见
        AtomicReference<ExecutionContext> seen = new AtomicReference<>(root);
        Thread thread = new Thread(() -> seen.set(ExecutionContextHolder.current().orElse(null)));
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertThat(seen.get()).isNull();
    }

    @Test
    void executionContext_permissionsAndTools() {
        ExecutionContext ctx = ExecutionContext.builder()
                .tenantId("t1").userId("u1").agentId("a1")
                .permissions(Set.of("evidence:read"))
                .allowedTools(Set.of("report_generate"))
                .role(ActorRole.TENANT_ADMIN)
                .build();
        assertThat(ctx.hasPermission("evidence:read")).isTrue();
        assertThat(ctx.hasPermission("tool:delete")).isFalse();
        assertThat(ctx.isToolAllowed("report_generate")).isTrue();
        assertThat(ctx.isToolAllowed("other_tool")).isFalse();
        assertThat(ctx.role()).isEqualTo(ActorRole.TENANT_ADMIN);
    }

    @Test
    void errorCode_mappingIsStable() {
        assertThat(ErrorCode.fromCode(40101)).contains(ErrorCode.AUTH_FAILED);
        assertThat(ErrorCode.fromCode(99999)).isEmpty();
        assertThat(ErrorCode.AUTH_FAILED.httpStatus()).isEqualTo(401);
        assertThat(ErrorCode.TOOL_L3_FORBIDDEN.httpStatus()).isEqualTo(403);
        assertThat(ErrorCode.MODEL_UPSTREAM_ERROR.retryable()).isTrue();
        assertThat(ErrorCode.TOOL_L3_FORBIDDEN.retryable()).isFalse();

        HarnessException ex = new HarnessException(ErrorCode.TOOL_REJECTED, "规则拒绝", Map.of("tool", "x"));
        assertThat(ex.errorCode()).isEqualTo(ErrorCode.TOOL_REJECTED);
        assertThat(ex.detail("tool")).contains("x");
        assertThat(ex.getMessage()).isEqualTo("规则拒绝");
    }

    @Test
    void sensitiveDataMasker_masksCredentialsAndSecrets() {
        assertThat(SensitiveDataMasker.mask("key=sk-abcdef123456")).doesNotContain("abcdef123456");
        assertThat(SensitiveDataMasker.mask("Authorization: Bearer abc.def.ghi")).doesNotContain("abc.def.ghi");
        assertThat(SensitiveDataMasker.mask("{\"password\":\"p@ss\",\"user\":\"u1\"}"))
                .contains("\"password\":\"***\"").contains("\"user\":\"u1\"");
        assertThat(SensitiveDataMasker.mask("virtual_key=vk-123456 token=xyz")).contains("virtual_key=***")
                .doesNotContain("vk-123456").doesNotContain("xyz");
        assertThat(SensitiveDataMasker.mask("token=cred.v1.abc.def")).doesNotContain("abc.def");
        assertThat(SensitiveDataMasker.mask("普通文本无敏感信息")).isEqualTo("普通文本无敏感信息");

        Map<String, Object> masked = SensitiveDataMasker.maskMap(Map.of(
                "apiKey", "sk-123456789",
                "nested", Map.of("password", "secret", "note", "Bearer xyz123"),
                "normal", "hello"));
        assertThat(masked.get("apiKey")).isEqualTo("***");
        assertThat(masked.get("normal")).isEqualTo("hello");
        @SuppressWarnings("unchecked")
        Map<String, Object> nested = (Map<String, Object>) masked.get("nested");
        assertThat(nested.get("password")).isEqualTo("***");
        assertThat(String.valueOf(nested.get("note"))).doesNotContain("xyz123");
    }

    @Test
    void idempotencyKey_isDeterministic() {
        String k1 = IdempotencyKeys.of("tenant", "session", "cmd-1");
        String k2 = IdempotencyKeys.of("tenant", "session", "cmd-1");
        String k3 = IdempotencyKeys.of("tenant", "session", "cmd-2");
        assertThat(k1).isEqualTo(k2).hasSize(64);
        assertThat(k1).isNotEqualTo(k3);
        assertThat(IdempotencyKeys.command("t", "s", "c")).isEqualTo(IdempotencyKeys.of("command", "t", "s", "c"));
    }

    @Test
    void canonicalJson_isOrderIndependent() {
        String a = JsonUtils.canonicalJson(Map.of("b", 1, "a", Map.of("y", 2, "x", 3)));
        String b = JsonUtils.canonicalJson(Map.of("a", Map.of("x", 3, "y", 2), "b", 1));
        assertThat(a).isEqualTo(b);
        assertThat(a).isEqualTo("{\"a\":{\"x\":3,\"y\":2},\"b\":1}");
    }

    @Test
    void domainEventBus_isolatesListenerFailure() {
        LocalEventBus bus = new LocalEventBus();
        List<String> received = new ArrayList<>();
        bus.subscribe("order.created", e -> {
            throw new IllegalStateException("boom");
        });
        bus.subscribe("order.created", e -> received.add(e.type()));
        bus.subscribeAll(e -> received.add("all:" + e.type()));

        bus.publish(DomainEvent.of("order.created", "t1", "trace-1", Map.of("id", 1)));

        assertThat(received).containsExactly("order.created", "all:order.created");
    }

    @Test
    void traceContext_propagatesToMdcAndAgentEvents() {
        String traceId = TraceContext.newTraceId();
        try (TraceContext.Scope scope = TraceContext.open(traceId)) {
            assertThat(TraceContext.currentTraceId()).isEqualTo(traceId);
            assertThat(MDC.get(TraceContext.TRACE_ID)).isEqualTo(traceId);

            AgentEvent event = AgentEvent.builder()
                    .executionId("exec-1").sessionId("s1").tenantId("t1").agentId("a1")
                    .traceId(TraceContext.currentTraceId())
                    .type(AgentEventType.PLANNING)
                    .payload("step", 1)
                    .build();
            assertThat(event.traceId()).isEqualTo(traceId);
            assertThat(event.payload()).containsEntry("step", 1);

            // 嵌套作用域关闭后恢复外层 trace
            try (TraceContext.Scope inner = TraceContext.open("inner-trace")) {
                assertThat(TraceContext.currentTraceId()).isEqualTo("inner-trace");
            }
            assertThat(TraceContext.currentTraceId()).isEqualTo(traceId);
        }
        assertThat(TraceContext.currentTraceId()).isNull();
        assertThat(MDC.get(TraceContext.TRACE_ID)).isNull();
    }
}
