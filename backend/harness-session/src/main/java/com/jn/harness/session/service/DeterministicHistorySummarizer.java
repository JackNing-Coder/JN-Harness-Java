package com.jn.harness.session.service;

import com.jn.harness.session.model.SessionHistoryMessage;
import com.jn.harness.session.port.HistorySummarizer;

import java.util.List;

/**
 * 确定性历史摘要器（local 兜底与测试用）：提取早期对话的目标、关键内容与轮次，
 * 并拼接既有摘要，输出稳定的结构化摘要文本。
 */
public class DeterministicHistorySummarizer implements HistorySummarizer {

    private static final int EXCERPT_CHARS = 60;

    @Override
    public String summarize(String previousSummary, List<SessionHistoryMessage> earlyMessages) {
        StringBuilder sb = new StringBuilder();
        if (previousSummary != null && !previousSummary.isBlank()) {
            sb.append("此前摘要：").append(previousSummary.trim()).append("；");
        }
        List<SessionHistoryMessage> messages = earlyMessages == null ? List.of() : earlyMessages;
        if (messages.isEmpty()) {
            return sb.toString();
        }
        String firstUser = null;
        StringBuilder keyPoints = new StringBuilder();
        int turns = 0;
        for (SessionHistoryMessage message : messages) {
            if (message == null) {
                continue;
            }
            if (SessionHistoryMessage.ROLE_USER.equals(message.role())) {
                if (firstUser == null) {
                    firstUser = excerpt(message.content());
                }
                turns++;
                appendPoint(keyPoints, "用户诉求：" + excerpt(message.content()));
            } else if (SessionHistoryMessage.ROLE_ASSISTANT.equals(message.role())) {
                appendPoint(keyPoints, "已回复：" + excerpt(message.content()));
            }
        }
        if (firstUser != null) {
            sb.append("目标：").append(firstUser).append("；");
        }
        sb.append("早期轮次：").append(turns).append(" 条用户指令；");
        if (keyPoints.length() > 0) {
            sb.append("关键内容：").append(keyPoints).append("；");
        }
        sb.append("状态：早期对话已压缩为摘要");
        return sb.toString();
    }

    private static void appendPoint(StringBuilder sb, String point) {
        if (sb.length() > 0) {
            sb.append(" | ");
        }
        sb.append(point);
    }

    private static String excerpt(String content) {
        if (content == null) {
            return "";
        }
        String normalized = content.replaceAll("\\s+", " ").trim();
        if (normalized.length() <= EXCERPT_CHARS) {
            return normalized;
        }
        return normalized.substring(0, EXCERPT_CHARS) + "...";
    }
}
