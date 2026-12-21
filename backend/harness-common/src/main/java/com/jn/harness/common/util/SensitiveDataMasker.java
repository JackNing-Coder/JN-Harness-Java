package com.jn.harness.common.util;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 敏感信息脱敏工具，用于日志、审计与事件输出前对凭据与密钥做掩码。 */
public final class SensitiveDataMasker {

    public static final String MASK = "***";

    private static final Set<String> SENSITIVE_KEY_PARTS =
            Set.of("password", "passwd", "secret", "token", "credential", "apikey", "api_key", "virtualkey",
                    "virtual_key", "authorization", "privatekey", "connectionstring");

    private static final Pattern SK_PATTERN = Pattern.compile("sk-[A-Za-z0-9_\\-]{6,}");
    private static final Pattern CRED_PATTERN = Pattern.compile("cred\\.v1\\.[A-Za-z0-9_\\-.]+");
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._\\-]+");
    private static final Pattern KV_PATTERN = Pattern.compile(
            "(?i)(password|passwd|secret|token|credential|api[_-]?key|virtual[_-]?key|authorization)\\s*[=:]\\s*([^\\s,;&\"'}]+)");
    private static final Pattern JSON_PATTERN = Pattern.compile(
            "(?i)\"([a-z_]*(?:password|secret|token|credential|api_?key|virtual_?key|authorization)[a-z_]*)\"\\s*:\\s*\"([^\"]*)\"");

    private SensitiveDataMasker() {
    }

    public static String mask(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = SK_PATTERN.matcher(text).replaceAll("sk-" + MASK);
        result = CRED_PATTERN.matcher(result).replaceAll("cred.v1." + MASK);
        result = BEARER_PATTERN.matcher(result).replaceAll("Bearer " + MASK);
        result = JSON_PATTERN.matcher(result).replaceAll(m -> "\"" + m.group(1) + "\":\"" + MASK + "\"");
        result = KV_PATTERN.matcher(result).replaceAll(m -> m.group(1) + "=" + MASK);
        return result;
    }

    /** 递归脱敏 Map 中的敏感键值。 */
    public static Map<String, Object> maskMap(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (source == null) {
            return result;
        }
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (isSensitiveKey(key)) {
                result.put(key, MASK);
            } else if (value instanceof String s) {
                result.put(key, mask(s));
            } else if (value instanceof Map<?, ?> m) {
                Map<String, Object> nested = new LinkedHashMap<>();
                m.forEach((k, v) -> nested.put(String.valueOf(k), v));
                result.put(key, maskMap(nested));
            } else if (value instanceof List<?> list) {
                List<Object> masked = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof String s) {
                        masked.add(mask(s));
                    } else if (item instanceof Map<?, ?> m) {
                        Map<String, Object> nested = new LinkedHashMap<>();
                        m.forEach((k, v) -> nested.put(String.valueOf(k), v));
                        masked.add(maskMap(nested));
                    } else {
                        masked.add(item);
                    }
                }
                result.put(key, masked);
            } else {
                result.put(key, value);
            }
        }
        return result;
    }

    public static boolean isSensitiveKey(String key) {
        if (key == null) {
            return false;
        }
        String lower = key.toLowerCase().replace("-", "_");
        return SENSITIVE_KEY_PARTS.stream().anyMatch(lower::contains);
    }
}
