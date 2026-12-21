package com.jn.harness.governance.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 九元护栏模型。必填五项：side_effect、reversibility、blast_radius、data_class、requires_ticket；
 * 其余四项：approval_mode、audit_level、idempotent、network_access。
 */
public final class Guardrails {

    public static final String SIDE_EFFECT = "side_effect";
    public static final String REVERSIBILITY = "reversibility";
    public static final String BLAST_RADIUS = "blast_radius";
    public static final String DATA_CLASS = "data_class";
    public static final String REQUIRES_TICKET = "requires_ticket";
    public static final String APPROVAL_MODE = "approval_mode";
    public static final String AUDIT_LEVEL = "audit_level";
    public static final String IDEMPOTENT = "idempotent";
    public static final String NETWORK_ACCESS = "network_access";

    public static final List<String> REQUIRED_FIELDS = List.of(
            SIDE_EFFECT, REVERSIBILITY, BLAST_RADIUS, DATA_CLASS, REQUIRES_TICKET);

    public static final List<String> ALL_FIELDS = List.of(
            SIDE_EFFECT, REVERSIBILITY, BLAST_RADIUS, DATA_CLASS, REQUIRES_TICKET,
            APPROVAL_MODE, AUDIT_LEVEL, IDEMPOTENT, NETWORK_ACCESS);

    private final Map<String, String> values;

    private Guardrails(Map<String, String> values) {
        this.values = values;
    }

    public static Guardrails of(Map<String, String> raw) {
        Map<String, String> normalized = new LinkedHashMap<>();
        if (raw != null) {
            raw.forEach((k, v) -> {
                if (k != null && v != null) {
                    normalized.put(k.trim(), v.trim());
                }
            });
        }
        return new Guardrails(normalized);
    }

    public static Guardrails empty() {
        return new Guardrails(new LinkedHashMap<>());
    }

    public Map<String, String> asMap() {
        return Map.copyOf(values);
    }

    /** 返回缺失的必填护栏字段清单，用于注册校验与错误透出。 */
    public List<String> missingRequiredFields() {
        List<String> missing = new ArrayList<>();
        for (String field : REQUIRED_FIELDS) {
            String value = get(field);
            if (value == null || value.isBlank()) {
                missing.add(field);
            }
        }
        return missing;
    }

    public String get(String field) {
        String direct = values.get(field);
        if (direct != null) {
            return direct;
        }
        // 兼容 camelCase 写法
        String camel = toCamel(field);
        return values.get(camel);
    }

    public boolean requiresTicket() {
        return "true".equalsIgnoreCase(get(REQUIRES_TICKET));
    }

    public boolean networkAccess() {
        String value = get(NETWORK_ACCESS);
        return "true".equalsIgnoreCase(value) || "external".equalsIgnoreCase(value);
    }

    public String sideEffect() {
        String value = get(SIDE_EFFECT);
        return value == null ? "none" : value;
    }

    public String blastRadius() {
        String value = get(BLAST_RADIUS);
        return value == null ? "local" : value;
    }

    public String dataClass() {
        String value = get(DATA_CLASS);
        return value == null ? "internal" : value;
    }

    public boolean approvalModeRequired() {
        String value = get(APPROVAL_MODE);
        return "required".equalsIgnoreCase(value) || "manual".equalsIgnoreCase(value);
    }

    private static String toCamel(String snake) {
        String[] parts = snake.split("_");
        StringBuilder sb = new StringBuilder(parts[0]);
        for (int i = 1; i < parts.length; i++) {
            if (!parts[i].isEmpty()) {
                sb.append(Character.toUpperCase(parts[i].charAt(0))).append(parts[i].substring(1));
            }
        }
        return sb.toString();
    }
}
