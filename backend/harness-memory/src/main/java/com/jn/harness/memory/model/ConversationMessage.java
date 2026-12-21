package com.jn.harness.memory.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Instant;
import java.util.Locale;
import java.util.Map;

/** 会话消息：角色、内容与写入时间，用于长对话缓存的最近轮次与摘要压缩。 */
public record ConversationMessage(String role, String content, Instant timestamp) {

    public ConversationMessage {
        role = requireText(role, "role", "会话消息缺少角色").toLowerCase(Locale.ROOT);
        content = requireText(content, "content", "会话消息缺少内容");
    }

    public static ConversationMessage of(String role, String content) {
        return new ConversationMessage(role, content, null);
    }

    public static ConversationMessage user(String content) {
        return of("user", content);
    }

    public static ConversationMessage assistant(String content) {
        return of("assistant", content);
    }

    public ConversationMessage withTimestamp(Instant at) {
        return new ConversationMessage(role, content, at);
    }

    public int charCount() {
        return content.length();
    }

    private static String requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, message,
                    Map.<String, Object>of("field", field));
        }
        return value.trim();
    }
}
