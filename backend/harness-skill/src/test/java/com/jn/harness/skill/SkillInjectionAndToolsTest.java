package com.jn.harness.skill;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.skill.model.SkillAccessContext;
import com.jn.harness.skill.model.SkillArtifact;
import com.jn.harness.skill.model.SkillInjectionContext;
import com.jn.harness.skill.registry.SkillRegistry;
import com.jn.harness.skill.service.SkillAccessService;
import com.jn.harness.skill.service.SkillInjectionService;
import com.jn.harness.skill.snapshot.ExecutionSkillStateRegistry;
import com.jn.harness.skill.snapshot.SkillSnapshot;
import com.jn.harness.skill.snapshot.SkillSnapshotManager;
import com.jn.harness.skill.tools.SkillRiskLevel;
import com.jn.harness.skill.tools.SkillToolCall;
import com.jn.harness.skill.tools.SkillToolCatalog;
import com.jn.harness.skill.tools.SkillToolDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 7（7.3）执行前技能注入与 read_skill/search_skill 能力测试：
 * 覆盖系统提示词技能描述片段组合与字符预算截断、按标识或原子引用读取完整内容、
 * 关键词与业务域检索、以及技能工具的只读治理元数据。
 */
class SkillInjectionAndToolsTest {

    private static final String TENANT = "tenant-a";
    private static final String REPORT_DOMAIN = "report-generation";
    private static final String EVAL_DOMAIN = "evaluation";
    private static final Instant NOW = Instant.parse("2026-03-10T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String OUTLINE_ID = "report-outline";
    private static final String CHART_ID = "report-chart";
    private static final String EVAL_ID = "eval-scheme";
    private static final String OUTLINE_V1 = "报告大纲：先写摘要，再写章节大纲。";
    private static final String OUTLINE_V2 = "v2 报告大纲：摘要、章节结构与结论规范。";

    private SkillRegistry registry;
    private SkillSnapshotManager snapshotManager;
    private ExecutionSkillStateRegistry executionStates;
    private SkillAccessService accessService;
    private SkillInjectionService injectionService;
    private SkillToolCatalog toolCatalog;

    @BeforeEach
    void setUp() {
        registry = new SkillRegistry();
        registry.publish(OUTLINE_ID, "报告大纲规范", "定义报告章节大纲与摘要写法", REPORT_DOMAIN, OUTLINE_V1);
        registry.publish(CHART_ID, "报告图表规范", "说明图表与数据的可视化要求", REPORT_DOMAIN,
                "图表需标注数据来源与口径。");
        registry.publish(EVAL_ID, "测评方案规范", "定义测评用例与评分标准", EVAL_DOMAIN,
                "测评域机密内容不得跨域注入。");
        snapshotManager = new SkillSnapshotManager(registry, FIXED_CLOCK);
        executionStates = new ExecutionSkillStateRegistry();
        accessService = new SkillAccessService(snapshotManager, executionStates);
        injectionService = new SkillInjectionService(accessService, SkillInjectionService.DEFAULT_MAX_CHARS,
                FIXED_CLOCK);
        toolCatalog = new SkillToolCatalog(accessService);
    }

    @Test
    void composesInjectionFragmentFromVisibleSkillsOnly() {
        SkillAccessContext reportContext = SkillAccessContext.of(TENANT, "report-agent",
                Set.of(REPORT_DOMAIN), Set.of());
        SkillInjectionContext injection = injectionService.compose(reportContext);

        assertTrue(injection.hasSkills());
        assertFalse(injection.isEmpty());
        assertEquals(1L, injection.snapshotGeneration());
        assertEquals(NOW, injection.generatedAt());
        assertEquals(List.of(CHART_ID, OUTLINE_ID),
                injection.skills().stream().map(SkillArtifact::skillId).toList());
        String fragment = injection.fragment();
        assertTrue(fragment.startsWith(SkillInjectionService.HEADER));
        assertTrue(fragment.contains(SkillInjectionService.USAGE_HINT));
        assertTrue(fragment.contains(
                "- [report-outline@v1] 报告大纲规范：定义报告章节大纲与摘要写法（业务域: report-generation）"),
                fragment);
        assertTrue(fragment.contains(
                "- [report-chart@v1] 报告图表规范：说明图表与数据的可视化要求（业务域: report-generation）"),
                fragment);
        assertFalse(fragment.contains(EVAL_ID));
        assertFalse(fragment.contains("测评方案"));
        assertFalse(fragment.contains("测评域机密内容不得跨域注入"));
        assertFalse(fragment.contains(OUTLINE_V1), "注入片段只暴露技能描述，不暴露完整内容");

        // 无匹配业务域时不注入任何技能
        SkillInjectionContext none = injectionService.compose(
                SkillAccessContext.of(TENANT, "unknown-agent", Set.of("sales-followup"), Set.of()));
        assertTrue(none.isEmpty());
        assertEquals("", none.fragment());
        assertFalse(none.hasSkills());

        // 字符预算截断：只保留预算内可展示的技能
        SkillInjectionService budgeted = new SkillInjectionService(accessService, 100, FIXED_CLOCK);
        SkillInjectionContext truncated = budgeted.compose(reportContext);
        assertTrue(truncated.fragment().length() <= 100, "片段长度应受字符预算约束");
        assertTrue(truncated.fragment().contains("- [report-chart@v1]"));
        assertFalse(truncated.fragment().contains("报告大纲规范"));
        assertFalse(truncated.skills().isEmpty());
    }

    @Test
    void readSkillToolReturnsFullContentAndLoadsHistoryByReference() {
        SkillArtifact v1 = registry.findVersion(OUTLINE_ID, 1).orElseThrow();

        // 钉住 v1 快照后发布 v2 并刷新
        executionStates.bind("exec-pin", snapshotManager.current());
        SkillArtifact v2 = registry.publish(OUTLINE_ID, "报告大纲规范", "新版报告大纲与摘要写法",
                REPORT_DOMAIN, OUTLINE_V2);
        SkillSnapshot refreshed = snapshotManager.refresh();
        assertEquals(2L, refreshed.generation());

        SkillToolCall pinnedCall = call("exec-pin", TENANT, Set.of(REPORT_DOMAIN));
        Map<String, Object> pinned = readSkill(pinnedCall, Map.of("skillId", OUTLINE_ID));
        assertEquals(OUTLINE_ID, pinned.get("skillId"));
        assertEquals("报告大纲规范", pinned.get("name"));
        assertEquals("定义报告章节大纲与摘要写法", pinned.get("description"));
        assertEquals(REPORT_DOMAIN, pinned.get("domain"));
        assertEquals(1, pinned.get("version"));
        assertEquals(v1.refId(), pinned.get("refId"));
        assertEquals(v1.contentHash(), pinned.get("contentHash"));
        assertEquals(List.of(), pinned.get("requiredPermissions"));
        assertNotNull(pinned.get("publishedAt"));
        assertEquals(OUTLINE_V1, pinned.get("content"));

        // 进行中执行显式传旧引用仍读取 v1
        assertEquals(OUTLINE_V1,
                readSkill(pinnedCall, Map.of("skillId", OUTLINE_ID, "ref", v1.refId())).get("content"));

        // 新执行读取最新 v2，但携带旧引用仍可按引用读取 v1
        SkillToolCall freshCall = call("exec-fresh", TENANT, Set.of(REPORT_DOMAIN));
        Map<String, Object> latest = readSkill(freshCall, Map.of("skillId", OUTLINE_ID));
        assertEquals(2, latest.get("version"));
        assertEquals(v2.refId(), latest.get("refId"));
        assertEquals(OUTLINE_V2, latest.get("content"));
        Map<String, Object> byRef = readSkill(freshCall, Map.of("skillId", OUTLINE_ID, "ref", v1.refId()));
        assertEquals(1, byRef.get("version"));
        assertEquals(v1.refId(), byRef.get("refId"));
        assertEquals(OUTLINE_V1, byRef.get("content"));

        // 引用与技能标识不匹配
        HarnessException mismatch = assertThrows(HarnessException.class,
                () -> readSkill(freshCall, Map.of("skillId", CHART_ID, "ref", v1.refId())));
        assertEquals(ErrorCode.VALIDATION_ERROR, mismatch.errorCode());
        assertEquals("ref", mismatch.detail("field").orElse(null));

        // 不存在的原子引用
        HarnessException missingRef = assertThrows(HarnessException.class, () -> readSkill(freshCall,
                Map.of("skillId", OUTLINE_ID, "ref",
                        "skill://report-generation/report-outline@v9#deadbeef")));
        assertEquals(ErrorCode.NOT_FOUND, missingRef.errorCode());
        assertTrue(String.valueOf(missingRef.detail("refId").orElse("")).contains("@v9"));

        // 参数与工具校验
        assertEquals("skillId", validation(() -> toolCatalog.execute(SkillToolCatalog.TOOL_READ_SKILL,
                Map.of(), freshCall)).detail("field").orElse(null));
        HarnessException unknownSkill = assertThrows(HarnessException.class,
                () -> readSkill(freshCall, Map.of("skillId", "ghost")));
        assertEquals(ErrorCode.NOT_FOUND, unknownSkill.errorCode());
        assertEquals("ghost", unknownSkill.detail("skillId").orElse(null));
        HarnessException unknownTool = assertThrows(HarnessException.class,
                () -> toolCatalog.execute("delete_skill", Map.of(), freshCall));
        assertEquals(ErrorCode.TOOL_NOT_REGISTERED, unknownTool.errorCode());
        assertEquals("delete_skill", unknownTool.detail("toolId").orElse(null));
        assertEquals("toolId", validation(() -> toolCatalog.execute(" ", Map.of(), freshCall))
                .detail("field").orElse(null));
        HarnessException missingCall = assertThrows(HarnessException.class,
                () -> toolCatalog.execute(SkillToolCatalog.TOOL_READ_SKILL, Map.of(), null));
        assertEquals("call", missingCall.detail("field").orElse(null));
        assertEquals("tenantId", validation(() -> SkillToolCall.builder().build())
                .detail("field").orElse(null));
    }

    @Test
    void skillToolDefinitionsExposeReadOnlyGovernanceMetadata() {
        assertEquals(List.of(SkillToolCatalog.TOOL_READ_SKILL, SkillToolCatalog.TOOL_SEARCH_SKILL),
                toolCatalog.definitions().stream().map(SkillToolDefinition::toolId).toList());

        SkillToolDefinition read = toolCatalog.find(SkillToolCatalog.TOOL_READ_SKILL).orElseThrow();
        assertEquals("object", read.inputSchema().get("type"));
        assertEquals(List.of("skillId"), read.inputSchema().get("required"));
        assertTrue(read.inputSchema().get("properties").toString().contains("ref"));
        assertEquals(SkillRiskLevel.L0, read.riskLevel());
        assertEquals("tenant", read.resourceScope());
        assertReadOnlyGuardrails(read);

        SkillToolDefinition search = toolCatalog.find(SkillToolCatalog.TOOL_SEARCH_SKILL).orElseThrow();
        assertEquals("object", search.inputSchema().get("type"));
        assertEquals(List.of("keyword"), search.inputSchema().get("required"));
        assertTrue(search.inputSchema().get("properties").toString().contains("domain"));
        assertEquals(SkillRiskLevel.L0, search.riskLevel());
        assertEquals("tenant", search.resourceScope());
        assertReadOnlyGuardrails(search);

        assertTrue(toolCatalog.find(" ").isEmpty());
        assertEquals(accessService, toolCatalog.accessService());
    }

    @Test
    void searchSkillToolSearchesVisibleSkillsByKeywordAndDomain() {
        SkillToolCall reportCall = call("exec-search", TENANT, Set.of(REPORT_DOMAIN));
        Map<String, Object> byKeyword = searchSkill(reportCall, Map.of("keyword", "报告"));
        assertEquals("报告", byKeyword.get("keyword"));
        assertFalse(byKeyword.containsKey("domain"));
        assertEquals(2, byKeyword.get("count"));
        List<Map<String, Object>> skills = skillsOf(byKeyword);
        assertEquals(List.of(CHART_ID, OUTLINE_ID),
                skills.stream().map(item -> item.get("skillId")).toList());
        Map<String, Object> first = skills.get(0);
        assertEquals("报告图表规范", first.get("name"));
        assertEquals(REPORT_DOMAIN, first.get("domain"));
        assertEquals(1, first.get("version"));
        assertNotNull(first.get("refId"));
        assertNotNull(first.get("contentHash"));
        assertEquals(List.of(), first.get("requiredPermissions"));
        assertNotNull(first.get("publishedAt"));
        assertFalse(first.containsKey("content"), "检索结果仅返回摘要，不包含技能完整内容");

        // 多个关键词需全部命中
        Map<String, Object> multi = searchSkill(reportCall, Map.of("keyword", "报告 摘要"));
        assertEquals(1, multi.get("count"));
        assertEquals(OUTLINE_ID, skillsOf(multi).get(0).get("skillId"));

        // 业务域过滤
        Map<String, Object> filtered = searchSkill(reportCall, Map.of("keyword", "报告", "domain", REPORT_DOMAIN));
        assertEquals(REPORT_DOMAIN, filtered.get("domain"));
        assertEquals(2, filtered.get("count"));
        assertEquals(0, searchSkill(reportCall, Map.of("keyword", "报告", "domain", EVAL_DOMAIN)).get("count"));

        // 测评域技能对报告域 Agent 不可见（即使关键词命中内容）
        assertEquals(0, searchSkill(reportCall, Map.of("keyword", "测评")).get("count"));
        assertEquals(0, searchSkill(reportCall, Map.of("keyword", "测评域机密内容")).get("count"));
        SkillToolCall dualDomainCall = call("exec-eval", TENANT, Set.of(REPORT_DOMAIN, EVAL_DOMAIN));
        Map<String, Object> evalResult = searchSkill(dualDomainCall,
                Map.of("keyword", "测评", "domain", EVAL_DOMAIN));
        assertEquals(1, evalResult.get("count"));
        assertEquals(EVAL_ID, skillsOf(evalResult).get(0).get("skillId"));

        // 缺少关键词校验
        assertEquals("keyword", validation(() -> toolCatalog.execute(SkillToolCatalog.TOOL_SEARCH_SKILL,
                Map.of(), reportCall)).detail("field").orElse(null));
    }

    // ------------------------------------------------------------------ helpers

    private static SkillToolCall call(String executionId, String tenantId, Set<String> allowedDomains) {
        return SkillToolCall.builder()
                .tenantId(tenantId).userId("u-1").agentId("report-agent")
                .allowedDomains(allowedDomains).permissions(Set.of()).explicitSkillIds(Set.of())
                .executionId(executionId).traceId("trace-1").build();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readSkill(SkillToolCall call, Map<String, Object> args) {
        return (Map<String, Object>) toolCatalog.execute(SkillToolCatalog.TOOL_READ_SKILL, args, call);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> searchSkill(SkillToolCall call, Map<String, Object> args) {
        return (Map<String, Object>) toolCatalog.execute(SkillToolCatalog.TOOL_SEARCH_SKILL, args, call);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> skillsOf(Map<String, Object> response) {
        return (List<Map<String, Object>>) response.get("skills");
    }

    private static void assertReadOnlyGuardrails(SkillToolDefinition definition) {
        Map<String, String> guardrails = definition.guardrails();
        assertTrue(guardrails.keySet().containsAll(SkillToolDefinition.REQUIRED_GUARDRAILS));
        assertEquals("none", guardrails.get("side_effect"));
        assertEquals("read_only", guardrails.get("reversibility"));
        assertEquals("tenant", guardrails.get("blast_radius"));
        assertEquals("internal", guardrails.get("data_class"));
        assertEquals("false", guardrails.get("requires_ticket"));
        assertEquals("auto", guardrails.get("approval_mode"));
        assertEquals("full", guardrails.get("audit_level"));
        assertEquals("true", guardrails.get("idempotent"));
        assertEquals("false", guardrails.get("network_access"));
    }

    private static HarnessException validation(org.junit.jupiter.api.function.Executable action) {
        return assertThrows(HarnessException.class, action);
    }
}
