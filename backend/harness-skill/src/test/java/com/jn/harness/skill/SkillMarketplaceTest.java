package com.jn.harness.skill;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.HashUtils;
import com.jn.harness.skill.model.SkillAccessContext;
import com.jn.harness.skill.model.SkillAccessDenial;
import com.jn.harness.skill.model.SkillAccessResolution;
import com.jn.harness.skill.model.SkillMarketplaceEntry;
import com.jn.harness.skill.model.SkillMarketplaceQuery;
import com.jn.harness.skill.registry.SkillRegistry;
import com.jn.harness.skill.service.SkillAccessService;
import com.jn.harness.skill.service.SkillInjectionService;
import com.jn.harness.skill.service.SkillMarketplaceService;
import com.jn.harness.skill.snapshot.ExecutionSkillStateRegistry;
import com.jn.harness.skill.snapshot.SkillSnapshotManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 7（7.5）技能市场检索、业务域筛选与灰度启用测试：
 * 覆盖市场检索结果字段、关键词与业务域筛选、按租户/业务域灰度的可见性差异，
 * 以及灰度范围外租户看不到也无法使用对应技能（快照刷新后访问同步生效）。
 */
class SkillMarketplaceTest {

    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";
    private static final String EVAL_ID = "eval-grader";
    private static final String TEMPLATE_ID = "report-template";
    private static final String EVAL_DOMAIN = "evaluation";
    private static final String REPORT_DOMAIN = "report-generation";
    private static final String EVAL_CONTENT = "评分需标注扣分项与理由";
    private static final Instant NOW = Instant.parse("2026-03-10T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private SkillRegistry registry;
    private SkillMarketplaceService marketplace;
    private SkillSnapshotManager snapshotManager;
    private SkillAccessService accessService;
    private SkillInjectionService injectionService;

    @BeforeEach
    void setUp() {
        registry = new SkillRegistry();
        registry.publish(EVAL_ID, "测评评分规范", "评分必须给出扣分理由", EVAL_DOMAIN, EVAL_CONTENT);
        registry.publish(TEMPLATE_ID, "报告模板", "企业报告标准模板", REPORT_DOMAIN, "模板包含摘要与结论章节");
        registry.enableGrayscale(EVAL_ID, 1, Set.of(TENANT_A), Set.of(EVAL_DOMAIN));
        marketplace = new SkillMarketplaceService(registry);
        snapshotManager = new SkillSnapshotManager(registry, FIXED_CLOCK);
        executionStates = new ExecutionSkillStateRegistry();
        accessService = new SkillAccessService(snapshotManager, executionStates);
        injectionService = new SkillInjectionService(accessService, 1600, FIXED_CLOCK);
    }

    private ExecutionSkillStateRegistry executionStates;

    @Test
    void marketplaceSearchFiltersByKeywordDomainAndTenantAndExposesEntryFields() {
        String evalHash = HashUtils.sha256Hex(EVAL_CONTENT);

        List<SkillMarketplaceEntry> visibleToA = marketplace.search(
                SkillMarketplaceQuery.of("评分", EVAL_DOMAIN, TENANT_A));
        assertEquals(1, visibleToA.size());
        SkillMarketplaceEntry entry = visibleToA.get(0);
        assertEquals(EVAL_ID, entry.skillId());
        assertEquals("测评评分规范", entry.name());
        assertEquals("评分必须给出扣分理由", entry.description());
        assertEquals(EVAL_DOMAIN, entry.domain());
        assertEquals(1, entry.version());
        assertEquals("skill://evaluation/eval-grader@v1#" + evalHash, entry.refId());
        assertEquals(evalHash, entry.contentHash());
        assertTrue(entry.requiredPermissions().isEmpty());
        assertTrue(entry.enabled());
        assertEquals(SkillMarketplaceEntry.STATUS_GRAYSCALE, entry.enablementStatus());
        assertEquals(Set.of(TENANT_A), entry.enabledTenants());
        assertEquals(Set.of(EVAL_DOMAIN), entry.enabledDomains());
        assertNotNull(entry.publishedAt());

        // 灰度范围外租户看不到测评技能，也无法使用
        assertTrue(marketplace.search(SkillMarketplaceQuery.of("评分", EVAL_DOMAIN, TENANT_B)).isEmpty());
        assertTrue(marketplace.search(SkillMarketplaceQuery.of(null, EVAL_DOMAIN, TENANT_B)).isEmpty());
        assertTrue(marketplace.find(EVAL_ID, TENANT_B).isEmpty());
        assertTrue(accessService.resolve(SkillAccessContext.of(TENANT_B, "eval-agent", Set.of(EVAL_DOMAIN),
                Set.of("*"))).skillIds().isEmpty());

        // 匿名目录展示全部技能与启用状态，全量启用技能对所有租户可见
        List<SkillMarketplaceEntry> anonymous = marketplace.search(SkillMarketplaceQuery.empty());
        assertEquals(List.of(EVAL_ID, TEMPLATE_ID),
                anonymous.stream().map(SkillMarketplaceEntry::skillId).toList());
        SkillMarketplaceEntry evalAnonymous = anonymous.get(0);
        assertEquals(SkillMarketplaceEntry.STATUS_GRAYSCALE, evalAnonymous.enablementStatus());
        assertFalse(evalAnonymous.enabled());
        SkillMarketplaceEntry templateAnonymous = anonymous.get(1);
        assertEquals(SkillMarketplaceEntry.STATUS_FULL, templateAnonymous.enablementStatus());
        assertTrue(templateAnonymous.enabled());
        assertTrue(templateAnonymous.enabledTenants().isEmpty());
        assertTrue(templateAnonymous.enabledDomains().isEmpty());
        assertTrue(templateAnonymous.requiredPermissions().isEmpty());

        Optional<SkillMarketplaceEntry> templateForB = marketplace.find(TEMPLATE_ID, TENANT_B);
        assertTrue(templateForB.isPresent());
        assertTrue(templateForB.get().enabled());
        assertEquals(SkillMarketplaceEntry.STATUS_FULL, templateForB.get().enablementStatus());

        // 关键词需全部命中；按业务域与租户筛选
        assertEquals(1, marketplace.search(SkillMarketplaceQuery.of("评分 扣分", null, TENANT_A)).size());
        assertTrue(marketplace.search(SkillMarketplaceQuery.of("评分 不存在的词", null, TENANT_A)).isEmpty());
        List<SkillMarketplaceEntry> templateHits = marketplace.search(
                SkillMarketplaceQuery.of("模板", null, TENANT_B));
        assertEquals(1, templateHits.size());
        assertEquals(TEMPLATE_ID, templateHits.get(0).skillId());
        assertEquals(1, marketplace.search(SkillMarketplaceQuery.of(null, REPORT_DOMAIN, TENANT_A)).size());
        assertEquals(EVAL_ID,
                marketplace.search(SkillMarketplaceQuery.of(null, EVAL_DOMAIN, TENANT_A)).get(0).skillId());
        assertTrue(marketplace.find("ghost", TENANT_A).isEmpty());
        assertTrue(marketplace.find(" ", null).isEmpty());

        // 灰度配置校验
        assertEquals("tenantIds", assertThrows(HarnessException.class,
                () -> marketplace.enableGrayscale(EVAL_ID, Set.of(), Set.of())).detail("field").orElse(null));
        assertEquals(ErrorCode.NOT_FOUND, assertThrows(HarnessException.class,
                () -> marketplace.enableGrayscale("ghost", Set.of(TENANT_A), Set.of())).errorCode());
        assertThrows(IllegalArgumentException.class, () -> new SkillMarketplaceService(null));
        assertEquals(registry, marketplace.registry());
    }

    @Test
    void grayscaleScopeControlsMarketplaceVisibilityAndSnapshotRefreshUsage() {
        SkillAccessContext tenantAContext = SkillAccessContext.of(TENANT_A, "eval-agent", Set.of(EVAL_DOMAIN),
                Set.of("*"));
        SkillAccessContext tenantBContext = SkillAccessContext.of(TENANT_B, "eval-agent", Set.of(EVAL_DOMAIN),
                Set.of("*"));

        assertEquals(List.of(EVAL_ID), accessService.resolve(tenantAContext).skillIds());
        assertEquals(EVAL_CONTENT, accessService.readSkill(tenantAContext, EVAL_ID).content());
        assertTrue(injectionService.compose(tenantAContext).fragment().contains(EVAL_ID));
        SkillAccessResolution deniedForB = accessService.resolve(tenantBContext);
        assertTrue(deniedForB.skills().isEmpty());
        assertEquals(List.of(EVAL_ID), deniedForB.deniedSkillIds());
        assertEquals(SkillAccessDenial.REASON_NOT_IN_GRAYSCALE, deniedForB.denied().get(0).reason());
        assertEquals(ErrorCode.NOT_FOUND, assertThrows(HarnessException.class,
                () -> accessService.readSkill(tenantBContext, EVAL_ID)).errorCode());
        assertTrue(injectionService.compose(tenantBContext).isEmpty());

        // 调整灰度范围为仅 report-generation 业务域：原租户 tenant-a 不再命中
        marketplace.enableGrayscale(EVAL_ID, 1, Set.of(), Set.of(REPORT_DOMAIN));
        // 技能市场直接读取注册表，立即生效
        assertTrue(marketplace.find(EVAL_ID, TENANT_A).isEmpty());
        assertTrue(marketplace.search(SkillMarketplaceQuery.of("评分", EVAL_DOMAIN, TENANT_A)).isEmpty());
        SkillMarketplaceEntry domainGray = marketplace.search(SkillMarketplaceQuery.of("评分", null, null)).get(0);
        assertFalse(domainGray.enabled());
        assertEquals(Set.of(REPORT_DOMAIN), domainGray.enabledDomains());
        assertTrue(domainGray.enabledTenants().isEmpty());
        assertTrue(marketplace.find(EVAL_ID, TENANT_B).isEmpty());
        // 未刷新快照前访问仍基于旧快照，刷新后同步拒绝
        assertEquals(List.of(EVAL_ID), accessService.resolve(tenantAContext).skillIds());
        snapshotManager.refresh();
        SkillAccessResolution refreshedDenied = accessService.resolve(tenantAContext);
        assertTrue(refreshedDenied.skills().isEmpty());
        assertEquals(List.of(EVAL_ID), refreshedDenied.deniedSkillIds());
        assertEquals(SkillAccessDenial.REASON_NOT_IN_GRAYSCALE, refreshedDenied.denied().get(0).reason());
        assertEquals(ErrorCode.NOT_FOUND, assertThrows(HarnessException.class,
                () -> accessService.readSkill(tenantAContext, EVAL_ID)).errorCode());
        assertTrue(injectionService.compose(tenantAContext).isEmpty());

        // 恢复全量启用：所有租户可见可用且市场展示 FULL
        marketplace.enableForAll(EVAL_ID);
        SkillMarketplaceEntry fullEntry = marketplace.find(EVAL_ID, TENANT_B).orElseThrow();
        assertTrue(fullEntry.enabled());
        assertEquals(SkillMarketplaceEntry.STATUS_FULL, fullEntry.enablementStatus());
        assertTrue(fullEntry.enabledTenants().isEmpty());
        assertTrue(fullEntry.enabledDomains().isEmpty());
        assertTrue(marketplace.find(EVAL_ID, TENANT_A).orElseThrow().enabled());
        snapshotManager.refresh();
        assertEquals(List.of(EVAL_ID), accessService.resolve(tenantBContext).skillIds());
        assertEquals(EVAL_CONTENT, accessService.readSkill(tenantBContext, EVAL_ID).content());
        assertTrue(injectionService.compose(tenantBContext).fragment().contains(EVAL_ID));
    }
}
