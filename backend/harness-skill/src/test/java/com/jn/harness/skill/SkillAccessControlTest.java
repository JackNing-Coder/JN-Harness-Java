package com.jn.harness.skill;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.skill.model.SkillAccessContext;
import com.jn.harness.skill.model.SkillAccessDenial;
import com.jn.harness.skill.model.SkillAccessResolution;
import com.jn.harness.skill.model.SkillArtifact;
import com.jn.harness.skill.registry.SkillRegistry;
import com.jn.harness.skill.service.SkillAccessService;
import com.jn.harness.skill.service.SkillInjectionService;
import com.jn.harness.skill.snapshot.ExecutionSkillStateRegistry;
import com.jn.harness.skill.snapshot.SkillSnapshotManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 7（7.4）三级技能访问拦截测试：
 * 覆盖显式指定优先于业务域匹配、业务域匹配优先于权限校验、
 * 跨域技能（如测评域技能不注入销售域 Agent）不可见、以及权限不足拒绝并返回缺失权限明细。
 */
class SkillAccessControlTest {

    private static final String TENANT = "tenant-a";
    private static final String SALES_DOMAIN = "sales-followup";
    private static final String EVAL_DOMAIN = "evaluation";
    private static final String PLAYBOOK = "sales-playbook";
    private static final String BACKUP = "sales-backup";
    private static final String VIP = "sales-vip";
    private static final String EVAL = "eval-scheme";
    private static final String PLAYBOOK_CONTENT = "v1 跟进流程：先确认预算再推荐方案";
    private static final Instant NOW = Instant.parse("2026-03-10T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private SkillRegistry registry;
    private SkillSnapshotManager snapshotManager;
    private ExecutionSkillStateRegistry executionStates;
    private SkillAccessService accessService;
    private SkillInjectionService injectionService;

    @BeforeEach
    void setUp() {
        registry = new SkillRegistry();
        registry.publish(PLAYBOOK, "销售跟进手册", "客户跟进策略与话术", SALES_DOMAIN, PLAYBOOK_CONTENT);
        registry.publish(BACKUP, "销售备份手册", "销售流程备份说明", SALES_DOMAIN, "备份流程：跟进超时后升级处理");
        registry.publish(VIP, "大客户手册", "大客户跟进与续约策略", SALES_DOMAIN,
                "大客户流程：关键决策链与续约节奏", Set.of("skill:vip"));
        registry.publish(EVAL, "测评方案", "测评用例与评分规则", EVAL_DOMAIN, "测评域机密内容：评分细则");
        snapshotManager = new SkillSnapshotManager(registry, FIXED_CLOCK);
        executionStates = new ExecutionSkillStateRegistry();
        accessService = new SkillAccessService(snapshotManager, executionStates);
        injectionService = new SkillInjectionService(accessService, 1600, FIXED_CLOCK);
    }

    @Test
    void domainModeFiltersCrossDomainSkillsAndRejectsInsufficientPermissions() {
        SkillAccessContext wildcard = SkillAccessContext.of(TENANT, "sales-agent", Set.of(SALES_DOMAIN), Set.of("*"));
        SkillAccessResolution allVisible = accessService.resolve(wildcard);
        assertEquals(SkillAccessResolution.MODE_DOMAIN, allVisible.mode());
        assertEquals(List.of(BACKUP, PLAYBOOK, VIP), allVisible.skillIds());
        assertTrue(allVisible.denied().isEmpty());
        assertEquals(1L, allVisible.snapshotGeneration());
        assertEquals(PLAYBOOK_CONTENT, accessService.readSkill(wildcard, PLAYBOOK).content());

        // 测评域技能即使权限为 * 也不得跨域暴露
        assertFalse(allVisible.skillIds().contains(EVAL));
        HarnessException crossDomain = assertThrows(HarnessException.class,
                () -> accessService.readSkill(wildcard, EVAL));
        assertEquals(ErrorCode.NOT_FOUND, crossDomain.errorCode());
        assertEquals(EVAL, crossDomain.detail("skillId").orElse(null));
        assertTrue(accessService.searchSkills(wildcard, "测评").isEmpty());
        assertTrue(accessService.searchSkills(wildcard, "评分规则").isEmpty());
        String wildcardFragment = injectionService.compose(wildcard).fragment();
        assertTrue(wildcardFragment.contains(PLAYBOOK));
        assertFalse(wildcardFragment.contains(EVAL));
        assertFalse(wildcardFragment.contains("测评方案"));

        // 权限不足：sales-vip 被权限门拦截
        SkillAccessContext basic = SkillAccessContext.of(TENANT, "sales-agent", Set.of(SALES_DOMAIN),
                Set.of("skill:basic"));
        SkillAccessResolution limited = accessService.resolve(basic);
        assertEquals(List.of(BACKUP, PLAYBOOK), limited.skillIds());
        assertEquals(List.of(VIP), limited.deniedSkillIds());
        SkillAccessDenial denial = limited.denied().get(0);
        assertEquals(VIP, denial.skillId());
        assertEquals(SALES_DOMAIN, denial.domain());
        assertEquals(SkillAccessDenial.REASON_PERMISSION_DENIED, denial.reason());
        assertEquals(Set.of("skill:vip"), denial.missingPermissions());

        HarnessException forbidden = assertThrows(HarnessException.class,
                () -> accessService.readSkill(basic, VIP));
        assertEquals(ErrorCode.FORBIDDEN, forbidden.errorCode());
        assertTrue(forbidden.getMessage().contains("权限不足"), forbidden.getMessage());
        assertEquals(VIP, forbidden.detail("skillId").orElse(null));
        assertEquals("skillId", forbidden.detail("field").orElse(null));
        assertEquals(List.of("skill:vip"), forbidden.detail("requiredPermissions").orElse(null));
        assertEquals(List.of("skill:vip"), forbidden.detail("missingPermissions").orElse(null));
        assertEquals("sales-agent", forbidden.detail("agentId").orElse(null));
        assertTrue(accessService.searchSkills(basic, "大客户").isEmpty());
        assertFalse(accessService.searchSkills(basic, "销售流程").isEmpty());
        String basicFragment = injectionService.compose(basic).fragment();
        assertTrue(basicFragment.contains(BACKUP));
        assertTrue(basicFragment.contains(PLAYBOOK));
        assertFalse(basicFragment.contains(VIP));
        assertFalse(basicFragment.contains("大客户手册"));

        // 无 Agent 标识时拒绝明细不包含 agentId
        SkillAccessContext anonymousAgent = new SkillAccessContext(TENANT, null, Set.of(SALES_DOMAIN), Set.of(),
                Set.of());
        HarnessException noAgent = assertThrows(HarnessException.class,
                () -> accessService.readSkill(anonymousAgent, VIP));
        assertEquals(ErrorCode.FORBIDDEN, noAgent.errorCode());
        assertFalse(noAgent.details().containsKey("agentId"));

        // 授予 skill:vip 后可读取并检索
        SkillAccessContext privileged = SkillAccessContext.of(TENANT, "sales-agent", Set.of(SALES_DOMAIN),
                Set.of("skill:vip"));
        assertEquals(List.of(BACKUP, PLAYBOOK, VIP), accessService.resolve(privileged).skillIds());
        assertEquals("大客户流程：关键决策链与续约节奏", accessService.readSkill(privileged, VIP).content());
        assertEquals(List.of(VIP), accessService.searchSkills(privileged, "大客户").stream()
                .map(SkillArtifact::skillId).toList());
        assertTrue(injectionService.compose(privileged).fragment().contains(VIP));
    }

    @Test
    void explicitSkillsTakePriorityOverDomainMatchingAndStayInsideAllowedDomains() {
        SkillAccessContext base = SkillAccessContext.of(TENANT, "sales-agent", Set.of(SALES_DOMAIN), Set.of("*"));

        // 显式指定单个技能：仅该技能可见，同域其他技能不注入
        SkillAccessContext explicit = base.withExplicitSkills(Set.of(PLAYBOOK));
        SkillAccessResolution resolution = accessService.resolve(explicit);
        assertEquals(SkillAccessResolution.MODE_EXPLICIT, resolution.mode());
        assertEquals(List.of(PLAYBOOK), resolution.skillIds());
        assertTrue(resolution.denied().isEmpty());
        assertEquals(PLAYBOOK_CONTENT, accessService.readSkill(explicit, PLAYBOOK).content());
        HarnessException notInExplicit = assertThrows(HarnessException.class,
                () -> accessService.readSkill(explicit, BACKUP));
        assertEquals(ErrorCode.NOT_FOUND, notInExplicit.errorCode());
        assertEquals(List.of(PLAYBOOK), accessService.searchSkills(explicit, "销售").stream()
                .map(SkillArtifact::skillId).toList());
        String fragment = injectionService.compose(explicit).fragment();
        assertTrue(fragment.contains("[sales-playbook@v1]"));
        assertFalse(fragment.contains(BACKUP));

        // 显式指定多个技能：权限校验仍然生效
        SkillAccessContext explicitMulti = SkillAccessContext.builder()
                .tenantId(TENANT).agentId("sales-agent").allowedDomains(Set.of(SALES_DOMAIN))
                .permissions(Set.of()).explicitSkillIds(Set.of(VIP, PLAYBOOK)).build();
        SkillAccessResolution multiResolution = accessService.resolve(explicitMulti);
        assertEquals(SkillAccessResolution.MODE_EXPLICIT, multiResolution.mode());
        assertEquals(1, multiResolution.skills().size());
        assertEquals(PLAYBOOK, multiResolution.skillIds().get(0));
        assertEquals(List.of(VIP), multiResolution.deniedSkillIds());
        assertEquals(SkillAccessDenial.REASON_PERMISSION_DENIED, multiResolution.denied().get(0).reason());
        assertEquals(Set.of("skill:vip"), multiResolution.denied().get(0).missingPermissions());
        HarnessException vipForbidden = assertThrows(HarnessException.class,
                () -> accessService.readSkill(explicitMulti, VIP));
        assertEquals(ErrorCode.FORBIDDEN, vipForbidden.errorCode());
        assertEquals(List.of(PLAYBOOK), accessService.searchSkills(explicitMulti, "销售").stream()
                .map(SkillArtifact::skillId).toList());

        // 显式指定跨域技能：业务域门优先拒绝，即使权限为 *
        SkillAccessContext explicitEval = base.withExplicitSkills(Set.of(EVAL));
        SkillAccessResolution evalResolution = accessService.resolve(explicitEval);
        assertEquals(SkillAccessResolution.MODE_EXPLICIT, evalResolution.mode());
        assertTrue(evalResolution.skills().isEmpty());
        assertEquals(List.of(EVAL), evalResolution.deniedSkillIds());
        SkillAccessDenial evalDenial = evalResolution.denied().get(0);
        assertEquals(EVAL_DOMAIN, evalDenial.domain());
        assertEquals(SkillAccessDenial.REASON_CROSS_DOMAIN, evalDenial.reason());
        assertTrue(evalDenial.missingPermissions().isEmpty());
        HarnessException evalHidden = assertThrows(HarnessException.class,
                () -> accessService.readSkill(explicitEval, EVAL));
        assertEquals(ErrorCode.NOT_FOUND, evalHidden.errorCode());
        assertTrue(accessService.searchSkills(explicitEval, "测评").isEmpty());
        assertTrue(injectionService.compose(explicitEval).isEmpty());

        // 显式指定不存在的技能静默跳过
        SkillAccessContext explicitUnknown = base.withExplicitSkills(Set.of("not-exist", PLAYBOOK));
        SkillAccessResolution unknownResolution = accessService.resolve(explicitUnknown);
        assertEquals(SkillAccessResolution.MODE_EXPLICIT, unknownResolution.mode());
        assertEquals(List.of(PLAYBOOK), unknownResolution.skillIds());
        assertTrue(unknownResolution.denied().isEmpty());
        assertEquals(ErrorCode.NOT_FOUND, assertThrows(HarnessException.class,
                () -> accessService.readSkill(explicitUnknown, "not-exist")).errorCode());

        // 参数校验
        assertEquals("context", validation(() -> accessService.resolve(null)).detail("field").orElse(null));
        assertEquals("context", validation(() -> accessService.readSkill(null, PLAYBOOK))
                .detail("field").orElse(null));
        assertEquals("skillId", validation(() -> accessService.readSkill(base, " ")).detail("field").orElse(null));
        assertEquals("keyword", validation(() -> accessService.searchSkills(base, " ")).detail("field").orElse(null));
        assertEquals("tenantId", validation(() -> SkillAccessContext.of(" ", "agent", Set.of(SALES_DOMAIN), Set.of()))
                .detail("field").orElse(null));
        assertThrows(IllegalArgumentException.class, () -> new SkillAccessService(null, executionStates));
    }

    private static HarnessException validation(org.junit.jupiter.api.function.Executable action) {
        return assertThrows(HarnessException.class, action);
    }
}
