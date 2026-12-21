package com.jn.harness.skill.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.skill.model.SkillAccessContext;
import com.jn.harness.skill.model.SkillAccessDenial;
import com.jn.harness.skill.model.SkillAccessResolution;
import com.jn.harness.skill.model.SkillArtifact;
import com.jn.harness.skill.model.SkillRollout;
import com.jn.harness.skill.snapshot.ExecutionSkillStateRegistry;
import com.jn.harness.skill.snapshot.SkillSnapshot;
import com.jn.harness.skill.snapshot.SkillSnapshotManager;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 技能访问服务：基于执行期钉住的技能快照实施三级访问拦截
 * （显式指定优先于业务域匹配，业务域匹配优先于权限校验），
 * 并提供按原子引用/最新版本读取技能完整内容与按关键词检索可见技能。
 */
public class SkillAccessService {

    private final SkillSnapshotManager snapshotManager;
    private final ExecutionSkillStateRegistry executionStates;

    public SkillAccessService(SkillSnapshotManager snapshotManager, ExecutionSkillStateRegistry executionStates) {
        if (snapshotManager == null || executionStates == null) {
            throw new IllegalArgumentException("技能访问服务缺少快照管理器或执行状态注册表");
        }
        this.snapshotManager = snapshotManager;
        this.executionStates = executionStates;
    }

    public SkillSnapshotManager snapshotManager() {
        return snapshotManager;
    }

    public ExecutionSkillStateRegistry executionStates() {
        return executionStates;
    }

    /** 优先返回执行绑定的快照，未绑定时返回当前最新快照。 */
    public SkillSnapshot snapshotFor(String executionId) {
        if (executionId != null && !executionId.isBlank()) {
            Optional<SkillSnapshot> pinned = executionStates.snapshotFor(executionId);
            if (pinned.isPresent()) {
                return pinned.get();
            }
        }
        return snapshotManager.current();
    }

    public SkillAccessResolution resolve(SkillAccessContext context) {
        return resolve(context, null);
    }

    /**
     * 解析当前执行可见技能：
     * 候选集合在显式模式下仅取显式指定的技能，否则按 Agent 允许业务域匹配；
     * 候选依次经过业务域门、灰度门与权限门，未通过者记录拦截原因且不对外暴露。
     */
    public SkillAccessResolution resolve(SkillAccessContext context, String executionId) {
        if (context == null) {
            throw validation("context", "技能访问上下文不能为空");
        }
        SkillSnapshot snapshot = snapshotFor(executionId);
        boolean explicit = !context.explicitSkillIds().isEmpty();
        String mode = explicit ? SkillAccessResolution.MODE_EXPLICIT : SkillAccessResolution.MODE_DOMAIN;

        List<SkillArtifact> candidates = new ArrayList<>();
        if (explicit) {
            for (String skillId : context.explicitSkillIds()) {
                snapshot.latest(skillId).ifPresent(candidates::add);
            }
        } else {
            for (SkillArtifact artifact : snapshot.latestSkills()) {
                if (context.allowedDomains().contains(artifact.domain())) {
                    candidates.add(artifact);
                }
            }
        }

        List<SkillArtifact> allowed = new ArrayList<>();
        List<SkillAccessDenial> denied = new ArrayList<>();
        for (SkillArtifact artifact : candidates) {
            if (!context.allowedDomains().contains(artifact.domain())) {
                denied.add(new SkillAccessDenial(artifact.skillId(), artifact.domain(),
                        SkillAccessDenial.REASON_CROSS_DOMAIN, Set.of()));
                continue;
            }
            SkillRollout rollout = snapshot.rolloutOf(artifact.skillId(), artifact.version());
            if (!rollout.matches(context.tenantId(), artifact.domain())) {
                denied.add(new SkillAccessDenial(artifact.skillId(), artifact.domain(),
                        SkillAccessDenial.REASON_NOT_IN_GRAYSCALE, Set.of()));
                continue;
            }
            Set<String> missing = context.missingPermissions(artifact);
            if (!missing.isEmpty()) {
                denied.add(new SkillAccessDenial(artifact.skillId(), artifact.domain(),
                        SkillAccessDenial.REASON_PERMISSION_DENIED, missing));
                continue;
            }
            allowed.add(artifact);
        }
        return new SkillAccessResolution(context.tenantId(), context.agentId(), mode, allowed, denied,
                snapshot.generation());
    }

    public SkillArtifact readSkill(SkillAccessContext context, String skillId) {
        return readSkill(context, skillId, null, null);
    }

    public SkillArtifact readSkill(SkillAccessContext context, String skillId, String ref) {
        return readSkill(context, skillId, ref, null);
    }

