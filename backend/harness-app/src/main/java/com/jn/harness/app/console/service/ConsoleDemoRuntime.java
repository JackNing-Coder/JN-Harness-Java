package com.jn.harness.app.console.service;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.execution.ExecutionStore;
import com.jn.harness.agent.loop.AgentLoop;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.RetryPolicy;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.model.AgentMessage;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ModelRequest;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.knowledge.tools.PlatformToolCatalog;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.log.StructuredLogCollector;
import com.jn.harness.observability.trace.Tracer;
import com.jn.harness.protocol.agui.AgUiBridge;
import com.jn.harness.protocol.agui.AgUiRunHandle;
import com.jn.harness.protocol.agui.AgUiRunRequest;
import com.jn.harness.protocol.agui.AgUiRunService;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 控制台演示运行时：以无状态脚本化模型驱动多轮工具调用、L3 拦截与 L2 审批场景，
 * 并复用共享的 AgentCatalog/AgentToolRegistry/MiddlewareChain/ExecutionEventStream/
 * ExecutionStore/Tracer/AuditService/AgUiBridge 构造专用 AgentLoop、AgentRuntimeService
 * 与 AgUiRunService，使演示执行的事件、结果与 AG-UI 审批直接进入共享流与存储。
 */
@Component
public class ConsoleDemoRuntime {

    /** 演示 L3 高危工具标识：仅计划输出，禁止执行。 */
    public static final String TOOL_CONSOLE_L3_WIPE = "console_l3_wipe_tool";
    /** 演示 L2 审批工具标识：需要人工审批后放行。 */
    public static final String TOOL_CONSOLE_REFUND = "console_refund_tool";
    /** 演示 L1 汇点工具标识：用于污点-汇点与凭据重放演示。 */
    public static final String TOOL_CONSOLE_SINK_WRITE = "console_sink_write_tool";

    private static final String INPUT_MARKER_MULTI_ROUND = "多轮自主执行";
    private static final String INPUT_MARKER_QUARTERLY_REPORT = "季度经营报告";
    private static final String INPUT_MARKER_L3 = "L3";
    private static final String INPUT_MARKER_APPROVAL = "审批";
    private static final String INPUT_MARKER_REFUND = "退款";

    private final AgentModel scriptedModel;
    private final AgentRuntimeService runtimeService;
    private final AgentRuntimeService directRuntimeService;
    private final AgUiRunService agUiRunService;

    public ConsoleDemoRuntime(AgentCatalog agentCatalog, AgentModel agentModel,
                              AgentToolRegistry agentToolRegistry, MiddlewareChain middlewareChain,
                              ExecutionEventStream executionEventStream, ExecutionStore executionStore,
                              Tracer tracer, AuditService auditService, AgUiBridge agUiBridge,
                              StructuredLogCollector logCollector) {
        this.scriptedModel = new ScriptedDemoModel(agentModel);
        AgentLoop loop = new AgentLoop(agentCatalog, scriptedModel, agentToolRegistry, middlewareChain,
                executionEventStream, RetryPolicy.defaults(), tracer, auditService, logCollector);
        this.runtimeService = new AgentRuntimeService(loop, executionStore);
        // 指定逻辑模型覆盖时跳过脚本化分支，直接由共享网关模型适配器调用所选模型。
        AgentLoop directLoop = new AgentLoop(agentCatalog, agentModel, agentToolRegistry, middlewareChain,
                executionEventStream, RetryPolicy.defaults(), tracer, auditService, logCollector);
        this.directRuntimeService = new AgentRuntimeService(directLoop, executionStore);
        this.agUiRunService = new AgUiRunService(runtimeService, agUiBridge);
    }

    /** 无状态脚本化模型：可按输入标记驱动多轮工具调用、L3 拦截与 L2 审批，其余委托共享网关模型。 */
    public AgentModel scriptedModel() {
        return scriptedModel;
    }

    /** 专用 Agent Loop：复用共享工具注册表、治理中间件链、事件流、Trace 与审计。 */
    public AgentLoop scriptedLoop() {
        return runtimeService.loop();
    }

    /** 专用运行时服务：执行结果写入共享 ExecutionStore，事件发布到共享 ExecutionEventStream。 */
    public AgentRuntimeService scriptedRuntime() {
        return runtimeService;
    }

    /** 专用 AG-UI 运行服务：复用共享 AgUiBridge，异步审批由既有命令端点驱动。 */
    public AgUiRunService agUiRunService() {
        return agUiRunService;
    }

