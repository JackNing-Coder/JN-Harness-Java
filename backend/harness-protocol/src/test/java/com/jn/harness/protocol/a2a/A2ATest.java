package com.jn.harness.protocol.a2a;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.execution.ExecutionStore;
import com.jn.harness.agent.loop.AgentLoop;
import com.jn.harness.agent.loop.AgentState;
import com.jn.harness.agent.loop.RetryPolicy;
import com.jn.harness.agent.middleware.AgentMiddleware;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.model.AgentMessage;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.governance.decay.DecayService;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.protocol.support.ProtocolCallGuard;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A2A 协议测试：Agent Card、任务发送与衰减收窄、链路标识传播、链式协同与失败/超时隔离。 */
class A2ATest {

    private static final class Stack {
        final AgentToolRegistry tools;
        final ExecutionEventStream events;
        final AgentCatalog catalog;
        final AgentRuntimeService runtime;
        final List<ExecutionContext> captured = new CopyOnWriteArrayList<>();

        Stack(AgentModel model) {
            GovernanceFacade facade = GovernanceFacade.createDefault(new LocalAtomicStore());
            ExecutionGateway gateway = new ExecutionGateway(facade);
            tools = new AgentToolRegistry(facade, gateway);
            events = new ExecutionEventStream();
            catalog = new AgentCatalog();
            MiddlewareChain chain = new MiddlewareChain();
            chain.add(new AgentMiddleware() {
                @Override
                public void onAgentStateReady(AgentState state) {
                    captured.add(state.executionContext());
                }
            });
            AgentLoop loop = new AgentLoop(catalog, model, tools, chain, events, RetryPolicy.noRetry());
            runtime = new AgentRuntimeService(loop, new ExecutionStore());
        }

        Stack registerAgent(String agentId) {
            catalog.register(AgentDefinition.of(agentId, agentId + " 名称", "desc " + agentId,
                    "test", "test-model", "你是测试助手", Set.of("td"), Set.of("*")));
            return this;
        }

        Stack enable(String tenantId, String agentId) {
            catalog.enableForTenant(tenantId, agentId);
            return this;
        }
    }

    private static AgentModel standardModel() {
        return request -> {
            if ("broken-agent".equals(request.agentId())) {
                throw new HarnessException(ErrorCode.MODEL_UPSTREAM_ERROR, "模型服务不可用");
            }
            if ("slow-agent".equals(request.agentId())) {
                try {
                    Thread.sleep(600);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    // 模拟真实模型调用被超时取消：上游客户端映射为 CANCELLED 而非可重试的上游故障
                    throw new HarnessException(ErrorCode.CANCELLED, "slow interrupted");
                }
            }
            return ModelReply.text("child-result:" + request.agentId(), 1, 1);
        };
    }

    private static Stack standardStack() {
        return new Stack(standardModel())
                .registerAgent("parent-agent")
                .registerAgent("child-agent")
                .registerAgent("broken-agent")
                .registerAgent("slow-agent")
                .registerAgent("disabled-agent")
                .enable("t-1", "parent-agent")
                .enable("t-1", "child-agent")
                .enable("t-1", "broken-agent")
                .enable("t-1", "slow-agent");
    }

    private static ExecutionContext parentContext() {
        return ExecutionContext.builder()
                .executionId("exec-parent")
                .tenantId("t-1")
                .userId("u-1")
                .agentId("parent-agent")
                .sessionId("sess-parent")
                .traceId("trace-a2a")
                .chainId("chain-fixed")
                .depth(0)
                .budget(50)
                .role(ActorRole.TENANT_USER)
                .permissions(Set.of("read", "write"))
                .allowedTools(Set.of("tool_a", "tool_b"))
                .build();
    }

