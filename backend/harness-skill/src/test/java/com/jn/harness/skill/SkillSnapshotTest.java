package com.jn.harness.skill;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.skill.model.SkillAccessContext;
import com.jn.harness.skill.model.SkillAccessResolution;
import com.jn.harness.skill.model.SkillArtifact;
import com.jn.harness.skill.model.SkillPublishRequest;
import com.jn.harness.skill.registry.SkillRegistry;
import com.jn.harness.skill.service.SkillAccessService;
import com.jn.harness.skill.service.SkillInjectionService;
import com.jn.harness.skill.snapshot.ExecutionSkillStateRegistry;
import com.jn.harness.skill.snapshot.SkillSnapshot;
import com.jn.harness.skill.snapshot.SkillSnapshotManager;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 7（7.2）技能快照并发安全动态刷新测试：
 * 覆盖写时复制的原子快照替换、发布新版本后新执行使用新快照、
 * 进行中执行钉住原快照不出现混合版本、以及并发发布与读取期间快照始终一致。
 */
class SkillSnapshotTest {

    private static final String SKILL_ID = "report-outline";
    private static final String DOMAIN = "report-generation";
    private static final Instant NOW = Instant.parse("2026-03-10T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void managerStartsWithFirstGenerationAndRefreshReplacesSnapshotAtomically() {
        SkillRegistry registry = new SkillRegistry();
        registry.publish(SKILL_ID, "报告大纲规范", "定义报告章节大纲与摘要写法", DOMAIN, "v1 内容：报告章节结构");
        SkillSnapshotManager manager = new SkillSnapshotManager(registry, FIXED_CLOCK);

        SkillSnapshot first = manager.current();
        assertEquals(1L, manager.generation());
        assertEquals(1L, first.generation());
        assertEquals(NOW, first.capturedAt());
        assertEquals(1, first.size());
        assertEquals(1, first.latest(SKILL_ID).orElseThrow().version());
        assertEquals("v1 内容：报告章节结构", first.latest(SKILL_ID).orElseThrow().content());
        assertTrue(first.latest("ghost").isEmpty());
        assertTrue(first.findVersion(SKILL_ID, 0).isEmpty());
        assertTrue(first.findByRef(" ").isEmpty());

        SkillArtifact v2 = registry.publish(SKILL_ID, "报告大纲规范", "新版报告章节结构", DOMAIN,
                "v2 内容：新版章节结构");
        // 未刷新前当前快照保持不变，旧快照不可变
        assertEquals(1L, manager.generation());
        assertEquals(1, first.latest(SKILL_ID).orElseThrow().version());
        assertEquals(1, first.artifacts().size());

        SkillSnapshot second = manager.refresh();
        assertEquals(2L, manager.generation());
        assertEquals(second, manager.current());
        assertEquals(2L, second.generation());
        assertEquals(NOW, second.capturedAt());
        assertEquals(1, second.size(), "size 统计最新技能数，同一技能新版本不重复计数");
        assertEquals(2, second.latest(SKILL_ID).orElseThrow().version());
        assertEquals(v2, second.latest(SKILL_ID).orElseThrow());
        assertEquals(List.of(1, 2),
                second.versions(SKILL_ID).stream().map(SkillArtifact::version).toList());
        assertEquals(2, second.artifacts().size());
        assertEquals(2, second.findVersion(SKILL_ID, 2).orElseThrow().version());
        assertEquals(1, second.findVersion(SKILL_ID, 1).orElseThrow().version());
        assertTrue(second.findByRef(registry.findVersion(SKILL_ID, 1).orElseThrow().refId()).isPresent());

        // 旧快照不因新快照生成而改变
        assertEquals(1L, first.generation());
        assertEquals(1, first.latest(SKILL_ID).orElseThrow().version());
        assertTrue(first.findVersion(SKILL_ID, 2).isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> first.artifacts().add(v2));
        assertThrows(UnsupportedOperationException.class, () -> second.latestSkills().clear());
    }

