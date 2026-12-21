package com.jn.harness.skill;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.HashUtils;
import com.jn.harness.skill.model.SkillArtifact;
import com.jn.harness.skill.model.SkillPublishRequest;
import com.jn.harness.skill.model.SkillRollout;
import com.jn.harness.skill.registry.SkillRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 7（7.1）技能注册表与不可变原子引用测试：
 * 覆盖发布生成原子引用（版本、业务域、权限要求、内容哈希）、发布后引用不可变、
 * 旧版本永久可按引用读取、重复版本禁止覆盖发布以及灰度范围维护。
 */
class SkillRegistryTest {

    private static final String CONTENT_V1 = "v1 内容：报告章节结构与摘要写法";
    private static final String CONTENT_V2 = "v2 内容：新版报告章节结构";

    @Test
    void publishCreatesImmutableAtomicReferenceWithHashVersionDomainAndPermissions() {
        SkillRegistry registry = new SkillRegistry();
        SkillArtifact v1 = registry.publish("report-outline", "报告大纲规范", "定义报告章节大纲与摘要写法",
                "report-generation", CONTENT_V1);
        String expectedHash = HashUtils.sha256Hex(CONTENT_V1);

        assertEquals(1, v1.version());
        assertEquals("report-generation", v1.domain());
        assertEquals(expectedHash, v1.contentHash());
        assertEquals("skill://report-generation/report-outline@v1#" + expectedHash, v1.refId());
        assertTrue(v1.requiredPermissions().isEmpty());
        assertNotNull(v1.publishedAt());
        assertEquals(v1, registry.findByRef(v1.refId()).orElseThrow());
        assertEquals(v1, registry.latest("report-outline").orElseThrow());

        SkillArtifact vip = registry.publish(SkillPublishRequest.builder()
                .skillId("vip-playbook").name("大客户手册").description("大客户跟进策略")
                .domain("sales-followup").content("vip 内容")
                .requiredPermissions(Set.of("skill:vip", " skill:vip ")).build());
        assertEquals(1, vip.version());
        assertEquals(Set.of("skill:vip"), vip.requiredPermissions());
        assertEquals(2, registry.skillCount());
        assertEquals(2, registry.artifactCount());
    }

    @Test
    void oldVersionRemainsReadableByReferenceAfterNewVersionPublished() {
        SkillRegistry registry = new SkillRegistry();
        SkillArtifact v1 = registry.publish("report-outline", "报告大纲规范", "定义报告章节大纲与摘要写法",
                "report-generation", CONTENT_V1);
        SkillArtifact v2 = registry.publish("report-outline", "报告大纲规范", "新版报告章节结构",
                "report-generation", CONTENT_V2);

        assertEquals(2, v2.version());
        assertNotEquals(v1.refId(), v2.refId());
        assertEquals(v1, registry.findByRef(v1.refId()).orElseThrow());
        assertTrue(registry.findByRef(v1.refId()).orElseThrow().content().contains("v1"));
        assertEquals(v2, registry.findByRef(v2.refId()).orElseThrow());
        assertEquals(v1, registry.findVersion("report-outline", 1).orElseThrow());
        assertEquals(2, registry.latest("report-outline").orElseThrow().version());
        assertEquals(List.of(1, 2),
                registry.versions("report-outline").stream().map(SkillArtifact::version).toList());
        assertEquals(2, registry.artifactCount());
    }

    @Test
    void explicitVersionAndAutoIncrementAndDuplicateVersionsRejected() {
        SkillRegistry registry = new SkillRegistry();
        SkillArtifact v5 = registry.publish(SkillPublishRequest.builder()
                .skillId("chart-guide").name("图表规范").description("图表与口径")
                .domain("report-generation").version(5).content("v5 内容").build());
        assertEquals(5, v5.version());
        assertEquals(5, registry.latestVersion("chart-guide"));
        SkillArtifact v6 = registry.publish("chart-guide", "图表规范", "图表与口径",
                "report-generation", "v6 内容");
        assertEquals(6, v6.version());
        assertEquals(0, registry.latestVersion("ghost"));

        HarnessException conflict = assertThrows(HarnessException.class, () -> registry.publish(
                SkillPublishRequest.builder().skillId("chart-guide").name("图表规范").description("图表与口径")
                        .domain("report-generation").version(5).content("覆盖内容").build()));
        assertEquals(ErrorCode.CONFLICT, conflict.errorCode());
        assertEquals("chart-guide", conflict.detail("skillId").orElse(null));
        assertEquals(5, conflict.detail("version").orElse(null));
        assertEquals(2, registry.artifactCount());
        assertEquals("v5 内容", registry.findVersion("chart-guide", 5).orElseThrow().content());
    }

