package com.jn.harness.skill.registry;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.skill.model.SkillArtifact;
import com.jn.harness.skill.model.SkillPublishRequest;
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
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 技能注册表：按 skillId 与版本号维护不可变原子引用，发布后同一版本禁止覆盖，
 * 历史版本永久可按原子引用装载；同时维护按 skillId@version 维度的灰度启用范围。
 */
public class SkillRegistry {

    private final Map<String, NavigableMap<Integer, SkillArtifact>> skills = new ConcurrentHashMap<>();
    private final Map<String, SkillArtifact> byRef = new ConcurrentHashMap<>();
    private final Map<String, SkillRollout> rollouts = new ConcurrentHashMap<>();

    /** 发布技能：未指定版本时自动分配下一版本；显式版本已存在时抛出 CONFLICT。 */
    public synchronized SkillArtifact publish(SkillPublishRequest request) {
        if (request == null) {
            throw validation("request", "技能发布请求不能为空");
        }
        String skillId = request.skillId();
        NavigableMap<Integer, SkillArtifact> versions = skills.get(skillId);
        int targetVersion = request.version() > 0 ? request.version() : nextVersion(versions);
        if (versions != null && versions.containsKey(targetVersion)) {
            throw new HarnessException(ErrorCode.CONFLICT,
                    "技能版本已存在，禁止覆盖发布: " + skillId + "@v" + targetVersion,
                    details("skillId", skillId, "version", targetVersion));
        }
        SkillArtifact artifact = SkillArtifact.create(request.skillId(), request.name(), request.description(),
                request.domain(), targetVersion, request.content(), request.requiredPermissions(), Instant.now());
        skills.computeIfAbsent(skillId, key -> new TreeMap<>()).put(targetVersion, artifact);
        byRef.put(artifact.refId(), artifact);
        return artifact;
    }

    /** 便捷发布：自动分配版本，权限要求为空。 */
    public SkillArtifact publish(String skillId, String name, String description, String domain, String content) {
        return publish(skillId, name, description, domain, content, Set.of());
    }

    /** 便捷发布：自动分配版本并指定权限要求。 */
    public SkillArtifact publish(String skillId, String name, String description, String domain, String content,
                                 Set<String> requiredPermissions) {
        return publish(SkillPublishRequest.builder()
                .skillId(skillId).name(name).description(description).domain(domain)
                .content(content).requiredPermissions(requiredPermissions).build());
    }

    public Optional<SkillArtifact> findByRef(String refId) {
        if (refId == null || refId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(byRef.get(refId.trim()));
    }

    public Optional<SkillArtifact> findVersion(String skillId, int version) {
        if (skillId == null || skillId.isBlank() || version < 1) {
            return Optional.empty();
        }
        NavigableMap<Integer, SkillArtifact> versions = skills.get(skillId.trim());
        return versions == null ? Optional.empty() : Optional.ofNullable(versions.get(version));
    }

    public Optional<SkillArtifact> latest(String skillId) {
        if (skillId == null || skillId.isBlank()) {
            return Optional.empty();
        }
        NavigableMap<Integer, SkillArtifact> versions = skills.get(skillId.trim());
        if (versions == null || versions.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(versions.lastEntry().getValue());
    }

    /** 返回指定技能的最新版本号，技能未发布时返回 0。 */
    public int latestVersion(String skillId) {
        return latest(skillId).map(SkillArtifact::version).orElse(0);
    }

    /** 返回指定技能的全部历史版本（按版本号升序）。 */
    public List<SkillArtifact> versions(String skillId) {
        if (skillId == null || skillId.isBlank()) {
            return List.of();
        }
        NavigableMap<Integer, SkillArtifact> versions = skills.get(skillId.trim());
        return versions == null ? List.of() : List.copyOf(versions.values());
    }

    /** 返回全部技能的全部版本（按 skillId、版本号升序），用于构建一致性快照。 */
    public synchronized List<SkillArtifact> all() {
        List<SkillArtifact> list = new ArrayList<>();
        skills.forEach((skillId, versions) -> list.addAll(versions.values()));
        list.sort(Comparator.comparing(SkillArtifact::skillId).thenComparingInt(SkillArtifact::version));
        return Collections.unmodifiableList(list);
    }

    /** 返回每个技能的最新版本（按 skillId 升序），用于技能市场与快照构建。 */
    public synchronized List<SkillArtifact> listLatest() {
        List<SkillArtifact> list = new ArrayList<>();
        skills.forEach((skillId, versions) -> {
            if (!versions.isEmpty()) {
                list.add(versions.lastEntry().getValue());
            }
        });
        list.sort(Comparator.comparing(SkillArtifact::skillId));
        return Collections.unmodifiableList(list);
    }

    /** 返回灰度启用范围拷贝（key 为 skillId@version），用于构建一致性快照。 */
    public synchronized Map<String, SkillRollout> rollouts() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(rollouts));
    }

