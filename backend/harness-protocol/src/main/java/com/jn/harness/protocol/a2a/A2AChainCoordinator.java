package com.jn.harness.protocol.a2a;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.trace.TraceContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * A2A 链式协同编排：“解析—测评—一致性—评分”四步依次委派，
 * 每步继承上一环节的链路标识与衰减后上下文，任一步失败即停止并返回失败节点信息。
 */
public class A2AChainCoordinator {

    public static final String ORCHESTRATOR = "chain-orchestrator";
    public static final String PARSE_AGENT = "parse-agent";
    public static final String ASSESSMENT_AGENT = "assessment-agent";
    public static final String CONSISTENCY_AGENT = "consistency-agent";
    public static final String SCORING_AGENT = "scoring-agent";

    public static final List<String> CHAIN_AGENTS = List.of(
            PARSE_AGENT, ASSESSMENT_AGENT, CONSISTENCY_AGENT, SCORING_AGENT);

    private final A2ATaskService taskService;

    public A2AChainCoordinator(A2ATaskService taskService) {
        if (taskService == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "A2A 链式协同缺少任务服务");
        }
        this.taskService = taskService;
        registerChainAgents(taskService.runtime().catalog());
    }

    private static void registerChainAgents(AgentCatalog catalog) {
        if (catalog == null) {
            return;
        }
        registerIfAbsent(catalog, PARSE_AGENT, "解析 Agent", "解析输入材料并提取结构化要素",
                "你是解析助手。请解析输入材料，提取关键要素、约束条件与待验证信息，用不超过 300 字的中文要点输出结构化解析结果。");
        registerIfAbsent(catalog, ASSESSMENT_AGENT, "测评 Agent", "基于解析结果进行多维度测评",
                "你是测评助手。请基于上一步解析结果进行多维度测评，给出各项评分与判定依据，用不超过 300 字的中文要点输出。");
        registerIfAbsent(catalog, CONSISTENCY_AGENT, "一致性 Agent", "检查解析与测评结果的一致性",
                "你是一致性检查助手。请比对解析结果与测评结论，指出冲突、遗漏与风险点并给出修正建议，用不超过 300 字的中文要点输出。");
        registerIfAbsent(catalog, SCORING_AGENT, "评分 Agent", "汇总前序环节输出最终评分与结论",
                "你是评分助手。请汇总前序解析、测评与一致性检查结果，用不超过 300 字的中文输出最终评分与结论摘要。");
    }

    private static void registerIfAbsent(AgentCatalog catalog, String agentId, String displayName,
                                         String description, String systemPrompt) {
        if (catalog.isRegistered(agentId)) {
            return;
        }
        // 链节点复用内置 Agent 的 token 预算与长超时：真实模型单节点推理可达数十秒，
        // 默认 4096/30s 会触发截断重试或执行超时（F-11）
        catalog.register(new AgentDefinition(agentId, displayName, description, "a2a-chain", "rag-chat",
                systemPrompt, Set.of("a2a-chain"), Set.of(), 8, AgentCatalog.DEFAULT_TOKEN_BUDGET,
                AgentCatalog.LONG_TIMEOUT));
    }

    public A2AChainResult runChain(String tenantId, String userId, String input) {
        return runChain(tenantId, userId, input, null, Set.of(), Set.of("*"), 100L);
    }

    public A2AChainResult runChain(String tenantId, String userId, String input, String traceId,
                                   Set<String> permissions, Set<String> allowedTools, long budget) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "A2A 链式协同缺少租户标识");
        }
        if (input == null || input.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "A2A 链式协同缺少输入内容");
        }
        String safeUser = userId == null || userId.isBlank() ? "anonymous" : userId;
        String effectiveTrace = TraceContext.currentOrNew();
        if (traceId != null && !traceId.isBlank()) {
            effectiveTrace = traceId;
        }
        String chainId = "chain-" + UUID.randomUUID();
        int rootBudget = budget <= 0 ? 100 : (int) Math.min(Integer.MAX_VALUE, budget);
        ExecutionContext root = ExecutionContext.builder()
                .executionId("exec-" + UUID.randomUUID())
                .tenantId(tenantId)
                .userId(safeUser)
                .agentId(ORCHESTRATOR)
                .sessionId("a2a-" + chainId)
                .traceId(effectiveTrace)
                .chainId(chainId)
                .depth(0)
                .budget(rootBudget)
                .role(ActorRole.TENANT_USER)
                .permissions(permissions == null ? Set.of() : permissions)
                .allowedTools(allowedTools == null || allowedTools.isEmpty() ? Set.of("*") : allowedTools)
                .build();

        AgentCatalog catalog = taskService.runtime().catalog();
        for (String agentId : CHAIN_AGENTS) {
            if (!catalog.isEnabledForTenant(tenantId, agentId)) {
                catalog.enableForTenant(tenantId, agentId);
            }
        }

        List<A2ATask> tasks = new ArrayList<>();
        ExecutionContext parent = root;
        String parentTaskId = null;
        String stepInput = input;
        for (String agentId : CHAIN_AGENTS) {
            A2ATask task = taskService.sendTask(parent, agentId, stepInput, parent.budget(),
                    parent.allowedTools(), parent.permissions(), parentTaskId);
            tasks.add(task);
            if (task.status() != A2ATaskStatus.COMPLETED) {
                String failedNode = task.failureNode() == null ? agentId : task.failureNode();
                return new A2AChainResult(tenantId, safeUser, effectiveTrace, chainId,
                        A2ATaskStatus.FAILED, failedNode, task.failureReason(), List.copyOf(tasks), null);
            }
            parent = taskService.delegatedContext(task, parent);
            parentTaskId = task.taskId();
            if (task.result() != null && !task.result().isBlank()) {
                stepInput = task.result();
            }
        }
        A2ATask last = tasks.get(tasks.size() - 1);
        return new A2AChainResult(tenantId, safeUser, effectiveTrace, chainId,
                A2ATaskStatus.COMPLETED, null, null, List.copyOf(tasks), last.result());
    }

    public A2ATaskService taskService() {
        return taskService;
    }
}
