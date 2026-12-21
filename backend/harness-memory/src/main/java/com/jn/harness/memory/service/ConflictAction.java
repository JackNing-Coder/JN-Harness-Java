package com.jn.harness.memory.service;

import java.util.Locale;

/** 冲突判决动作：新增原子记忆、移除已过时旧记忆或跳过重复候选。 */
public enum ConflictAction {

    ADD,
    REMOVE,
    SKIP;

    /** 解析动作字符串，非法返回 null（由调用方触发确定性退化）。 */
    public static ConflictAction parse(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim().toUpperCase(Locale.ROOT);
        if (text.isEmpty()) {
            return null;
        }
        for (ConflictAction action : values()) {
            if (action.name().equals(text)) {
                return action;
            }
        }
        return null;
    }
}
