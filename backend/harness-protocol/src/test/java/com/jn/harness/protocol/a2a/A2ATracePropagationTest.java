package com.jn.harness.protocol.a2a;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.execution.ExecutionStore;
import com.jn.harness.agent.loop.AgentLoop;
import com.jn.harness.agent.loop.RetryPolicy;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.governance.decay.DecayService;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.trace.SpanRecord;
import com.jn.harness.observability.trace.SpanStore;
import com.jn.harness.observability.trace.Tracer;
import com.jn.harness.protocol.support.ProtocolCallGuard;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 阶段 11（11.1）测试：A2A 子调用跨线程传播 trace 上下文并串联父子 span 树。 */
class A2ATracePropagationTest {

    @Test
    void propagatesTraceContextIntoA2ASubAgentSpanTree() {
        SpanStore spanStore = new SpanStore();
        Tracer tracer = new Tracer(spanStore);
        AuditService audit = new AuditService();
        GovernanceFacade facade = GovernanceFacade.createDefault(new LocalAtomicStore());
        ExecutionGateway gateway = new ExecutionGateway(facade, audit, null, tracer);
        AgentToolRegistry tools = new AgentToolRegistry(facade, gateway);
        ExecutionEventStream events = new ExecutionEventStream();
        AgentCatalog catalog = new AgentCatalog();
        catalog.register(AgentDefinition.of("parent-agent", "父 Agent", "父 Agent 描述", "test", "test-model",
                "你是测试助手", Set.of("td"), Set.of("*")));
        catalog.register(AgentDefinition.of("child-agent", "子 Agent", "子 Agent 描述", "test", "test-model",
                "你是测试助手", Set.of("td"), Set.of("*")));
        catalog.enableForTenant("t-1", "parent-agent");
        catalog.enableForTenant("t-1", "child-agent");

        AgentModel model = request -> ModelReply.text("child-result:" + request.agentId(), 3, 2);
        AgentLoop loop = new AgentLoop(catalog, model, tools, new MiddlewareChain(), events,
                RetryPolicy.noRetry(), tracer, audit);
        AgentRuntimeService runtime = new AgentRuntimeService(loop, new ExecutionStore());

        ExecutionContext parent = ExecutionContext.builder()
                .executionId("exec-parent")
                .tenantId("t-1")
                .userId("u-1")
                .agentId("parent-agent")
                .sessionId("sess-parent")
                .traceId("trace-a2a-1")
                .chainId("chain-a2a")
                .depth(0)
                .budget(50)
                .role(ActorRole.TENANT_USER)
                .permissions(Set.of("read", "write"))
                .allowedTools(Set.of("tool_a"))
                .build();

        A2ATask task;
        try (ProtocolCallGuard guard = new ProtocolCallGuard("a2a-trace-test")) {
            A2ATaskService service = new A2ATaskService(runtime, new DecayService(), guard,
                    Duration.ofSeconds(5), tracer);
            try (Tracer.SpanHandle parentSpan = tracer.start(Tracer.SPAN_AGENT_EXECUTION, parent)) {
                parentSpan.attribute("agentId", "parent-agent");
                task = service.sendTask(parent, "child-agent", "hello");
            }
        }

        assertThat(task.completed()).isTrue();
        assertThat(task.result()).isEqualTo("child-result:child-agent");

        List<SpanRecord> spans = spanStore.findByTrace("trace-a2a-1");
        assertThat(spans).extracting(SpanRecord::name).contains(
                Tracer.SPAN_AGENT_EXECUTION, Tracer.SPAN_PLANNING, Tracer.SPAN_MODEL_REQUEST,
                Tracer.SPAN_CONCLUSION, Tracer.SPAN_A2A_CALL);
        assertThat(spans).allSatisfy(span -> {
            assertThat(span.traceId()).isEqualTo("trace-a2a-1");
            assertThat(span.tenantId()).isEqualTo("t-1");
        });

        SpanRecord parentRoot = spans.stream()
                .filter(s -> Tracer.SPAN_AGENT_EXECUTION.equals(s.name())
                        && "exec-parent".equals(s.executionId()))
                .findFirst().orElseThrow();
        SpanRecord a2aCall = spans.stream()
                .filter(s -> Tracer.SPAN_A2A_CALL.equals(s.name())).findFirst().orElseThrow();
        SpanRecord childRoot = spans.stream()
                .filter(s -> Tracer.SPAN_AGENT_EXECUTION.equals(s.name())
                        && task.executionId().equals(s.executionId()))
                .findFirst().orElseThrow();

        assertThat(parentRoot.parentSpanId()).isNull();
        assertThat(childRoot.agentId()).isEqualTo("child-agent");
        assertThat(a2aCall.parentSpanId()).isEqualTo(parentRoot.spanId());
        assertThat(a2aCall.executionId()).isEqualTo(task.executionId());
        assertThat(a2aCall.agentId()).isEqualTo("child-agent");
        assertThat(a2aCall.attributes()).containsEntry("targetAgentId", "child-agent")
                .containsEntry("taskId", task.taskId())
                .containsEntry("status", "COMPLETED");
        assertThat(childRoot.parentSpanId()).isEqualTo(a2aCall.spanId());
        assertThat(spans.stream()
                .filter(s -> childRoot.spanId().equals(s.parentSpanId()))
                .map(SpanRecord::name))
                .containsExactlyInAnyOrder(Tracer.SPAN_PLANNING, Tracer.SPAN_MODEL_REQUEST,
                        Tracer.SPAN_CONCLUSION);
    }
}
