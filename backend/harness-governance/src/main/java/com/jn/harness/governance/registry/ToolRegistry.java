package com.jn.harness.governance.registry;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.HashUtils;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.governance.model.Guardrails;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工具注册表：校验九元护栏必填字段与注册指纹，L3 高危工具不进入可执行注册表，
 * 仅保留用于计划输出的描述。
 */
public class ToolRegistry {

    private final Map<String, RegisteredTool> executable = new ConcurrentHashMap<>();
    private final Map<String, ToolDefinition> planOnly = new ConcurrentHashMap<>();

    public RegisteredTool register(ToolDefinition definition) {
        if (definition == null || definition.toolId() == null || definition.toolId().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "工具标识不能为空");
        }
        if (definition.riskLevel() == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "工具风险等级不能为空");
        }
        List<String> missing = definition.guardrails().missingRequiredFields();
        if (!missing.isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("toolId", definition.toolId());
            details.put("missingFields", missing);
            throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                    "护栏字段缺失，注册被拒: " + String.join(", ", missing), details);
        }
        if (definition.riskLevel() == RiskLevel.L3) {
            // 高危工具仅计划输出：不进入可执行注册表，即使调用方持有管理员身份也无法执行
            executable.remove(definition.toolId());
            planOnly.put(definition.toolId(), definition);
            return new RegisteredTool(definition, null, RegisteredTool.Availability.PLAN_ONLY);
        }
        planOnly.remove(definition.toolId());
        RegisteredTool registered = new RegisteredTool(definition, fingerprint(definition),
                RegisteredTool.Availability.EXECUTABLE);
        executable.put(definition.toolId(), registered);
        return registered;
    }

    public Optional<RegisteredTool> lookupExecutable(String toolId) {
        return Optional.ofNullable(executable.get(toolId));
    }

    public Optional<ToolDefinition> lookupPlanOnly(String toolId) {
        return Optional.ofNullable(planOnly.get(toolId));
    }

    public boolean isPlanOnly(String toolId) {
        return planOnly.containsKey(toolId);
    }

    public boolean isRegistered(String toolId) {
        return executable.containsKey(toolId) || planOnly.containsKey(toolId);
    }

    /** 停用工具：保留条目但标记 enabled=false，判定时返回工具已停用。 */
    public boolean disable(String toolId) {
        RegisteredTool existing = executable.get(toolId);
        if (existing == null) {
            return false;
        }
        ToolDefinition disabled = existing.definition().withEnabled(false);
        // 停用后保持原注册指纹不变，防止通过停用篡改定义
        executable.put(toolId, new RegisteredTool(disabled, existing.fingerprint(), existing.availability()));
        return true;
    }

    public boolean enable(String toolId) {
        RegisteredTool existing = executable.get(toolId);
        if (existing == null) {
            return false;
        }
        executable.put(toolId, new RegisteredTool(existing.definition().withEnabled(true),
                existing.fingerprint(), existing.availability()));
        return true;
    }

    public List<ToolDefinition> executableTools() {
        List<ToolDefinition> list = new ArrayList<>();
        executable.values().forEach(t -> list.add(t.definition()));
        list.sort((a, b) -> a.toolId().compareTo(b.toolId()));
        return list;
    }

    public List<ToolDefinition> planOnlyTools() {
        List<ToolDefinition> list = new ArrayList<>(planOnly.values());
        list.sort((a, b) -> a.toolId().compareTo(b.toolId()));
        return list;
    }

    /** 注册指纹：工具定义（参数模式与护栏规范化排序）的 SHA-256 摘要。 */
    public static String fingerprint(ToolDefinition definition) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("toolId", definition.toolId());
        canonical.put("name", definition.name());
        canonical.put("description", definition.description());
        canonical.put("inputSchema", definition.inputSchema());
        canonical.put("riskLevel", definition.riskLevel().name());
        canonical.put("guardrails", definition.guardrails().asMap());
        canonical.put("resourceScope", definition.resourceScope());
        return HashUtils.sha256Hex(JsonUtils.canonicalJson(canonical));
    }

    public static Guardrails requiredGuardrails(String sideEffect, String reversibility, String blastRadius,
                                                String dataClass, boolean requiresTicket) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put(Guardrails.SIDE_EFFECT, sideEffect);
        values.put(Guardrails.REVERSIBILITY, reversibility);
        values.put(Guardrails.BLAST_RADIUS, blastRadius);
        values.put(Guardrails.DATA_CLASS, dataClass);
        values.put(Guardrails.REQUIRES_TICKET, String.valueOf(requiresTicket));
        values.put(Guardrails.APPROVAL_MODE, "auto");
        values.put(Guardrails.AUDIT_LEVEL, "full");
        values.put(Guardrails.IDEMPOTENT, "true");
        values.put(Guardrails.NETWORK_ACCESS, "false");
        return Guardrails.of(values);
    }
}
