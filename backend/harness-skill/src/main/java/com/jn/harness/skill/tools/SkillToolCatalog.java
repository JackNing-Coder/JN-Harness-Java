package com.jn.harness.skill.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.skill.model.SkillAccessContext;
import com.jn.harness.skill.model.SkillArtifact;
import com.jn.harness.skill.service.SkillAccessService;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 技能工具目录：暴露 read_skill（按标识或原子引用读取技能完整内容）与
 * search_skill（按关键词检索当前执行可见技能）两个只读工具，所有访问均经三级拦截判定。
 */
public class SkillToolCatalog {

    public static final String TOOL_READ_SKILL = "read_skill";
    public static final String TOOL_SEARCH_SKILL = "search_skill";

    private final SkillAccessService accessService;
    private final Map<String, SkillToolDefinition> definitions = new LinkedHashMap<>();

    public SkillToolCatalog(SkillAccessService accessService) {
        if (accessService == null) {
            throw new IllegalArgumentException("技能工具目录缺少技能访问服务");
        }
        this.accessService = accessService;
        register(readSkillDefinition());
        register(searchSkillDefinition());
    }

    public List<SkillToolDefinition> definitions() {
        return List.copyOf(definitions.values());
    }

    public Optional<SkillToolDefinition> find(String toolId) {
        if (toolId == null || toolId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(definitions.get(toolId.trim()));
    }

    public SkillAccessService accessService() {
        return accessService;
    }

    /** 执行技能工具：未注册工具返回 TOOL_NOT_REGISTERED，参数与访问校验错误统一抛出结构化异常。 */
    public Object execute(String toolId, Map<String, Object> arguments, SkillToolCall call) {
        if (toolId == null || toolId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "技能工具标识不能为空",
                    Map.<String, Object>of("field", "toolId"));
        }
        if (call == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "技能工具调用缺少调用上下文",
                    Map.<String, Object>of("field", "call"));
        }
        SkillToolDefinition definition = definitions.get(toolId.trim());
        if (definition == null) {
            throw new HarnessException(ErrorCode.TOOL_NOT_REGISTERED, "技能工具未注册: " + toolId,
                    Map.<String, Object>of("toolId", toolId));
        }
        Map<String, Object> safeArgs = arguments == null ? Map.of() : arguments;
        return definition.handler().execute(safeArgs, call);
    }

    protected void register(SkillToolDefinition definition) {
        definitions.put(definition.toolId(), definition);
    }

    // ------------------------------------------------------------------ 工具定义

    private SkillToolDefinition readSkillDefinition() {
        Map<String, Object> properties = properties(
                "skillId", prop("string", "技能标识"),
                "ref", prop("string", "可选技能原子引用（skill://<domain>/<skillId>@v<version>#<hash>），提供时按引用精确装载对应版本"));
        return new SkillToolDefinition(
                TOOL_READ_SKILL,
                "读取技能完整内容",
                "按技能标识读取当前执行可见技能的完整内容，可通过原子引用锁定历史版本；跨域或未命中灰度范围的技能不可见",
                schema(properties, List.of("skillId")),
                SkillRiskLevel.L0,
                "tenant",
                guardrails("none", "read_only", "tenant", "internal", "false", "auto", "full", "true", "false"),
                this::handleReadSkill);
    }

    private SkillToolDefinition searchSkillDefinition() {
        Map<String, Object> properties = properties(
                "keyword", prop("string", "技能检索关键词，多个关键词以空格分隔且需全部命中"),
                "domain", prop("string", "可选业务域过滤"));
        return new SkillToolDefinition(
                TOOL_SEARCH_SKILL,
                "检索可见技能",
                "按关键词检索当前执行可见的技能，返回技能标识、版本、适用域与描述等摘要信息",
                schema(properties, List.of("keyword")),
                SkillRiskLevel.L0,
                "tenant",
                guardrails("none", "read_only", "tenant", "internal", "false", "auto", "full", "true", "false"),
                this::handleSearchSkill);
    }

    // ------------------------------------------------------------------ 工具处理

    private Object handleReadSkill(Map<String, Object> args, SkillToolCall call) {
        String skillId = stringArg(args, "skillId");
        if (skillId == null) {
            throw validation("skillId", "read_skill 缺少技能标识");
        }
        String ref = stringArg(args, "ref");
        SkillAccessContext accessContext = call.toAccessContext();
        SkillArtifact artifact = accessService.readSkill(accessContext, skillId, ref, call.executionId());

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("skillId", artifact.skillId());
        response.put("name", artifact.name());
        response.put("description", artifact.description());
        response.put("domain", artifact.domain());
        response.put("version", artifact.version());
        response.put("refId", artifact.refId());
        response.put("contentHash", artifact.contentHash());
        response.put("requiredPermissions", List.copyOf(artifact.requiredPermissions()));
        response.put("publishedAt", artifact.publishedAt() == null ? null : artifact.publishedAt().toString());
        response.put("content", artifact.content());
        return Collections.unmodifiableMap(response);
    }

    private Object handleSearchSkill(Map<String, Object> args, SkillToolCall call) {
        String keyword = stringArg(args, "keyword");
        if (keyword == null) {
            throw validation("keyword", "search_skill 缺少检索关键词");
        }
        String domain = stringArg(args, "domain");
        SkillAccessContext accessContext = call.toAccessContext();
        List<SkillArtifact> hits = accessService.searchSkills(accessContext, keyword, domain, call.executionId());

        List<Map<String, Object>> skills = new ArrayList<>();
        for (SkillArtifact artifact : hits) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("skillId", artifact.skillId());
            item.put("name", artifact.name());
            item.put("description", artifact.description());
            item.put("domain", artifact.domain());
            item.put("version", artifact.version());
            item.put("refId", artifact.refId());
            item.put("contentHash", artifact.contentHash());
            item.put("requiredPermissions", List.copyOf(artifact.requiredPermissions()));
            item.put("publishedAt", artifact.publishedAt() == null ? null : artifact.publishedAt().toString());
            skills.add(Collections.unmodifiableMap(item));
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("keyword", keyword);
        putIfNotNull(response, "domain", domain);
        response.put("count", skills.size());
        response.put("skills", Collections.unmodifiableList(skills));
        return Collections.unmodifiableMap(response);
    }

    // ------------------------------------------------------------------ 参数与结构辅助

    private static Map<String, Object> prop(String type, String description) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", type);
        property.put("description", description);
        return Collections.unmodifiableMap(property);
    }

    private static Map<String, Object> properties(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Collections.unmodifiableMap(properties));
        schema.put("required", List.copyOf(required));
        return Collections.unmodifiableMap(schema);
    }

    private static Map<String, String> guardrails(String sideEffect, String reversibility, String blastRadius,
                                                  String dataClass, String requiresTicket, String approvalMode,
                                                  String auditLevel, String idempotent, String networkAccess) {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("side_effect", sideEffect);
        map.put("reversibility", reversibility);
        map.put("blast_radius", blastRadius);
        map.put("data_class", dataClass);
        map.put("requires_ticket", requiresTicket);
        map.put("approval_mode", approvalMode);
        map.put("audit_level", auditLevel);
        map.put("idempotent", idempotent);
        map.put("network_access", networkAccess);
        return Collections.unmodifiableMap(map);
    }

    private static String stringArg(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