    @Test
    void inFlightExecutionKeepsPinnedSnapshotWhileNewExecutionSeesRefreshedSnapshot() {
        SkillRegistry registry = new SkillRegistry();
        registry.publish(SKILL_ID, "报告大纲规范", "定义报告章节大纲与摘要写法", DOMAIN, "v1 内容：报告章节结构");
        SkillSnapshotManager manager = new SkillSnapshotManager(registry, FIXED_CLOCK);
        ExecutionSkillStateRegistry executionStates = new ExecutionSkillStateRegistry();
        SkillAccessService access = new SkillAccessService(manager, executionStates);
        SkillInjectionService injection = new SkillInjectionService(access, 1600, FIXED_CLOCK);
        SkillAccessContext context = SkillAccessContext.of("tenant-a", "report-agent", Set.of(DOMAIN), Set.of());

        SkillSnapshot pinned = executionStates.bind("exec-1", manager.current());
        assertEquals(1L, pinned.generation());
        registry.publish(SKILL_ID, "报告大纲规范", "新版报告章节结构", DOMAIN, "v2 内容：新版章节结构");
        SkillSnapshot refreshed = manager.refresh();
        assertEquals(2L, refreshed.generation());
        assertEquals("v2 内容：新版章节结构", refreshed.latest(SKILL_ID).orElseThrow().content());
        // 同一执行重复绑定保留首次绑定的快照
        assertEquals(pinned, executionStates.bind("exec-1", refreshed));

        SkillAccessResolution pinnedResolution = access.resolve(context, "exec-1");
        assertEquals(1L, pinnedResolution.snapshotGeneration());
        assertEquals(1, pinnedResolution.skills().get(0).version());
        assertEquals("v1 内容：报告章节结构", access.readSkill(context, SKILL_ID, null, "exec-1").content());
        assertEquals("v1 内容：报告章节结构", injection.compose(context, "exec-1").skills().get(0).content());
        assertTrue(injection.compose(context, "exec-1").fragment().contains("[report-outline@v1]"));
        assertFalse(injection.compose(context, "exec-1").fragment().contains("@v2"));

        SkillAccessResolution freshResolution = access.resolve(context, "exec-2");
        assertEquals(2L, freshResolution.snapshotGeneration());
        assertEquals(2, freshResolution.skills().get(0).version());
        assertEquals("v2 内容：新版章节结构", access.readSkill(context, SKILL_ID, null, "exec-2").content());
        assertTrue(injection.compose(context, "exec-2").fragment().contains("[report-outline@v2]"));

        // 未传执行标识时读取当前快照
        assertEquals(2L, access.resolve(context).snapshotGeneration());
        assertEquals(2L, access.snapshotFor("exec-2").generation());
        assertEquals(1L, access.snapshotFor("exec-1").generation());

        assertEquals(1, executionStates.activeCount());
        assertTrue(executionStates.release("exec-1"));
        assertFalse(executionStates.release("exec-1"));
        assertEquals(0, executionStates.activeCount());
        // 释放后回落当前最新快照
        assertEquals(2L, access.snapshotFor("exec-1").generation());
        assertEquals(2, access.resolve(context, "exec-1").skills().get(0).version());

        // 参数校验
        HarnessException blankExec = assertThrows(HarnessException.class, () -> executionStates.bind(" ", pinned));
        assertEquals(ErrorCode.VALIDATION_ERROR, blankExec.errorCode());
        assertEquals("executionId", blankExec.detail("field").orElse(null));
        HarnessException nullSnapshot = assertThrows(HarnessException.class,
                () -> executionStates.bind("exec-x", null));
        assertEquals("snapshot", nullSnapshot.detail("field").orElse(null));
        assertTrue(executionStates.snapshotFor(null).isEmpty());
        assertFalse(executionStates.release(" "));
    }

    @Test
    void concurrentRefreshNeverMixesVersionsAcrossSkills() throws Exception {
        SkillRegistry registry = new SkillRegistry();
        registry.publish("link-a", "关联技能A", "联动发布 A", DOMAIN, "a v1");
        registry.publish("link-b", "关联技能B", "联动发布 B", DOMAIN, "b v1");
        SkillSnapshotManager manager = new SkillSnapshotManager(registry, FIXED_CLOCK);

        int targetVersion = 40;
        AtomicBoolean running = new AtomicBoolean(true);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch started = new CountDownLatch(4);
        List<Future<?>> futures = new ArrayList<>();
        for (int r = 0; r < 4; r++) {
            futures.add(pool.submit(() -> {
                started.countDown();
                long checks = 0;
                try {
                    while (running.get() || checks < 100) {
                        SkillSnapshot snapshot = manager.current();
                        int va = snapshot.latest("link-a").map(SkillArtifact::version).orElse(0);
                        int vb = snapshot.latest("link-b").map(SkillArtifact::version).orElse(0);
                        if (va != vb) {
                            throw new AssertionError("快照出现混合版本: link-a=v" + va + ", link-b=v" + vb);
                        }
                        if (snapshot.generation() != va) {
                            throw new AssertionError("快照代次与版本不一致: generation="
                                    + snapshot.generation() + ", version=" + va);
                        }
                        if (snapshot.artifacts().size() != 2 * va) {
                            throw new AssertionError("快照版本总数不一致: artifacts="
                                    + snapshot.artifacts().size() + ", version=" + va);
                        }
                        checks++;
                    }
                } catch (Throwable t) {
                    failures.add(t);
                }
            }));
        }
        assertTrue(started.await(5, TimeUnit.SECONDS));

        for (int version = 2; version <= targetVersion; version++) {
            registry.publish(SkillPublishRequest.builder()
                    .skillId("link-a").name("关联技能A").description("联动发布 A").domain(DOMAIN)
                    .version(version).content("a v" + version).build());
            registry.publish(SkillPublishRequest.builder()
                    .skillId("link-b").name("关联技能B").description("联动发布 B").domain(DOMAIN)
                    .version(version).content("b v" + version).build());
            SkillSnapshot snapshot = manager.refresh();
            assertEquals(version, snapshot.generation());
            assertEquals(version, snapshot.latest("link-a").orElseThrow().version());
            assertEquals(version, snapshot.latest("link-b").orElseThrow().version());
            assertEquals("a v" + version, snapshot.latest("link-a").orElseThrow().content());
            assertEquals("b v" + version, snapshot.latest("link-b").orElseThrow().content());
        }
        running.set(false);
        for (Future<?> future : futures) {
            future.get(10, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        if (!failures.isEmpty()) {
            AssertionError error = new AssertionError("并发读取快照失败: " + failures.size());
            failures.forEach(error::addSuppressed);
            throw error;
        }
        SkillSnapshot finalSnapshot = manager.current();
        assertEquals(targetVersion, finalSnapshot.generation());
        assertEquals(targetVersion, finalSnapshot.latest("link-a").orElseThrow().version());
        assertEquals(targetVersion, finalSnapshot.latest("link-b").orElseThrow().version());
    }
}
