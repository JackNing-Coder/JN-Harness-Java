package com.jn.harness.skill.service;

import com.jn.harness.skill.model.SkillArtifact;
import com.jn.harness.skill.model.SkillMarketplaceEntry;
import com.jn.harness.skill.model.SkillMarketplaceQuery;
import com.jn.harness.skill.model.SkillRollout;
import com.jn.harness.skill.registry.SkillRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * 技能市场服务：提供已发布技能的可检索目录、按业务域筛选与按租户/业务域灰度启用的
 * 可见性判定；未命中灰度范围的租户看不到也无法使用对应技能。
 */
public class SkillMarketplaceService {

    private final SkillRegistry registry;

    public SkillMarketplaceService(SkillRegistry registry) {
        if (registry == null) {
            throw new IllegalArgumentException("技能市场服务缺少技能注册表");
        }
        this.registry = registry;
    }

    public SkillRegistry registry() {
        return registry;
    }

    /** 按关键词、业务域与调用租户检索技能市场；携带租户时仅返回灰度范围命中的技能。 */
    public List<SkillMarketplaceEntry> search(SkillMarketplaceQuery query) {
        SkillMarketplaceQuery q = query == null ? SkillMarketplaceQuery.empty() : query;
        List<String> terms = terms(q.keyword());
        List<SkillMarketplaceEntry> entries = new ArrayList<>();
        for (SkillArtifact artifact : registry.listLatest()) {
            if (q.domain() != null && !artifact.domain().equalsIgnoreCase(q.domain())) {
                continue;
            }
            if (!matchesKeyword(artifact, terms)) {
                continue;
            }
            SkillRollout rollout = registry.rolloutOf(artifact.skillId(), artifact.version());
            if (q.tenantId() != null && !rollout.matches(q.tenantId(), artifact.domain())) {
                continue;
            }
            entries.add(toEntry(artifact, rollout, q.tenantId()));
        }
        return List.copyOf(entries);
    }

    /** 按技能标识查询市场条目；携带租户时不在灰度范围内返回空。 */
    public Optional<SkillMarketplaceEntry> find(String skillId, String tenantId) {
        if (skillId == null || skillId.isBlank()) {
            return Optional.empty();
        }
        Optional<SkillArtifact> latest = registry.latest(skillId.trim());
        if (latest.isEmpty()) {
            return Optional.empty();
        }
        SkillArtifact artifact = latest.get();
        SkillRollout rollout = registry.rolloutOf(artifact.skillId(), artifact.version());
        String tenant = tenantId == null || tenantId.isBlank() ? null : tenantId.trim();
        if (tenant != null && !rollout.matches(tenant, artifact.domain())) {
            return Optional.empty();
        }
        return Optional.of(toEntry(artifact, rollout, tenant));
    }

    public SkillRollout enableGrayscale(String skillId, int version, Set<String> tenantIds, Set<String> domains) {
        return registry.enableGrayscale(skillId, version, tenantIds, domains);
    }

    public SkillRollout enableGrayscale(String skillId, Set<String> tenantIds, Set<String> domains) {
        return registry.enableGrayscale(skillId, tenantIds, domains);
    }

    public SkillRollout enableForAll(String skillId, int version) {
        return registry.enableForAll(skillId, version);
    }

    public SkillRollout enableForAll(String skillId) {
        return registry.enableForAll(skillId);
    }

    private static SkillMarketplaceEntry toEntry(SkillArtifact artifact, SkillRollout rollout, String tenantId) {
        boolean enabled = tenantId == null
                ? rollout.unrestricted()
                : rollout.matches(tenantId, artifact.domain());
        String status = rollout.unrestricted()
                ? SkillMarketplaceEntry.STATUS_FULL : SkillMarketplaceEntry.STATUS_GRAYSCALE;
        return new SkillMarketplaceEntry(
                artifact.skillId(), artifact.name(), artifact.description(), artifact.domain(),
                artifact.version(), artifact.refId(), artifact.contentHash(), artifact.requiredPermissions(),
                enabled, status, rollout.tenantIds(), rollout.domains(), artifact.publishedAt());
    }

    private static List<String> terms(String keyword) {
        List<String> list = new ArrayList<>();
        if (keyword == null || keyword.isBlank()) {
            return list;
        }
        for (String part : keyword.trim().toLowerCase(Locale.ROOT).split("\\s+")) {
            if (!part.isBlank()) {
                list.add(part);
            }
        }
        return list;
    }

    private static boolean matchesKeyword(SkillArtifact artifact, List<String> terms) {
        if (terms.isEmpty()) {
            return true;
        }
        String haystack = (artifact.skillId() + " " + artifact.name() + " " + artifact.description() + " "
                + artifact.domain() + " " + artifact.content()).toLowerCase(Locale.ROOT);
        for (String term : terms) {
            if (!haystack.contains(term)) {
                return false;
            }
        }
        return true;
    }
}