    @Test
    void invalidPublishRequestAndTamperedArtifactRejected() {
        SkillRegistry registry = new SkillRegistry();
        assertEquals("request", validation(() -> registry.publish(null)).detail("field").orElse(null));
        assertEquals("skillId", validation(() -> SkillPublishRequest.builder()
                .skillId(" ").name("名称").domain("domain").content("内容").build()).detail("field").orElse(null));
        assertEquals("name", validation(() -> SkillPublishRequest.builder()
                .skillId("id").name(" ").domain("domain").content("内容").build()).detail("field").orElse(null));
        assertEquals("domain", validation(() -> SkillPublishRequest.builder()
                .skillId("id").name("名称").domain(" ").content("内容").build()).detail("field").orElse(null));
        assertEquals("content", validation(() -> SkillPublishRequest.builder()
                .skillId("id").name("名称").domain("domain").content(" ").build()).detail("field").orElse(null));

        // 篡改原子引用（引用与元数据不匹配）
        HarnessException refMismatch = assertThrows(HarnessException.class, () -> new SkillArtifact(
                "skill://report-generation/report-outline@v1#deadbeef", "report-outline", "报告大纲规范", "描述",
                "report-generation", 1, CONTENT_V1, null, Set.of(), Instant.now()));
        assertEquals(ErrorCode.VALIDATION_ERROR, refMismatch.errorCode());
        assertEquals("refId", refMismatch.detail("field").orElse(null));

        // 篡改内容哈希（哈希与内容不匹配）
        HarnessException hashMismatch = assertThrows(HarnessException.class, () -> new SkillArtifact(
                null, "report-outline", "报告大纲规范", "描述", "report-generation", 1, CONTENT_V1,
                "deadbeef", Set.of(), Instant.now()));
        assertEquals(ErrorCode.VALIDATION_ERROR, hashMismatch.errorCode());
        assertEquals("contentHash", hashMismatch.detail("field").orElse(null));

        // 非法版本与缺失元数据
        HarnessException badVersion = assertThrows(HarnessException.class, () -> new SkillArtifact(
                null, "report-outline", "报告大纲规范", "描述", "report-generation", 0, CONTENT_V1,
                null, Set.of(), Instant.now()));
        assertEquals("version", badVersion.detail("field").orElse(null));
        assertEquals("content", assertThrows(HarnessException.class, () -> new SkillArtifact(
                null, "report-outline", "报告大纲规范", "描述", "report-generation", 1, "  ",
                null, Set.of(), Instant.now())).detail("field").orElse(null));
        assertEquals("skillId", assertThrows(HarnessException.class, () -> new SkillArtifact(
                null, " ", "报告大纲规范", "描述", "report-generation", 1, CONTENT_V1,
                null, Set.of(), Instant.now())).detail("field").orElse(null));
        assertEquals("name", assertThrows(HarnessException.class, () -> new SkillArtifact(
                null, "report-outline", " ", "描述", "report-generation", 1, CONTENT_V1,
                null, Set.of(), Instant.now())).detail("field").orElse(null));
        assertEquals("domain", assertThrows(HarnessException.class, () -> new SkillArtifact(
                null, "report-outline", "报告大纲规范", "描述", " ",
                1, CONTENT_V1, null, Set.of(), Instant.now())).detail("field").orElse(null));

        // 篡改后重新构造与原始内容哈希一致时才能生成引用
        SkillArtifact art = SkillArtifact.create("report-outline", "报告大纲规范", "描述",
                "report-generation", 1, CONTENT_V1, Set.of(), Instant.now());
        assertEquals("skill://report-generation/report-outline@v1#" + HashUtils.sha256Hex(CONTENT_V1),
                art.refId());
        assertEquals(0, registry.latestVersion("ghost"));
    }

