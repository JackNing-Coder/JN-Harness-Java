package com.jn.harness.memory.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Map;

/**
 * 记忆类型：每种类型归属固定层级。
 * L0 会话 Checkpoint、L1 日速记、L2 原子记忆（偏好/预算/风格/事实）、L3 画像与场景文档。
 */
public enum MemoryType {

    CONVERSATION_CHECKPOINT(MemoryLayer.L0),
    DAILY_NOTE(MemoryLayer.L1),
    PREFERENCE(MemoryLayer.L2),
    BUDGET(MemoryLayer.L2),
    STYLE(MemoryLayer.L2),
    FACT(MemoryLayer.L2),
    PROFILE(MemoryLayer.L3),
    SCENE_DOC(MemoryLayer.L3);

    private final MemoryLayer layer;

    MemoryType(MemoryLayer layer) {
        this.layer = layer;
    }

    public MemoryLayer layer() {
        return layer;
    }

    public boolean atomic() {
        return layer == MemoryLayer.L2;
    }

    public static MemoryType defaultFor(MemoryLayer layer) {
        if (layer == null) {
            return FACT;
        }
        return switch (layer) {
            case L0 -> CONVERSATION_CHECKPOINT;
            case L1 -> DAILY_NOTE;
            case L2 -> FACT;
            case L3 -> PROFILE;
        };
    }

    public static MemoryType parseStrict(Object value, String field) {
        if (value instanceof MemoryType type) {
            return type;
        }
        if (value != null) {
            String text = String.valueOf(value).trim();
            if (!text.isEmpty()) {
                for (MemoryType type : values()) {
                    if (type.name().equalsIgnoreCase(text)) {
                        return type;
                    }
                }
            }
        }
        throw new HarnessException(ErrorCode.VALIDATION_ERROR, "非法记忆类型: " + value,
                Map.<String, Object>of("field", field == null ? "type" : field));
    }
}
