package com.jn.harness.session.model;

import java.util.List;

/** 为新命令准备好的会话历史上下文（早期摘要 + 最近轮次），保证估算 token 不超预算。 */
public record PreparedSessionHistory(
        boolean compressed,
        String summary,
        List<SessionHistoryMessage> messages,
        int estimatedTokens,
        int tokenBudget) {

    public PreparedSessionHistory {
        summary = summary == null ? "" : summary;
        messages = messages == null ? List.of() : List.copyOf(messages);
    }
}