    @Test
    void grayscaleRolloutScopesByTenantAndDomainAndDefaultsToAll() {
        SkillRegistry registry = new SkillRegistry();
        registry.publish("eval-grader", "测评评分规范", "评分必须给出扣分理由", "evaluation",
                "评分需标注扣分项与理由");

        SkillRollout defaultRollout = registry.rolloutOf("eval-grader", 1);
        assertTrue(defaultRollout.unrestricted());
        assertEquals(SkillRollout.ALL, defaultRollout);
        assertTrue(defaultRollout.matches("any-tenant", "evaluation"));

        SkillRollout tenantRollout = registry.enableGrayscale("eval-grader", Set.of("tenant-a"), Set.of());
        assertFalse(tenantRollout.unrestricted());
        assertTrue(tenantRollout.matches("tenant-a", "evaluation"));
        assertFalse(tenantRollout.matches("tenant-b", "evaluation"));
        assertTrue(registry.rolloutOf("eval-grader", 1).matches("tenant-a", "evaluation"));
        assertEquals(tenantRollout, registry.rollouts().get("eval-grader@v1"));

        SkillRollout combined = registry.enableGrayscale("eval-grader", 1,
                Set.of("tenant-a"), Set.of("evaluation", "report-generation"));
        assertTrue(combined.matches("tenant-a", "evaluation"));
        assertFalse(combined.matches("tenant-a", "sales-followup"));
        assertFalse(combined.matches("tenant-b", "evaluation"));
        assertTrue(combined.matchesTenant("tenant-a"));
        assertEquals(Set.of("tenant-a"), combined.tenantIds());
        assertEquals(Set.of("evaluation", "report-generation"), combined.domains());

        // 新版本默认全量启用，不影响已有版本的灰度配置
        registry.publish("eval-grader", "测评评分规范", "评分必须给出扣分理由", "evaluation",
                "v2 评分需标注扣分项与理由");
        assertTrue(registry.rolloutOf("eval-grader", 2).unrestricted());
        assertTrue(registry.rolloutOf("eval-grader", 1).matches("tenant-a", "evaluation"));

        // 全量启用后恢复默认
        assertEquals(SkillRollout.ALL, registry.enableForAll("eval-grader", 1));
        assertTrue(registry.rolloutOf("eval-grader", 1).unrestricted());
        assertFalse(registry.rollouts().containsKey("eval-grader@v1"));
        assertTrue(registry.rolloutOf("eval-grader", 99).unrestricted());

        // 非法灰度配置与缺失技能
        HarnessException emptyRollout = validation(() -> registry.enableGrayscale("eval-grader", 2, Set.of(), Set.of()));
        assertEquals("tenantIds", emptyRollout.detail("field").orElse(null));
        HarnessException missingVersion = assertThrows(HarnessException.class,
                () -> registry.enableGrayscale("eval-grader", 99, Set.of("tenant-a"), Set.of()));
        assertEquals(ErrorCode.NOT_FOUND, missingVersion.errorCode());
        assertEquals("eval-grader", missingVersion.detail("skillId").orElse(null));
        assertEquals(99, missingVersion.detail("version").orElse(null));
        HarnessException missingSkill = assertThrows(HarnessException.class,
                () -> registry.enableGrayscale("ghost", Set.of("tenant-a"), Set.of()));
        assertEquals(ErrorCode.NOT_FOUND, missingSkill.errorCode());
        assertEquals("skillId", validation(() -> registry.enableGrayscale(" ", Set.of("tenant-a"), Set.of()))
                .detail("field").orElse(null));
        assertTrue(registry.enableForAll("eval-grader").unrestricted());
    }

    private static HarnessException validation(org.junit.jupiter.api.function.Executable action) {
        return assertThrows(HarnessException.class, action);
    }
}
