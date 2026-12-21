package com.jn.harness.memory.model;

import java.time.Instant;
import java.util.List;

/**
 * 长对话上下文快照：摘要覆盖较早历史并置于上下文前部，最近轮次保留原文。
 * compressed 表示是否已触发过摘要压缩；summarizedMessageCount 为被摘要替代的消息数。
 */
public record ConversationContext(
        String tenantId,
        String sessionId,
        String summary,
        List<ConversationMessage> recentMessages,
        boolean compressed,
        int summarizedMessageCount,
        int totalMessageCount,
        int contextChars,
        Instant updatedAt) {

    public ConversationContext {
        recentMessages = recentMessages == null ? List.of() : List.copyOf(recentMessages);
        summary = summary == null || summary.isBlank() ? null : summary.trim();
        summarizedMessageCount = Math.max(0, summarizedMessageCount);
        totalMessageCount = Math.max(totalMessageCount, summarizedMessageCount + recentMessages.size());
        contextChars = Math.max(0, contextChars);
    }

    public boolean hasSummary() {
        return summary != null;
    }

    public boolean hasMessages() {
        return !recentMessages.isEmpty();
    }

    /** 将摘要置于前部、最近消息按时间顺序渲染为上下文文本。 */
    public String render() {
        StringBuilder builder = new StringBuilder();
        if (summary != null) {
            builder.append("[历史摘要] ").append(summary);
        }
        for (ConversationMessage message : recentMessages) {
            if (builder.length() > 0) {
                builder.append('\n');
            }
            builder.append(message.role()).append(": ").append(message.content());
        }
        return builder.toString();
    }
}
