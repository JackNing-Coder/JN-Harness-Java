package com.jn.harness.agent.catalog;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 垂直 Agent 配置目录：内置报告生成、RAG 问答、客户跟进、压测编排、缺陷归因、用例自愈六类配置，
 * 并维护按租户的启用集合，确保不同租户启用的 Agent 相互隔离。
 */
public class AgentCatalog {

    public static final String REPORT_GEN = "report-gen";
    public static final String RAG_CHAT = "rag-chat";
    public static final String CUSTOMER_FOLLOWUP = "customer-followup";
    public static final String STRESS_ORCHESTRATION = "stress-orchestration";
    public static final String DEFECT_TRIAGE = "defect-triage";
    public static final String CASE_HEAL = "case-heal";

    private final Map<String, AgentDefinition> definitions = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> tenantEnabled = new ConcurrentHashMap<>();

    /** 构造并默认注册六类内置垂直 Agent 配置（尚未对任何租户启用）。 */
    public AgentCatalog() {
        registerBuiltins();
    }

    public static AgentCatalog withBuiltins() {
        return new AgentCatalog();
    }

    /** 内置 Agent 默认 token 预算：真实模型携带工具声明与多轮观察时单轮可达数千 token，需覆盖多轮工具闭环。 */
    public static final int DEFAULT_TOKEN_BUDGET = 32768;

    /** 内置 Agent 默认执行超时：真实模型多轮工具往返单次调用约 5–10s，需覆盖完整闭环。 */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(120);

    /** 长耗时 Agent 默认执行超时：覆盖真实模型多轮推理或链式协同等长耗时场景。 */
    public static final Duration LONG_TIMEOUT = Duration.ofSeconds(180);

    private void registerBuiltins() {
        register(new AgentDefinition(REPORT_GEN, "报告生成 Agent", "依据多源证据分章节生成结构化报告",
                "report", "report-gen",
                "你是企业报告生成助手。请基于检索到的证据分章节撰写结构清晰、结论明确的中文报告，必须引用证据来源，禁止编造数据。",
                Set.of("report-generation", "knowledge-retrieval"),
                Set.of("evidence_search", "metric_query", "report_generate", "read_skill", "search_skill"),
                8, DEFAULT_TOKEN_BUDGET, DEFAULT_TIMEOUT));
        register(new AgentDefinition(RAG_CHAT, "RAG 问答 Agent", "基于知识库证据进行多轮问答与引用",
                "knowledge", "rag-chat",
                "你是知识问答助手。请优先依据检索到的知识证据回答问题，给出引用来源；证据不足时明确说明无法确认。",
                Set.of("rag", "knowledge-retrieval"),
                Set.of("evidence_search", "graph_query", "metric_query", "read_skill", "search_skill"),
                6, DEFAULT_TOKEN_BUDGET, DEFAULT_TIMEOUT));
        register(new AgentDefinition(CUSTOMER_FOLLOWUP, "客户跟进 Agent", "结合客户画像生成跟进策略与触达话术",
                "sales", "customer-followup",
                "你是客户跟进助手。请结合客户画像、历史互动与预算偏好，输出可执行的跟进计划与沟通话术，并记录关键偏好。",
                Set.of("sales-followup", "memory"),
                Set.of("customer_profile", "followup_draft", "memory_add", "read_skill", "search_skill"),
                8, DEFAULT_TOKEN_BUDGET, DEFAULT_TIMEOUT));
        register(new AgentDefinition(STRESS_ORCHESTRATION, "压测编排 Agent", "生成压测方案并编排压测执行与结果汇总",
                "testing", "stress-orchestration",
                "你是压测编排助手。请根据目标系统与负载目标设计压测方案，编排压测任务并汇总指标与风险提示。",
                Set.of("performance-testing"),
                Set.of("stress_plan", "sandbox_execute", "report_generate", "read_skill", "search_skill"),
                8, DEFAULT_TOKEN_BUDGET, LONG_TIMEOUT));
        register(new AgentDefinition(DEFECT_TRIAGE, "缺陷归因 Agent", "结合日志与代码证据定位缺陷根因",
                "quality", "defect-triage",
                "你是缺陷归因助手。请按证据链分析日志与代码线索，给出最可能的根因、影响范围与验证建议，并明确置信度。",
                Set.of("defect-analysis"),
                Set.of("log_query", "code_search", "evidence_search", "read_skill", "search_skill"),
                10, DEFAULT_TOKEN_BUDGET, LONG_TIMEOUT));
        register(new AgentDefinition(CASE_HEAL, "用例自愈 Agent", "基于失败信息修复测试用例并回归验证",
                "testing", "case-heal",
                "你是用例自愈助手。请根据失败断言与页面或接口变化定位原因，修复测试用例并在沙箱中回归验证。",
                Set.of("test-healing"),
                Set.of("case_read", "case_update", "sandbox_execute", "read_skill", "search_skill"),
                8, DEFAULT_TOKEN_BUDGET, DEFAULT_TIMEOUT));
    }