    /**
     * 读取技能完整内容：提供原子引用时按引用精确装载对应历史版本，否则装载快照中的最新版本。
     * 跨域、不在显式范围或未命中灰度范围的技能对外表现为不存在（NOT_FOUND），
     * 权限不足时返回 FORBIDDEN 并附缺失权限明细。
     */
    public SkillArtifact readSkill(SkillAccessContext context, String skillId, String ref, String executionId) {
        if (context == null) {
            throw validation("context", "技能访问上下文不能为空");
        }
        if (skillId == null || skillId.isBlank()) {
            throw validation("skillId", "读取技能缺少技能标识");
        }
        String normalizedSkillId = skillId.trim();
        if (!context.explicitSkillIds().isEmpty() && !context.explicitSkillIds().contains(normalizedSkillId)) {
            throw notFound(normalizedSkillId);
        }
        SkillSnapshot snapshot = snapshotFor(executionId);
        SkillArtifact artifact;
        if (ref != null && !ref.isBlank()) {
            String normalizedRef = ref.trim();
            artifact = snapshot.findByRef(normalizedRef).orElseThrow(() -> refNotFound(normalizedSkillId, normalizedRef));
            if (!artifact.skillId().equals(normalizedSkillId)) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("field", "ref");
                details.put("skillId", normalizedSkillId);
                details.put("refId", normalizedRef);
                throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                        "技能原子引用与技能标识不匹配: " + normalizedSkillId, details);
            }
        } else {
            artifact = snapshot.latest(normalizedSkillId).orElseThrow(() -> notFound(normalizedSkillId));
        }
        if (!context.allowedDomains().contains(artifact.domain())) {
            // 跨域技能对外表现为不存在，避免暴露其他业务域技能存在性
            throw notFound(normalizedSkillId);
        }
        SkillRollout rollout = snapshot.rolloutOf(artifact.skillId(), artifact.version());
        if (!rollout.matches(context.tenantId(), artifact.domain())) {
            throw notFound(normalizedSkillId);
        }
        Set<String> missing = context.missingPermissions(artifact);
        if (!missing.isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("field", "skillId");
            details.put("skillId", normalizedSkillId);
            details.put("requiredPermissions", List.copyOf(artifact.requiredPermissions()));
            details.put("missingPermissions", List.copyOf(missing));
            if (context.agentId() != null) {
                details.put("agentId", context.agentId());
            }
            throw new HarnessException(ErrorCode.FORBIDDEN,
                    "权限不足，无法读取技能: " + normalizedSkillId + "，缺少权限: " + missing, details);
        }
        return artifact;
    }

    public List<SkillArtifact> searchSkills(SkillAccessContext context, String keyword) {
        return searchSkills(context, keyword, null, null);
    }

    public List<SkillArtifact> searchSkills(SkillAccessContext context, String keyword, String domain) {
        return searchSkills(context, keyword, domain, null);
    }

    /** 按关键词检索当前执行可见技能：关键词按空白分词后需全部命中技能元数据或内容。 */
    public List<SkillArtifact> searchSkills(SkillAccessContext context, String keyword, String domain,
                                            String executionId) {
        if (keyword == null || keyword.isBlank()) {
            throw validation("keyword", "检索技能缺少关键词");
        }
        List<String> terms = terms(keyword);
        if (terms.isEmpty()) {
            throw validation("keyword", "检索技能缺少关键词");
        }
        String normalizedDomain = domain == null || domain.isBlank() ? null : domain.trim();
        SkillAccessResolution resolution = resolve(context, executionId);
        List<SkillArtifact> hits = new ArrayList<>();
        for (SkillArtifact artifact : resolution.skills()) {
            if (normalizedDomain != null && !artifact.domain().equalsIgnoreCase(normalizedDomain)) {
                continue;
            }
            if (!matchesAll(artifact, terms)) {
                continue;
            }
            hits.add(artifact);
        }
        return List.copyOf(hits);
    }

    private static List<String> terms(String keyword) {
        List<String> list = new ArrayList<>();
        for (String part : keyword.trim().toLowerCase(Locale.ROOT).split("\\s+")) {
            if (!part.isBlank()) {
                list.add(part);
            }
        }
        return list;
    }

    private static boolean matchesAll(SkillArtifact artifact, List<String> terms) {
        String haystack = (artifact.skillId() + " " + artifact.name() + " " + artifact.description() + " "
                + artifact.domain() + " " + artifact.content()).toLowerCase(Locale.ROOT);
        for (String term : terms) {
            if (!haystack.contains(term)) {
                return false;
            }
        }
        return true;
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }

    private static HarnessException notFound(String skillId) {
        return new HarnessException(ErrorCode.NOT_FOUND, "技能不存在或当前不可见: " + skillId,
                Map.<String, Object>of("skillId", skillId));
    }

    private static HarnessException refNotFound(String skillId, String ref) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("skillId", skillId);
        details.put("refId", ref);
        return new HarnessException(ErrorCode.NOT_FOUND, "技能原子引用不存在: " + ref, details);
    }
}
