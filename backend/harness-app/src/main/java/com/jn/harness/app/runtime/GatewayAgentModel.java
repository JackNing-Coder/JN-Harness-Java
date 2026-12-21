package com.jn.harness.app.runtime;

import com.jn.harness.agent.model.AgentMessage;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.model.ModelReply;
import com.jn.harness.agent.model.ModelRequest;
import com.jn.harness.agent.model.ToolCallRequest;
import com.jn.harness.agent.model.ToolDescriptor;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.llm.LlmGatewayService;
import com.jn.harness.llm.auth.VirtualKeyService;
import com.jn.harness.llm.model.ChatMessage;
import com.jn.harness.llm.model.LlmRequest;
import com.jn.harness.llm.model.LlmResponse;
import com.jn.harness.llm.model.ToolCall;
import com.jn.harness.llm.model.ToolSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Agent 层模型端口到多租户 LLM 网关的适配器：
 * 按租户懒签发并缓存虚拟 Key，将 Agent 模型请求转换为网关请求，
 * 并通过逻辑模型名经网关完成路由、配额、语义缓存、降级与计量；
 * 默认输出预算面向推理模型（4096 tokens，可由 harness.llm.agent.* 配置），
 * 上游因输出预算截断（finishReason=length 且无工具调用）时翻倍预算重试一次。
 */
public class GatewayAgentModel implements AgentModel {

    /** 默认输出 token 预算：推理模型思考过程会消耗 output tokens，1024 极易截断为空内容。 */
    public static final int DEFAULT_MAX_TOKENS = 4096;
    /** 默认采样温度。 */
    public static final double DEFAULT_TEMPERATURE = 0.7d;
    /** 截断重试时输出预算的翻倍上限。 */
    public static final int MAX_RETRY_MAX_TOKENS = 16384;

    private final LlmGatewayService gateway;
    private final VirtualKeyService keys;
    private final int maxTokens;
    private final double temperature;
    private final Map<String, String> tenantApiKeys = new ConcurrentHashMap<>();

    public GatewayAgentModel(LlmGatewayService gateway, VirtualKeyService keys) {
        this(gateway, keys, DEFAULT_MAX_TOKENS, DEFAULT_TEMPERATURE);
    }

    public GatewayAgentModel(LlmGatewayService gateway, VirtualKeyService keys, int maxTokens, double temperature) {
        if (gateway == null || keys == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "网关模型适配器缺少网关服务或虚拟 Key 服务");
        }
        this.gateway = gateway;
        this.keys = keys;
        this.maxTokens = maxTokens <= 0 ? DEFAULT_MAX_TOKENS : maxTokens;
        this.temperature = temperature < 0 ? DEFAULT_TEMPERATURE : temperature;
    }

    public int maxTokens() {
        return maxTokens;
    }

    public double temperature() {
        return temperature;
    }

    @Override
    public ModelReply call(ModelRequest request) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "模型请求不能为空");
        }
        String tenantId = request.tenantId();
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "模型调用缺少租户标识");
        }
        String apiKey = tenantApiKeys.computeIfAbsent(tenantId,
                tenant -> keys.issue(tenant, Set.of("*")).apiKey());

        List<ChatMessage> messages = new ArrayList<>();
        if (!request.systemPrompt().isBlank()) {
            messages.add(ChatMessage.system(request.systemPrompt()));
        }
        for (AgentMessage message : request.messages()) {
            if ("assistant".equals(message.role()) && !message.toolCalls().isEmpty()) {
                List<ToolCall> toolCalls = new ArrayList<>();
                for (ToolCallRequest call : message.toolCalls()) {
                    toolCalls.add(new ToolCall(call.callId(), call.toolId(), call.arguments()));
                }
                messages.add(ChatMessage.assistantToolCalls(message.content(), toolCalls));
            } else if ("tool".equals(message.role())) {
                messages.add(ChatMessage.tool(message.toolCallId(), message.content()));
            } else {
                messages.add(new ChatMessage(message.role(), message.content()));
            }
        }
        List<ToolSpec> tools = new ArrayList<>();
        for (ToolDescriptor descriptor : request.tools()) {
            tools.add(new ToolSpec(descriptor.toolId(), descriptor.description(), descriptor.inputSchema()));
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        if (request.executionId() != null && !request.executionId().isBlank()) {
            metadata.put("executionId", request.executionId());
        }
        if (request.userId() != null && !request.userId().isBlank()) {
            metadata.put("userId", request.userId());
        }
        String scene = request.scene() == null || request.scene().isBlank() ? null : request.scene();
        LlmRequest llmRequest = new LlmRequest(apiKey, request.logicalModel(), scene, messages,
                temperature, maxTokens, false, request.agentId(), request.traceId(), metadata, tools);
        LlmResponse response = gateway.chat(llmRequest);
        int inputTokens = response.inputTokens();
        int outputTokens = response.outputTokens();
        if (shouldRetryWithLargerBudget(response) && maxTokens < MAX_RETRY_MAX_TOKENS) {
            int retryMaxTokens = (int) Math.min((long) maxTokens * 2L, MAX_RETRY_MAX_TOKENS);
            LlmResponse retried = gateway.chat(llmRequest.withMaxTokens(retryMaxTokens));
            inputTokens += retried.inputTokens();
            outputTokens += retried.outputTokens();
            response = retried;
        }
        List<ToolCallRequest> toolCalls = new ArrayList<>();
        for (ToolCall call : response.toolCalls()) {
            toolCalls.add(new ToolCallRequest(call.id(), resolveToolId(call.name(), request.tools()),
                    call.arguments()));
        }
        return new ModelReply(response.content(), toolCalls, inputTokens, outputTokens,
                response.finishReason());
    }

    /** 上游因输出预算截断且未产生工具调用时，翻倍预算重试一次以拿到完整结论。 */
    private static boolean shouldRetryWithLargerBudget(LlmResponse response) {
        return "length".equalsIgnoreCase(response.finishReason()) && response.toolCalls().isEmpty();
    }

    /** 上游函数名优先按工具标识匹配，其次按工具名称兜底，未匹配时保留原值交由治理层拒绝。 */
    private static String resolveToolId(String name, List<ToolDescriptor> tools) {
        if (name == null || name.isBlank()) {
            return name;
        }
        for (ToolDescriptor descriptor : tools) {
            if (name.equals(descriptor.toolId())) {
                return descriptor.toolId();
            }
        }
        for (ToolDescriptor descriptor : tools) {
            if (name.equals(descriptor.name())) {
                return descriptor.toolId();
            }
        }
        return name;
    }
}
