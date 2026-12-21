package com.jn.harness.knowledge.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Locale;
import java.util.Map;

/** 知识密级：数值越大密级越高，低密级请求不可见高密级资产。 */
public enum Classification {

    PUBLIC(0),
    INTERNAL(1),
    CONFIDENTIAL(2),
    SECRET(3);

    private final int level;

    Classification(int level) {
        this.level = level;
    }

    public int level() {
        return level;
    }

    /** 当前密级资产是否可被密级上限为 requesterMax 的请求方检索。 */
    public boolean visibleTo(Classification requesterMax) {
        Classification max = requesterMax == null ? INTERNAL : requesterMax;
        return this.level <= max.level;
    }

    public static Classification parse(Object value, Classification fallback) {
        if (value == null) {
            return fallback == null ? INTERNAL : fallback;
        }
        if (value instanceof Classification classification) {
            return classification;
        }
        if (value instanceof Number number) {
            return fromLevel(number.intValue());
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return fallback == null ? INTERNAL : fallback;
        }
        try {
            return Classification.valueOf(text.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            // 继续按数值解析
        }
        try {
            return fromLevel(Integer.parseInt(text));
        } catch (NumberFormatException e) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "非法密级标识: " + value,
                    Map.<String, Object>of("field", "classification"));
        }
    }

    public static Classification fromLevel(int level) {
        for (Classification classification : values()) {
            if (classification.level == level) {
                return classification;
            }
        }
        throw new HarnessException(ErrorCode.VALIDATION_ERROR, "非法密级等级: " + level,
                Map.<String, Object>of("field", "classification"));
    }
}
