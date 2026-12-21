package com.jn.harness.session.service;

import com.jn.harness.session.model.HistoryCompressionOptions;
import com.jn.harness.session.model.PreparedSessionHistory;
import com.jn.harness.session.model.SessionHistoryMessage;
import com.jn.harness.session.port.HistorySummarizer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话历史服务：按会话维护最近对话，超出压缩阈值时将早期轮次压缩为摘要并保留最近轮次；
 * 每次为新命令准备上下文时保证估算 token 不超过上下文预算。
 */
public class SessionHistoryService {

    public static final String SUMMARY_PREFIX = "【早期对话摘要】";

    private static final class HistoryState {
        String summary = "";
        final List<SessionHistoryMessage> messages = new ArrayList<>();
    }

    private final HistorySummarizer summarizer;
    private final HistoryCompressionOptions options;
    private final Map<String, HistoryState> histories = new ConcurrentHashMap<>();

    public SessionHistoryService(HistorySummarizer summarizer, HistoryCompressionOptions options) {
        if (summarizer == null || options == null) {
            throw new IllegalArgumentException("会话历史服务缺少依赖");
        }
        this.summarizer = summarizer;
        this.options = options;
    }

    public SessionHistoryService() {
        this(new DeterministicHistorySummarizer(), HistoryCompressionOptions.defaults());
    }

    /**
     * 为新命令准备上下文：追加新指令，必要时压缩早期历史并裁剪至预算内。
     */
    public PreparedSessionHistory prepareForCommand(String sessionId, String newInstruction) {
        HistoryState state = histories.computeIfAbsent(sessionId, k -> new HistoryState());
        synchronized (state) {
            state.messages.add(SessionHistoryMessage.user(newInstruction));
            boolean compressed = false;

            int estimated = estimate(state);
            if (estimated > options.compressionTriggerTokens()
                    && state.messages.size() > options.keepRecentMessages()) {
                int keep = options.keepRecentMessages();
                int earlyEnd = state.messages.size() - keep;
                List<SessionHistoryMessage> early = new ArrayList<>(state.messages.subList(0, earlyEnd));
                List<SessionHistoryMessage> recent = new ArrayList<>(state.messages.subList(earlyEnd, state.messages.size()));
                state.summary = summarizeAndTrim(state.summary, early);
                state.messages.clear();
                state.messages.addAll(recent);
                compressed = true;
            }

            // 压缩后仍超预算：继续将最早消息并入摘要，直到预算内或仅剩最后一条新指令
            while (estimate(state) > options.maxContextTokens() && state.messages.size() > 1) {
                SessionHistoryMessage oldest = state.messages.remove(0);
                state.summary = summarizeAndTrim(state.summary, List.of(oldest));
                compressed = true;
            }

            // 摘要本身过长时先裁剪摘要，再兜底裁剪最后一条消息，保证上下文不超预算
            if (estimate(state) > options.maxContextTokens()) {
                int messageTokens = 0;
                for (SessionHistoryMessage message : state.messages) {
                    messageTokens += estimateText(message.content());
                }
                int availableForSummary = Math.max(0, options.maxContextTokens() - messageTokens);
                if (estimateText(state.summary) > availableForSummary) {
                    state.summary = truncateToTokens(state.summary, availableForSummary);
                }
            }
            if (estimate(state) > options.maxContextTokens() && !state.messages.isEmpty()) {
                shrinkLastMessage(state);
            }

            List<SessionHistoryMessage> context = new ArrayList<>();
            if (state.summary != null && !state.summary.isBlank()) {
                context.add(SessionHistoryMessage.system(SUMMARY_PREFIX + state.summary));
            }
            context.addAll(state.messages);
            return new PreparedSessionHistory(compressed, state.summary, context, estimate(state),
                    options.maxContextTokens());
        }
    }

    /** 记录一条助手回复，供后续轮次压缩与衔接。 */
    public void recordAssistantMessage(String sessionId, String reply) {
        HistoryState state = histories.computeIfAbsent(sessionId, k -> new HistoryState());
        synchronized (state) {
            state.messages.add(SessionHistoryMessage.assistant(reply));
        }
    }

    public String summaryOf(String sessionId) {
        HistoryState state = histories.get(sessionId);
        if (state == null) {
            return "";
        }
        synchronized (state) {
            return state.summary;
        }
    }

    public List<SessionHistoryMessage> messagesOf(String sessionId) {
        HistoryState state = histories.get(sessionId);
        if (state == null) {
            return List.of();
        }
        synchronized (state) {
            return List.copyOf(state.messages);
        }
    }

    public void clear(String sessionId) {
        histories.remove(sessionId);
    }

    // ------------------------------------------------------------------ 内部实现

    private String summarizeAndTrim(String previousSummary, List<SessionHistoryMessage> early) {
        String merged = summarizer.summarize(previousSummary, early);
        if (merged == null) {
            merged = "";
        }
        if (merged.length() > options.summaryMaxChars()) {
            merged = merged.substring(0, Math.max(0, options.summaryMaxChars() - 3)) + "...";
        }
        return merged;
    }

    private void shrinkLastMessage(HistoryState state) {
        SessionHistoryMessage last = state.messages.get(state.messages.size() - 1);
        int otherTokens = estimate(state) - estimateText(last.content());
        int available = Math.max(1, options.maxContextTokens() - otherTokens);
        String content = last.content() == null ? "" : last.content();
        // 按估算函数回退截断，保证估算 token 不超过可用预算
        while (content.length() > 1 && estimateText(content) > available) {
            content = content.substring(0, Math.max(1, content.length() - Math.max(1, content.length() / 8)));
        }
        state.messages.set(state.messages.size() - 1, new SessionHistoryMessage(last.role(), content));
    }

    private static String truncateToTokens(String text, int maxTokens) {
        if (text == null || text.isEmpty() || maxTokens <= 0) {
            return "";
        }
        if (estimateText(text) <= maxTokens) {
            return text;
        }
        String candidate = text;
        while (candidate.length() > 1 && estimateText(candidate) > maxTokens) {
            candidate = candidate.substring(0, candidate.length() - Math.max(1, candidate.length() / 8));
        }
        return candidate;
    }

    private int estimate(HistoryState state) {
        int total = estimateText(state.summary);
        for (SessionHistoryMessage message : state.messages) {
            total += estimateText(message.content());
        }
        return total;
    }

    /** token 估算：非 ASCII 字符按 1 token，ASCII 字符按 4 字符 1 token（向上取整）。 */
    public static int estimateText(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int nonAscii = 0;
        int ascii = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < 128) {
                ascii++;
            } else {
                nonAscii++;
            }
        }
        return nonAscii + (ascii + 3) / 4;
    }
}
