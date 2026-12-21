package com.jn.harness.memory.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Locale;
import java.util.Map;

/** 记忆密级：数值越大密级越高，低密级请求方不可召回高密级记忆。 */
public enum MemoryClassification {

    PUBLIC(0),
    INTERNAL(1),
    CONFIDENTIAL(2),
    SECRET(3);

    private final int level;

    MemoryClassification(int level) {
        this.level = level;
    }

    public int level() {
        return level;
    }

    public boolean visibleTo(MemoryClassification requesterMax) {
        MemoryClassification max = requesterMax == null ? INTERNAL : requesterMax;
        return this.level <= max.level;
    }

    public static MemoryClassification parse(Object value, MemoryClassification fallback) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof MemoryClassification classification) {
            return classification;
        }
        if (value instanceof Number number) {
            return fromLevel(number.intValue());
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return fallback;
        }
        try {
            return MemoryClassification.valueOf(text.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            // 继续按数值尝试解析
        }
        try {
            return fromLevel(Integer.parseInt(text));
        } catch (NumberFormatException e) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "非法密级标识: " + value,
                    Map.<String, Object>of("field", "classification"));
        }
    }

    public static MemoryClassification parseStrict(Object value, String field) {
        if (value == null || (value instanceof String text && text.isBlank())) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆密级不能为空",
                    Map.<String, Object>of("field", field == null ? "classification" : field));
        }
        return parse(value, null);
    }

    public static MemoryClassification fromLevel(int level) {
        for (MemoryClassification classification : values()) {
            if (classification.level == level) {
                return classification;
            }
        }
        throw new HarnessException(ErrorCode.VALIDATION_ERROR, "非法密级等级: " + level,
                Map.<String, Object>of("field", "classification"));
    }
}
