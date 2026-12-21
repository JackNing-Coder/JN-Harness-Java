package com.jn.harness.memory.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Duration;
import java.util.Map;

/**
 * 长对话上下文策略：消息条数阈值与字符预算同时生效，
 * 超限时把较早消息压缩进摘要并保留最近 keepRecentMessages 条原文。
 */
public record ConversationPolicy(
        int maxMessages,
        int maxChars,
        int keepRecentMessages,
        int summaryMaxChars,
        Duration ttl) {

    public static final int DEFAULT_MAX_MESSAGES = 12;
    public static final int DEFAULT_MAX_CHARS = 2400;
    public static final int DEFAULT_KEEP_RECENT_MESSAGES = 4;
    public static final int DEFAULT_SUMMARY_MAX_CHARS = 600;
    public static final Duration DEFAULT_TTL = Duration.ofHours(24);

    public ConversationPolicy {
        if (maxMessages < 1) {
            throw invalid("maxMessages", "长对话最大消息数必须大于 0");
        }
        if (maxChars < 1) {
            throw invalid("maxChars", "长对话字符预算必须大于 0");
        }
        if (keepRecentMessages < 1) {
            throw invalid("keepRecentMessages", "保留最近消息条数必须大于 0");
        }
        if (summaryMaxChars < 1) {
            throw invalid("summaryMaxChars", "摘要最大字符数必须大于 0");
        }
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            ttl = DEFAULT_TTL;
        }
    }

    public static ConversationPolicy defaults() {
        return new ConversationPolicy(DEFAULT_MAX_MESSAGES, DEFAULT_MAX_CHARS, DEFAULT_KEEP_RECENT_MESSAGES,
                DEFAULT_SUMMARY_MAX_CHARS, DEFAULT_TTL);
    }

    public static ConversationPolicy of(int maxMessages, int maxChars, int keepRecentMessages, int summaryMaxChars) {
        return new ConversationPolicy(maxMessages, maxChars, keepRecentMessages, summaryMaxChars, DEFAULT_TTL);
    }

    public ConversationPolicy withTtl(Duration newTtl) {
        return new ConversationPolicy(maxMessages, maxChars, keepRecentMessages, summaryMaxChars, newTtl);
    }

    private static HarnessException invalid(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