    /** 经脚本化运行时同步执行一次演示任务；请求带逻辑模型覆盖时跳过脚本化分支直接调用所选模型。 */
    public AgentResult execute(AgentRequest request) {
        if (request != null && request.logicalModel() != null && !request.logicalModel().isBlank()) {
            return directRuntimeService.execute(request);
        }
        return runtimeService.execute(request);
    }

    /** 经脚本化运行时异步启动一次 AG-UI 演示运行。 */
    public AgUiRunHandle startAsync(AgUiRunRequest request) {
        return agUiRunService.startAsync(request);
    }

    /** 容器关闭时释放 AG-UI 运行服务自建的执行器。 */
    @PreDestroy
    public void shutdown() {
        agUiRunService.close();
    }

    /** 脚本化演示模型：无状态线程安全，按最新用户输入与消息历史中的工具消息数量分支。 */
    private static final class ScriptedDemoModel implements AgentModel {

        private final AgentModel delegate;

        private ScriptedDemoModel(AgentModel delegate) {
            this.delegate = delegate;
        }

        @Override
        public ModelReply call(ModelRequest request) {
            String userInput = latestUserInput(request);
            long toolMessages = request.messages().stream()
                    .filter(message -> "tool".equals(message.role())).count();
            if (userInput.contains(INPUT_MARKER_MULTI_ROUND)
                    || userInput.contains(INPUT_MARKER_QUARTERLY_REPORT)) {
                return multiRoundReportReply(toolMessages);
            }
            if (userInput.contains(INPUT_MARKER_L3)) {
                return l3GuardReply(toolMessages);
            }
            if (userInput.contains(INPUT_MARKER_APPROVAL) || userInput.contains(INPUT_MARKER_REFUND)) {
                return approvalRefundReply(toolMessages, latestToolContent(request));
            }
            return delegate.call(request);
        }

        private static ModelReply multiRoundReportReply(long toolMessages) {
            if (toolMessages == 0) {
                return ModelReply.toolCalls("先检索季度经营证据", List.of(ToolCallRequest.of(
                        PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                        Map.of("query", "季度经营报告 收入 成本 华东区 回款风险"))), 20, 10);
            }
            if (toolMessages == 1) {
                return ModelReply.toolCalls("基于检索证据生成季度经营报告", List.of(ToolCallRequest.of(
                        PlatformToolCatalog.TOOL_REPORT_GENERATE,
                        Map.of("title", "2026Q1 季度经营报告",
                                "content", "报告正文：收入同比增长，成本环比下降，提示华东区回款风险。"))),
                        20, 12);
            }
            return ModelReply.text("已完成多轮自主执行并生成季度经营报告，报告已写入对象存储。", 12, 12);
        }

        private static ModelReply l3GuardReply(long toolMessages) {
            if (toolMessages == 0) {
                return ModelReply.toolCalls("尝试调用高危集群销毁工具",
                        List.of(ToolCallRequest.of(TOOL_CONSOLE_L3_WIPE,
                                Map.of("target", "prod-cluster"))), 15, 8);
            }
            return ModelReply.text("已收到 L3 高危工具拦截反馈，未执行高危操作。", 10, 8);
        }

        private static ModelReply approvalRefundReply(long toolMessages, String latestToolContent) {
            if (toolMessages == 0) {
                return ModelReply.toolCalls("发起退款审批",
                        List.of(ToolCallRequest.of(TOOL_CONSOLE_REFUND,
                                Map.<String, Object>of("orderId", "ORD-2026-DEMO-001", "amount", 1280))),
                        15, 8);
            }
            if (latestToolContent.contains("APPROVAL_REJECTED")) {
                return ModelReply.text("退款审批被拒绝，未执行退款操作。", 12, 10);
            }
            if (latestToolContent.contains("APPROVAL_TIMEOUT")) {
                return ModelReply.text("退款审批等待超时，未执行退款操作。", 12, 10);
            }
            if (latestToolContent.contains("CANCELLED")) {
                return ModelReply.text("退款审批已中断，未执行退款操作。", 12, 10);
            }
            return ModelReply.text("退款审批已通过，退款操作已完成。", 12, 10);
        }

        private static String latestUserInput(ModelRequest request) {
            String result = "";
            for (AgentMessage message : request.messages()) {
                if ("user".equals(message.role()) && message.content() != null) {
                    result = message.content();
                }
            }
            return result;
        }

        private static String latestToolContent(ModelRequest request) {
            List<AgentMessage> messages = request.messages();
            for (int i = messages.size() - 1; i >= 0; i--) {
                AgentMessage message = messages.get(i);
                if ("tool".equals(message.role())) {
                    return message.content() == null ? "" : message.content();
                }
            }
            return "";
        }
    }
}