    @Test
    void buildsAgentCardsAndDiscoveryPerTenant() {
        AgentCatalog catalog = new AgentCatalog();
        catalog.enableForTenant("t-1", AgentCatalog.REPORT_GEN);
        catalog.enableForTenant("t-1", AgentCatalog.RAG_CHAT);
        catalog.enableForTenant("t-2", AgentCatalog.RAG_CHAT);
        AgentCardService service = new AgentCardService(catalog);

        List<AgentCard> cards = service.cards("t-1", "http://localhost:8080/");
        assertThat(cards).extracting(AgentCard::agentId).containsExactly("rag-chat", "report-gen");
        AgentCard rag = cards.get(0);
        assertThat(rag.name()).isEqualTo("RAG 问答 Agent");
        assertThat(rag.description()).isEqualTo("基于知识库证据进行多轮问答与引用");
        assertThat(rag.domain()).isEqualTo("knowledge");
        assertThat(rag.version()).isEqualTo("1.0.0");
        assertThat(rag.logicalModel()).isEqualTo("rag-chat");
        assertThat(rag.skills()).contains("rag", "knowledge-retrieval");
        assertThat(rag.tools()).contains("evidence_search", "graph_query");
        assertThat(rag.capabilities()).containsEntry("protocol", "a2a")
                .containsEntry("taskSend", true)
                .containsEntry("taskQuery", true)
                .containsEntry("streaming", false)
                .containsEntry("permissionDecay", true);
        assertThat(rag.endpoint()).isEqualTo("http://localhost:8080/api/protocol/a2a/tasks");

        AgentCard report = service.card("t-1", AgentCatalog.REPORT_GEN);
        assertThat(report.name()).isEqualTo("报告生成 Agent");
        assertThat(report.endpoint()).isEqualTo(AgentCardService.TASK_ENDPOINT_PATH);
        assertThat(service.cards("t-1")).allSatisfy(card ->
                assertThat(card.endpoint()).isEqualTo(AgentCardService.TASK_ENDPOINT_PATH));

        assertThatThrownBy(() -> service.card("t-1", AgentCatalog.CASE_HEAL))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> service.card("t-1", "missing-agent"))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode()).isEqualTo(ErrorCode.NOT_FOUND));

        Map<String, Object> discovery = service.discovery("t-2", null);
        assertThat(discovery.get("tenantId")).isEqualTo("t-2");
        assertThat((List<?>) discovery.get("agents")).hasSize(1);
        assertThat(service.cards("t-none")).isEmpty();

        assertThatThrownBy(() -> new AgentCardService(null))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR));
    }

    @Test
    void sendsTaskWithDecayAndPropagatesIdentity() {
        Stack stack = standardStack();
        A2ATaskService service = new A2ATaskService(stack.runtime, new DecayService());
        ExecutionContext parent = parentContext();

        A2ATask task = service.sendTask(parent, "child-agent", "委派任务", 100,
                Set.of("tool_a", "tool_c"), Set.of("read", "admin"), "parent-task-1");
        assertThat(task.completed()).isTrue();
        assertThat(task.status()).isEqualTo(A2ATaskStatus.COMPLETED);
        assertThat(task.taskId()).startsWith("a2a-");
        assertThat(task.chainId()).isEqualTo("chain-fixed");
        assertThat(task.parentTaskId()).isEqualTo("parent-task-1");
        assertThat(task.sourceAgentId()).isEqualTo("parent-agent");
        assertThat(task.targetAgentId()).isEqualTo("child-agent");
        assertThat(task.tenantId()).isEqualTo("t-1");
        assertThat(task.userId()).isEqualTo("u-1");
        assertThat(task.traceId()).isEqualTo("trace-a2a");
        assertThat(task.executionId()).startsWith("exec-");
        assertThat(task.depth()).isEqualTo(1);
        assertThat(task.budget()).isEqualTo(50L);
        assertThat(task.allowedTools()).containsExactlyInAnyOrder("tool_a");
        assertThat(task.permissions()).containsExactlyInAnyOrder("read");
        assertThat(task.input()).isEqualTo("委派任务");
        assertThat(task.result()).isEqualTo("child-result:child-agent");
        assertThat(task.failureNode()).isNull();
        assertThat(task.failureReason()).isNull();
        assertThat(task.errorCode()).isNull();
        assertThat(task.createdAtMillis()).isPositive();
        assertThat(task.finishedAtMillis()).isGreaterThanOrEqualTo(task.createdAtMillis());

        assertThat(stack.captured).hasSize(1);
        ExecutionContext child = stack.captured.get(0);
        assertThat(child.executionId()).isEqualTo(task.executionId());
        assertThat(child.tenantId()).isEqualTo("t-1");
        assertThat(child.userId()).isEqualTo("u-1");
        assertThat(child.agentId()).isEqualTo("child-agent");
        assertThat(child.traceId()).isEqualTo("trace-a2a");
        assertThat(child.chainId()).isEqualTo("chain-fixed");
        assertThat(child.depth()).isEqualTo(1);
        assertThat(child.budget()).isEqualTo(50);
        assertThat(child.allowedTools()).containsExactlyInAnyOrder("tool_a");
        assertThat(child.permissions()).containsExactlyInAnyOrder("read");
        assertThat(child.role()).isEqualTo(ActorRole.TENANT_USER);
        assertThat(child.sessionId()).isNotBlank();

        assertThat(service.findTask("t-1", task.taskId())).contains(task);
        assertThat(service.findTask("t-2", task.taskId())).isEmpty();
        assertThat(service.findTask(null, task.taskId())).isEmpty();
        assertThat(service.requireTask("t-1", task.taskId())).isEqualTo(task);
        assertThatThrownBy(() -> service.requireTask("t-2", task.taskId()))
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> {
                    HarnessException harness = (HarnessException) ex;
                    assertThat(harness.errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(harness.detail("taskId")).contains(task.taskId());
                    assertThat(harness.detail("tenantId")).contains("t-2");
                });
        assertThat(service.tasksForTenant("t-1")).containsExactly(task);
        assertThat(service.tasksForTenant("t-2")).isEmpty();
        assertThat(service.chainTasks("t-1", "chain-fixed")).containsExactly(task);
        assertThat(service.chainTasks("t-2", "chain-fixed")).isEmpty();
        assertThat(service.chainTasks("t-1", null)).isEmpty();

        A2ATask inherited = service.sendTask(parent, "child-agent", "继承任务");
        assertThat(inherited.completed()).isTrue();
        assertThat(inherited.parentTaskId()).isNull();
        assertThat(inherited.depth()).isEqualTo(1);
        assertThat(inherited.budget()).isEqualTo(50L);
        assertThat(inherited.allowedTools()).containsExactlyInAnyOrder("tool_a", "tool_b");
        assertThat(inherited.permissions()).containsExactlyInAnyOrder("read", "write");
        assertThat(inherited.result()).isEqualTo("child-result:child-agent");
        assertThat(inherited.chainId()).isEqualTo("chain-fixed");
        assertThat(inherited.traceId()).isEqualTo("trace-a2a");
        assertThat(service.tasksForTenant("t-1")).containsExactlyInAnyOrder(task, inherited);

        ExecutionContext delegated = service.delegatedContext(task, parent);
        assertThat(delegated.executionId()).isEqualTo(task.executionId());
        assertThat(delegated.tenantId()).isEqualTo("t-1");
        assertThat(delegated.userId()).isEqualTo("u-1");
        assertThat(delegated.traceId()).isEqualTo("trace-a2a");
        assertThat(delegated.chainId()).isEqualTo("chain-fixed");
        assertThat(delegated.sessionId()).isEqualTo("sess-parent");
        assertThat(delegated.agentId()).isEqualTo("child-agent");
        assertThat(delegated.depth()).isEqualTo(1);
        assertThat(delegated.budget()).isEqualTo(50);
        assertThat(delegated.allowedTools()).containsExactlyInAnyOrder("tool_a");
        assertThat(delegated.permissions()).containsExactlyInAnyOrder("read");
        assertThat(delegated.role()).isEqualTo(ActorRole.TENANT_USER);

        assertValidation(() -> service.sendTask(null, "child-agent", "x"));
        assertValidation(() -> service.sendTask(parent, " ", "x"));
        assertValidation(() -> service.sendTask(parent, "child-agent", " "));
        assertValidation(() -> service.delegatedContext(null, parent));
        assertValidation(() -> service.delegatedContext(task, null));
        assertValidation(() -> new A2ATaskService(null, new DecayService()));
    }

    @Test
    void recordsFailureNodeAndIsolatesA2ATimeouts() {
        Stack stack = standardStack();
        A2ATaskService service = new A2ATaskService(stack.runtime, new DecayService());
        ExecutionContext parent = parentContext();

        A2ATask disabled = service.sendTask(parent, "disabled-agent", "任务");
        assertThat(disabled.failed()).isTrue();
        assertThat(disabled.status()).isEqualTo(A2ATaskStatus.FAILED);
        assertThat(disabled.errorCode()).isEqualTo("FORBIDDEN");
        assertThat(disabled.failureNode()).isEqualTo("disabled-agent");
        assertThat(disabled.failureReason()).contains("租户未启用该 Agent");
        assertThat(disabled.result()).isNull();
        assertThat(disabled.finishedAtMillis()).isGreaterThanOrEqualTo(disabled.createdAtMillis());

        A2ATask ghost = service.sendTask(parent, "ghost-agent", "任务");
        assertThat(ghost.failed()).isTrue();
        assertThat(ghost.errorCode()).isEqualTo("NOT_FOUND");
        assertThat(ghost.failureNode()).isEqualTo("ghost-agent");
        assertThat(ghost.failureReason()).contains("Agent 未注册");

        A2ATask broken = service.sendTask(parent, "broken-agent", "任务");
        assertThat(broken.failed()).isTrue();
        assertThat(broken.errorCode()).isEqualTo("MODEL_UPSTREAM_ERROR");
        assertThat(broken.failureNode()).isEqualTo("broken-agent");
        assertThat(broken.failureReason()).contains("模型调用失败").contains("模型服务不可用");
        assertThat(broken.result()).isNull();

        try (ProtocolCallGuard guard = new ProtocolCallGuard("a2a-test")) {
            A2ATaskService timeoutService = new A2ATaskService(stack.runtime, new DecayService(),
                    guard, Duration.ofMillis(120));
            long start = System.nanoTime();
            A2ATask timedOut = timeoutService.sendTask(parent, "slow-agent", "慢任务");
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(500));
            assertThat(timedOut.failed()).isTrue();
            assertThat(timedOut.errorCode()).isEqualTo("TIMEOUT");
            assertThat(timedOut.failureNode()).isEqualTo("slow-agent");
            assertThat(timedOut.failureReason()).contains("协议调用超时");
            assertThat(timedOut.result()).isNull();

            // 超时错误隔离：同一服务后续正常任务不受影响
            A2ATask recovered = timeoutService.sendTask(parent, "child-agent", "恢复任务");
            assertThat(recovered.completed()).isTrue();
            assertThat(recovered.result()).isEqualTo("child-result:child-agent");
        }
    }

    @Test
    void runsChainWithDecayTracePropagationAndFailureStop() {
        List<String> seenAgents = new CopyOnWriteArrayList<>();
        List<String> seenInputs = new CopyOnWriteArrayList<>();
        AgentModel chainModel = request -> {
            seenAgents.add(request.agentId());
            String lastUser = "";
            for (AgentMessage message : request.messages()) {
                if ("user".equals(message.role())) {
                    lastUser = message.content();
                }
            }
            seenInputs.add(lastUser);
            return ModelReply.text("RESULT-" + request.agentId(), 1, 1);
        };
        Stack stack = new Stack(chainModel);
        A2ATaskService taskService = new A2ATaskService(stack.runtime, new DecayService());
        A2AChainCoordinator coordinator = new A2AChainCoordinator(taskService);
        assertThat(coordinator.taskService()).isSameAs(taskService);

        A2AChainResult result = coordinator.runChain("t-1", "u-1", "原始输入", "trace-chain-1",
                Set.of("read"), Set.of("*"), 80L);
        assertThat(result.succeeded()).isTrue();
        assertThat(result.status()).isEqualTo(A2ATaskStatus.COMPLETED);
        assertThat(result.tenantId()).isEqualTo("t-1");
        assertThat(result.userId()).isEqualTo("u-1");
        assertThat(result.traceId()).isEqualTo("trace-chain-1");
        assertThat(result.chainId()).startsWith("chain-");
        assertThat(result.failedNode()).isNull();
        assertThat(result.failureReason()).isNull();
        assertThat(result.finalResult()).isEqualTo("RESULT-scoring-agent");
        assertThat(result.tasks()).hasSize(4);
        assertThat(result.finalTask().targetAgentId()).isEqualTo("scoring-agent");

        List<A2ATask> tasks = result.tasks();
        assertThat(tasks).extracting(A2ATask::targetAgentId).containsExactly(
                "parse-agent", "assessment-agent", "consistency-agent", "scoring-agent");
        assertThat(tasks).extracting(A2ATask::sourceAgentId).containsExactly(
                A2AChainCoordinator.ORCHESTRATOR, "parse-agent", "assessment-agent", "consistency-agent");
        assertThat(tasks).extracting(A2ATask::depth).containsExactly(1, 2, 3, 4);
        assertThat(tasks.get(0).parentTaskId()).isNull();
        assertThat(tasks.get(1).parentTaskId()).isEqualTo(tasks.get(0).taskId());
        assertThat(tasks.get(2).parentTaskId()).isEqualTo(tasks.get(1).taskId());
        assertThat(tasks.get(3).parentTaskId()).isEqualTo(tasks.get(2).taskId());

        List<String> expectedInputs = List.of("原始输入", "RESULT-parse-agent",
                "RESULT-assessment-agent", "RESULT-consistency-agent");
        for (int i = 0; i < tasks.size(); i++) {
            A2ATask task = tasks.get(i);
            assertThat(task.status()).isEqualTo(A2ATaskStatus.COMPLETED);
            assertThat(task.tenantId()).isEqualTo("t-1");
            assertThat(task.userId()).isEqualTo("u-1");
            assertThat(task.traceId()).isEqualTo("trace-chain-1");
            assertThat(task.chainId()).isEqualTo(result.chainId());
            assertThat(task.input()).isEqualTo(expectedInputs.get(i));
            assertThat(task.result()).isEqualTo("RESULT-" + task.targetAgentId());
            assertThat(task.allowedTools()).containsExactlyInAnyOrder("*");
            assertThat(task.permissions()).containsExactlyInAnyOrder("read");
            assertThat(task.budget()).isEqualTo(80L);
            assertThat(task.depth()).isEqualTo(i + 1);
            assertThat(task.executionId()).startsWith("exec-");
            assertThat(task.errorCode()).isNull();
            assertThat(task.failureNode()).isNull();
        }

        assertThat(seenAgents).containsExactly(
                "parse-agent", "assessment-agent", "consistency-agent", "scoring-agent");
        assertThat(seenInputs).containsExactly(expectedInputs.toArray(String[]::new));

        assertThat(taskService.chainTasks("t-1", result.chainId())).hasSize(4);
        assertThat(taskService.chainTasks("t-2", result.chainId())).isEmpty();

        assertThat(stack.captured).hasSize(4);
        for (int i = 0; i < stack.captured.size(); i++) {
            ExecutionContext ctx = stack.captured.get(i);
            assertThat(ctx.chainId()).isEqualTo(result.chainId());
            assertThat(ctx.traceId()).isEqualTo("trace-chain-1");
            assertThat(ctx.tenantId()).isEqualTo("t-1");
            assertThat(ctx.agentId()).isEqualTo(tasks.get(i).targetAgentId());
            assertThat(ctx.depth()).isEqualTo(i + 1);
        }
        for (String agentId : A2AChainCoordinator.CHAIN_AGENTS) {
            assertThat(stack.catalog.isRegistered(agentId)).isTrue();
            assertThat(stack.catalog.isEnabledForTenant("t-1", agentId)).isTrue();
        }

        assertValidation(() -> new A2AChainCoordinator(null));
        assertValidation(() -> coordinator.runChain("", "u-1", "输入"));
        assertValidation(() -> coordinator.runChain("t-1", "u-1", " "));
    }

    @Test
    void stopsFailedChainAtBrokenNodeAndKeepsServiceIsolated() {
        List<String> seenAgents = new CopyOnWriteArrayList<>();
        AgentModel failingModel = request -> {
            seenAgents.add(request.agentId());
            if (A2AChainCoordinator.CONSISTENCY_AGENT.equals(request.agentId())) {
                throw new HarnessException(ErrorCode.MODEL_UPSTREAM_ERROR, "模型服务不可用");
            }
            return ModelReply.text("RESULT-" + request.agentId(), 1, 1);
        };
        Stack stack = new Stack(failingModel);
        A2ATaskService taskService = new A2ATaskService(stack.runtime, new DecayService());
        A2AChainCoordinator coordinator = new A2AChainCoordinator(taskService);

        A2AChainResult result = coordinator.runChain("t-1", "u-1", "失败链输入");
        assertThat(result.succeeded()).isFalse();
        assertThat(result.status()).isEqualTo(A2ATaskStatus.FAILED);
        assertThat(result.tenantId()).isEqualTo("t-1");
        assertThat(result.userId()).isEqualTo("u-1");
        assertThat(result.chainId()).startsWith("chain-");
        assertThat(result.traceId()).isNotBlank();
        assertThat(result.failedNode()).isEqualTo("consistency-agent");
        assertThat(result.failureReason()).contains("模型调用失败").contains("模型服务不可用");
        assertThat(result.finalResult()).isNull();
        assertThat(result.tasks()).hasSize(3);
        assertThat(result.tasks()).extracting(A2ATask::targetAgentId)
                .containsExactly("parse-agent", "assessment-agent", "consistency-agent");
        assertThat(result.tasks().get(0).completed()).isTrue();
        assertThat(result.tasks().get(1).completed()).isTrue();
        A2ATask failedTask = result.tasks().get(2);
        assertThat(failedTask.failed()).isTrue();
        assertThat(failedTask.errorCode()).isEqualTo("MODEL_UPSTREAM_ERROR");
        assertThat(failedTask.failureNode()).isEqualTo("consistency-agent");
        assertThat(failedTask.failureReason()).contains("模型调用失败");
        assertThat(seenAgents).containsExactly("parse-agent", "assessment-agent", "consistency-agent");

        ExecutionContext parent = ExecutionContext.builder()
                .executionId("exec-parent-2")
                .tenantId("t-1")
                .userId("u-1")
                .agentId("parent-agent")
                .traceId("trace-a2a-2")
                .chainId("chain-iso")
                .budget(50)
                .permissions(Set.of("read"))
                .allowedTools(Set.of("*"))
                .build();
        A2ATask isolated = taskService.sendTask(parent, A2AChainCoordinator.PARSE_AGENT, "隔离验证");
        assertThat(isolated.completed()).isTrue();
        assertThat(isolated.result()).isEqualTo("RESULT-parse-agent");
        assertThat(isolated.depth()).isEqualTo(1);
        assertThat(isolated.traceId()).isEqualTo("trace-a2a-2");
        assertThat(isolated.chainId()).isEqualTo("chain-iso");
    }

    private static void assertValidation(ThrowingRunnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(HarnessException.class)
                .satisfies(ex -> assertThat(((HarnessException) ex).errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR));
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
