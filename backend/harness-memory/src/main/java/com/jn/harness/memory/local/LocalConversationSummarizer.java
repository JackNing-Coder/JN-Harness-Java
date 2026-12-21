package com.jn.harness.memory.local;

import com.jn.harness.memory.model.ConversationMessage;
import com.jn.harness.memory.port.ConversationSummarizer;

import java.util.List;

/**
 * 本地确定性长对话摘要器：按“角色: 内容（逐条压缩空白并截断）”拼接较早消息，
 * 与已有摘要合并后按字符上限保留最近内容并加省略号，不依赖外部模型。
 */
public class LocalConversationSummarizer implements ConversationSummarizer {

    public static final int PER_MESSAGE_LIMIT = 120;

    @Override
    public String summarize(String tenantId, String sessionId, String existingSummary,
                            List<ConversationMessage> messagesToCompress, int maxChars) {
        StringBuilder builder = new StringBuilder();
        if (existingSummary != null && !existingSummary.isBlank()) {
            builder.append(existingSummary.trim());
        }
        if (messagesToCompress != null) {
            for (ConversationMessage message : messagesToCompress) {
                if (message == null) {
                    continue;
                }
                if (builder.length() > 0) {
                    builder.append('\n');
                }
                builder.append(message.role()).append(": ")
                        .append(abbreviate(message.content(), PER_MESSAGE_LIMIT));
            }
        }
        String merged = builder.toString().trim();
        if (merged.isEmpty()) {
            return null;
        }
        if (maxChars <= 0 || merged.length() <= maxChars) {
            return merged;
        }
        if (maxChars == 1) {
            return "…";
        }
        return "…" + merged.substring(merged.length() - (maxChars - 1));
    }

    private static String abbreviate(String content, int limit) {
        String normalized = content == null ? "" : content.replaceAll("\\s+", " ").trim();
        if (normalized.length() <= limit) {
            return normalized;
        }
        if (limit <= 1) {
            return "…";
        }
        return normalized.substring(0, limit - 1) + "…";
    }
}
