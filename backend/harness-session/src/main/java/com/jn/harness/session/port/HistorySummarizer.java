package com.jn.harness.session.port;

import com.jn.harness.session.model.SessionHistoryMessage;

import java.util.List;

/** 会话历史摘要生成端口：把早期对话与既有摘要合并为新的摘要文本。 */
public interface HistorySummarizer {

    String summarize(String previousSummary, List<SessionHistoryMessage> earlyMessages);
}
