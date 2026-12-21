package com.jn.harness.skill.snapshot;

import com.jn.harness.skill.model.SkillArtifact;
import com.jn.harness.skill.model.SkillRollout;
import com.jn.harness.skill.registry.SkillRegistry;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 技能快照管理器：以写时复制方式构建不可变快照并整体原子替换引用，
 * 刷新过程串行化且代次单调递增，保证并发读取始终看到完整一致的技能集合。
 */
public class SkillSnapshotManager {

    private final SkillRegistry registry;
    private final Clock clock;
    private final AtomicReference<SkillSnapshot> current = new AtomicReference<>(SkillSnapshot.empty());

    public SkillSnapshotManager(SkillRegistry registry) {
        this(registry, Clock.systemUTC());
    }

    public SkillSnapshotManager(SkillRegistry registry, Clock clock) {
        if (registry == null) {
            throw new IllegalArgumentException("技能快照管理器缺少技能注册表");
        }
        this.registry = registry;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        refresh();
    }

    public SkillSnapshot current() {
        return current.get();
    }

    public long generation() {
        return current.get().generation();
    }

    public SkillRegistry registry() {
        return registry;
    }

    /** 从注册表加载一致视图并原子替换为新代次快照，返回新快照。 */
    public synchronized SkillSnapshot refresh() {
        SkillSnapshot previous = current.get();
        List<SkillArtifact> artifacts;
        Map<String, SkillRollout> rollouts;
        // 在注册表锁内一次性拷贝技能与灰度数据，避免并发发布期间出现新旧版本混杂
        synchronized (registry) {
            artifacts = registry.all();
            rollouts = registry.rollouts();
        }
        SkillSnapshot next = new SkillSnapshot(previous.generation() + 1, Instant.now(clock), artifacts, rollouts);
        current.set(next);
        return next;
    }
}
