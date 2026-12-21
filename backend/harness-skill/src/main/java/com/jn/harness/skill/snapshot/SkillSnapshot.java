package com.jn.harness.skill.snapshot;

import com.jn.harness.skill.model.SkillArtifact;
import com.jn.harness.skill.model.SkillRollout;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;

/**
 * 不可变技能快照：持有某一代次的全部技能版本、原子引用索引与灰度范围。
 * 快照创建后不再变更，通过整体引用替换实现并发安全的动态刷新。
 */
public final class SkillSnapshot {

    private final long generation;
    private final Instant capturedAt;
    private final List<SkillArtifact> allArtifacts;
    private final List<SkillArtifact> latestSkills;
    private final Map<String, NavigableMap<Integer, SkillArtifact>> versionsBySkill;
    private final Map<String, SkillArtifact> byRef;
    private final Map<String, SkillRollout> rollouts;

    public SkillSnapshot(long generation, Instant capturedAt, List<SkillArtifact> artifacts,
                         Map<String, SkillRollout> rollouts) {
        this.generation = Math.max(0L, generation);
        this.capturedAt = capturedAt == null ? Instant.now() : capturedAt;
        List<SkillArtifact> sorted = new ArrayList<>(artifacts == null ? List.of() : artifacts);
        sorted.removeIf(java.util.Objects::isNull);
        sorted.sort(Comparator.comparing(SkillArtifact::skillId).thenComparingInt(SkillArtifact::version));
        this.allArtifacts = List.copyOf(sorted);

        Map<String, NavigableMap<Integer, SkillArtifact>> versions = new LinkedHashMap<>();
        Map<String, SkillArtifact> refs = new LinkedHashMap<>();
        for (SkillArtifact artifact : sorted) {
            versions.computeIfAbsent(artifact.skillId(), key -> new TreeMap<>())
                    .put(artifact.version(), artifact);
            refs.put(artifact.refId(), artifact);
        }
        List<SkillArtifact> latestList = new ArrayList<>();
        Map<String, NavigableMap<Integer, SkillArtifact>> versionView = new LinkedHashMap<>();
        for (Map.Entry<String, NavigableMap<Integer, SkillArtifact>> entry : versions.entrySet()) {
            versionView.put(entry.getKey(), Collections.unmodifiableNavigableMap(entry.getValue()));
            latestList.add(entry.getValue().lastEntry().getValue());
        }
        this.versionsBySkill = Collections.unmodifiableMap(versionView);
        this.latestSkills = List.copyOf(latestList);
        this.byRef = Collections.unmodifiableMap(refs);

        Map<String, SkillRollout> rolloutCopy = new LinkedHashMap<>();
        if (rollouts != null) {
            rollouts.forEach((key, value) -> {
                if (key != null && value != null) {
                    rolloutCopy.put(key, value);
                }
            });
        }
        this.rollouts = Collections.unmodifiableMap(rolloutCopy);
    }

    public static SkillSnapshot empty() {
        return new SkillSnapshot(0L, Instant.now(), List.of(), Map.of());
    }

    public long generation() {
        return generation;
    }

    public Instant capturedAt() {
        return capturedAt;
    }

    /** 全部技能的全部版本（按 skillId、版本号升序）。 */
    public List<SkillArtifact> artifacts() {
        return allArtifacts;
    }

    /** 每个技能的最新版本（按 skillId 升序）。 */
    public List<SkillArtifact> latestSkills() {
        return latestSkills;
    }

    public int size() {
        return latestSkills.size();
    }

    public Optional<SkillArtifact> findVersion(String skillId, int version) {
        if (skillId == null || skillId.isBlank() || version < 1) {
            return Optional.empty();
        }
        NavigableMap<Integer, SkillArtifact> versions = versionsBySkill.get(skillId.trim());
        return versions == null ? Optional.empty() : Optional.ofNullable(versions.get(version));
    }

    public Optional<SkillArtifact> latest(String skillId) {
        if (skillId == null || skillId.isBlank()) {
            return Optional.empty();
        }
        NavigableMap<Integer, SkillArtifact> versions = versionsBySkill.get(skillId.trim());
        if (versions == null || versions.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(versions.lastEntry().getValue());
    }

    public List<SkillArtifact> versions(String skillId) {
        if (skillId == null || skillId.isBlank()) {
            return List.of();
        }
        NavigableMap<Integer, SkillArtifact> versions = versionsBySkill.get(skillId.trim());
        return versions == null ? List.of() : List.copyOf(versions.values());
    }

    public Optional<SkillArtifact> findByRef(String refId) {
        if (refId == null || refId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(byRef.get(refId.trim()));
    }

    public SkillRollout rolloutOf(String skillId, int version) {
        if (skillId == null || skillId.isBlank() || version < 1) {
            return SkillRollout.ALL;
        }
        return rollouts.getOrDefault(skillId.trim() + "@v" + version, SkillRollout.ALL);
    }

    public Map<String, SkillRollout> rollouts() {
        return rollouts;
    }
}
