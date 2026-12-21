package com.jn.harness.session.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Map;

/** 会话历史压缩选项。 */
public record HistoryCompressionOptions(
        int maxContextTokens,
        int compressionTriggerTokens,
        int keepRecentMessages,
        int summaryMaxChars) {

    public static final int DEFAULT_MAX_CONTEXT_TOKENS = 2000;
    public static final int DEFAULT_COMPRESSION_TRIGGER_TOKENS = 1500;
    public static final int DEFAULT_KEEP_RECENT_MESSAGES = 4;
    public static final int DEFAULT_SUMMARY_MAX_CHARS = 600;

    public HistoryCompressionOptions {
        if (maxContextTokens <= 0) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "上下文预算必须为正数",
                    Map.<String, Object>of("field", "maxContextTokens"));
        }
        if (compressionTriggerTokens <= 0 || compressionTriggerTokens > maxContextTokens) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "压缩触发阈值必须为正数且不超过上下文预算",
                    Map.<String, Object>of("field", "compressionTriggerTokens"));
        }
        if (keepRecentMessages < 1) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "保留最近消息数必须至少为 1",
                    Map.<String, Object>of("field", "keepRecentMessages"));
        }
        if (summaryMaxChars <= 0) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "摘要长度上限必须为正数",
                    Map.<String, Object>of("field", "summaryMaxChars"));
        }
    }

    public static HistoryCompressionOptions defaults() {
        return new HistoryCompressionOptions(DEFAULT_MAX_CONTEXT_TOKENS, DEFAULT_COMPRESSION_TRIGGER_TOKENS,
                DEFAULT_KEEP_RECENT_MESSAGES, DEFAULT_SUMMARY_MAX_CHARS);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private int maxContextTokens = DEFAULT_MAX_CONTEXT_TOKENS;
        private int compressionTriggerTokens = DEFAULT_COMPRESSION_TRIGGER_TOKENS;
        private int keepRecentMessages = DEFAULT_KEEP_RECENT_MESSAGES;
        private int summaryMaxChars = DEFAULT_SUMMARY_MAX_CHARS;

        public Builder maxContextTokens(int value) { this.maxContextTokens = value; return this; }
        public Builder compressionTriggerTokens(int value) { this.compressionTriggerTokens = value; return this; }
        public Builder keepRecentMessages(int value) { this.keepRecentMessages = value; return this; }
        public Builder summaryMaxChars(int value) { this.summaryMaxChars = value; return this; }

        public HistoryCompressionOptions build() {
            return new HistoryCompressionOptions(maxContextTokens, compressionTriggerTokens,
                    keepRecentMessages, summaryMaxChars);
        }
    }
}
