package com.jn.harness.memory.model;

/** 四层记忆层级：L0 原始会话 Checkpoint、L1 日速记、L2 原子记忆、L3 画像与场景文档。 */
public enum MemoryLayer {

    L0("原始会话 Checkpoint"),
    L1("日速记"),
    L2("原子记忆"),
    L3("画像与场景文档");

    private final String description;

    MemoryLayer(String description) {
        this.description = description;
    }

    public String description() {
        return description;
    }

    public static MemoryLayer parse(Object value) {
        if (value instanceof MemoryLayer layer) {
            return layer;
        }
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return null;
        }
        for (MemoryLayer layer : values()) {
            if (layer.name().equalsIgnoreCase(text)) {
                return layer;
            }
        }
        return null;
    }
}