    /** 注册或覆盖一个垂直 Agent 定义。 */
    public AgentDefinition register(AgentDefinition definition) {
        if (definition == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "Agent 定义不能为空");
        }
        definitions.put(definition.agentId(), definition);
        return definition;
    }

    public Optional<AgentDefinition> get(String agentId) {
        if (agentId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(definitions.get(agentId));
    }

    public List<AgentDefinition> list() {
        List<AgentDefinition> list = new ArrayList<>(definitions.values());
        list.sort(Comparator.comparing(AgentDefinition::agentId));
        return list;
    }

    public boolean isRegistered(String agentId) {
        return agentId != null && definitions.containsKey(agentId);
    }

    /** 为租户启用指定 Agent；Agent 未注册时抛出 NOT_FOUND。 */
    public void enableForTenant(String tenantId, String agentId) {
        requireTenant(tenantId);
        if (agentId == null || !definitions.containsKey(agentId)) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "Agent 未注册: " + agentId,
                    Map.<String, Object>of("agentId", String.valueOf(agentId)));
        }
        tenantEnabled.computeIfAbsent(tenantId, key -> ConcurrentHashMap.newKeySet()).add(agentId);
    }

    public boolean disableForTenant(String tenantId, String agentId) {
        if (tenantId == null || agentId == null) {
            return false;
        }
        Set<String> enabled = tenantEnabled.get(tenantId);
        if (enabled == null) {
            return false;
        }
        boolean removed = enabled.remove(agentId);
        if (removed) {
            return true;
        }
        return false;
    }

    public boolean isEnabledForTenant(String tenantId, String agentId) {
        if (tenantId == null || agentId == null) {
            return false;
        }
        Set<String> enabled = tenantEnabled.get(tenantId);
        return enabled != null && enabled.contains(agentId);
    }

    /** 返回租户已启用的 Agent 定义列表（按 agentId 排序）。 */
    public List<AgentDefinition> listForTenant(String tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        Set<String> enabled = tenantEnabled.get(tenantId);
        if (enabled == null || enabled.isEmpty()) {
            return List.of();
        }
        List<AgentDefinition> list = new ArrayList<>();
        for (String agentId : enabled) {
            AgentDefinition definition = definitions.get(agentId);
            if (definition != null) {
                list.add(definition);
            }
        }
        list.sort(Comparator.comparing(AgentDefinition::agentId));
        return list;
    }

    /** 校验并返回租户可用 Agent：未注册抛 NOT_FOUND，未对租户启用抛 FORBIDDEN。 */
    public AgentDefinition require(String tenantId, String agentId) {
        requireTenant(tenantId);
        if (agentId == null || agentId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "agentId 不能为空");
        }
        AgentDefinition definition = definitions.get(agentId);
        if (definition == null) {
            throw new HarnessException(ErrorCode.NOT_FOUND, "Agent 未注册: " + agentId,
                    Map.<String, Object>of("agentId", agentId));
        }
        if (!isEnabledForTenant(tenantId, agentId)) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("tenantId", tenantId);
            details.put("agentId", agentId);
            throw new HarnessException(ErrorCode.FORBIDDEN, "租户未启用该 Agent: " + agentId, details);
        }
        return definition;
    }

    private static void requireTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "租户标识不能为空");
        }
    }
}
