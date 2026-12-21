package com.jn.harness.agent.loop;

import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.model.AgentMessage;
import com.jn.harness.agent.model.ToolDescriptor;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.governance.model.Subject;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 一次 Agent 执行的可变运行时状态：消息、可用工具、迭代计数、token 累计与执行轨迹。
 * 仅在单次执行内使用，不跨执行共享，避免并发执行之间相互污染。
 */
public class AgentState {

    private final ExecutionContext executionContext;
    private final AgentRequest request;
    private final AgentDefinition definition;
    private final List<AgentMessage> messages = new ArrayList<>();
    private final List<ToolDescriptor> availableTools;
    private final List<AgentStep> steps = new ArrayList<>();
    private final Instant startedAt;
    private final long startNanos;
    private final int maxIterations;
    private final int tokenBudget;
    private final Duration timeout;
    private String systemPrompt;
    private int iteration;
    private int inputTokens;
    private int outputTokens;
    private String lastContent = "";

    public AgentState(ExecutionContext executionContext, AgentRequest request, AgentDefinition definition,
                      String systemPrompt, List<ToolDescriptor> availableTools, Instant startedAt) {
        this.executionContext = executionContext;
        this.request = request;
        this.definition = definition;
        this.systemPrompt = systemPrompt == null ? "" : systemPrompt;
        this.availableTools = availableTools == null ? List.of() : List.copyOf(availableTools);
        this.startedAt = startedAt == null ? Instant.now() : startedAt;
        this.startNanos = System.nanoTime();
        this.maxIterations = request.maxIterations() > 0 ? request.maxIterations() : definition.maxIterations();
        this.tokenBudget = request.tokenBudget() > 0 ? request.tokenBudget() : definition.tokenBudget();
        this.timeout = request.timeout() != null ? request.timeout() : definition.timeout();
        this.messages.add(AgentMessage.user(request.input()));
    }

    public ExecutionContext executionContext() { return executionContext; }
    public AgentRequest request() { return request; }
    public AgentDefinition definition() { return definition; }
    public Subject subject() { return AgentToolRegistry.subjectOf(executionContext); }

    public String systemPrompt() { return systemPrompt; }
    public void setSystemPrompt(String value) { this.systemPrompt = value == null ? "" : value; }

    public List<AgentMessage> messages() { return List.copyOf(messages); }
    public void addMessage(AgentMessage message) {
        if (message != null) {
            messages.add(message);
        }
    }

    public List<ToolDescriptor> availableTools() { return availableTools; }
    public boolean isToolAvailable(String toolId) {
        if (toolId == null) {
            return false;
        }
        return availableTools.stream().anyMatch(descriptor -> descriptor.toolId().equals(toolId));
    }

    public int iteration() { return iteration; }
    public int incrementIteration() { return ++iteration; }

    public int inputTokens() { return inputTokens; }
    public int outputTokens() { return outputTokens; }
    public int totalTokens() { return inputTokens + outputTokens; }
    public void addTokens(int input, int output) {
        this.inputTokens += Math.max(0, input);
        this.outputTokens += Math.max(0, output);
    }

    public int maxIterations() { return maxIterations; }
    public int tokenBudget() { return tokenBudget; }
    public Duration timeout() { return timeout; }
    public Instant startedAt() { return startedAt; }
    public Instant currentTime() { return Instant.now(); }
    public long elapsedMillis() { return (System.nanoTime() - startNanos) / 1_000_000L; }
    public boolean isTimedOut() { return elapsedMillis() >= Math.max(0L, timeout.toMillis()); }

    public void addStep(AgentStep step) {
        if (step != null) {
            steps.add(step);
        }
    }
    public List<AgentStep> steps() { return List.copyOf(steps); }

    public String lastContent() { return lastContent; }
    public void setLastContent(String content) { this.lastContent = content == null ? "" : content; }

    public boolean isCancelled() {
        return request.cancelSignal().isCancelled();
    }
}