    public int skillCount() {
        return skills.size();
    }

    public synchronized int artifactCount() {
        int count = 0;
        for (NavigableMap<Integer, SkillArtifact> versions : skills.values()) {
            count += versions.size();
        }
        return count;
    }

    /** 将指定版本技能灰度启用至给定租户集合与业务域集合（至少配置其一）。 */
    public synchronized SkillRollout enableGrayscale(String skillId, int version,
                                                     Set<String> tenantIds, Set<String> domains) {
        requireVersion(skillId, version);
        SkillRollout rollout = SkillRollout.of(tenantIds, domains);
        if (rollout.unrestricted()) {
            throw validation("tenantIds", "灰度启用至少需要配置租户集合或业务域集合之一");
        }
        rollouts.put(rolloutKey(skillId.trim(), version), rollout);
        return rollout;
    }

    /** 将指定技能的最新版本灰度启用至给定租户集合与业务域集合。 */
    public synchronized SkillRollout enableGrayscale(String skillId, Set<String> tenantIds, Set<String> domains) {
        SkillArtifact latest = requireLatest(skillId);
        return enableGrayscale(skillId, latest.version(), tenantIds, domains);
    }

    /** 取消灰度限制，将指定版本技能全量启用。 */
    public synchronized SkillRollout enableForAll(String skillId, int version) {
        requireVersion(skillId, version);
        rollouts.remove(rolloutKey(skillId.trim(), version));
        return SkillRollout.ALL;
    }

    /** 取消灰度限制，将指定技能最新版本全量启用。 */
    public synchronized SkillRollout enableForAll(String skillId) {
        SkillArtifact latest = requireLatest(skillId);
        return enableForAll(skillId, latest.version());
    }

    public SkillRollout rolloutOf(String skillId, int version) {
        if (skillId == null || skillId.isBlank() || version < 1) {
            return SkillRollout.ALL;
        }
        return rollouts.getOrDefault(rolloutKey(skillId.trim(), version), SkillRollout.ALL);
    }

    private SkillArtifact requireVersion(String skillId, int version) {
        return findVersion(skillId, version).orElseThrow(() -> new HarnessException(ErrorCode.NOT_FOUND,
                "技能版本不存在: " + skillId + "@v" + version, details("skillId", String.valueOf(skillId), "version", version)));
    }

    private SkillArtifact requireLatest(String skillId) {
        if (skillId == null || skillId.isBlank()) {
            throw validation("skillId", "技能标识不能为空");
        }
        return latest(skillId.trim()).orElseThrow(() -> new HarnessException(ErrorCode.NOT_FOUND,
                "技能不存在: " + skillId, details("skillId", skillId.trim(), "version", null)));
    }

    private static int nextVersion(NavigableMap<Integer, SkillArtifact> versions) {
        return versions == null || versions.isEmpty() ? 1 : versions.lastKey() + 1;
    }

    private static String rolloutKey(String skillId, int version) {
        return skillId + "@v" + version;
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }

    private static Map<String, Object> details(String key1, Object value1, String key2, Object value2) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (value1 != null) {
            map.put(key1, value1);
        }
        if (value2 != null) {
            map.put(key2, value2);
        }
        return Collections.unmodifiableMap(map);
    }
}
