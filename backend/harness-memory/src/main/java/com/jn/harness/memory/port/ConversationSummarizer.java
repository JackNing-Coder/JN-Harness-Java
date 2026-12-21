package com.jn.harness.memory.port;

import com.jn.harness.memory.model.ConversationMessage;

import java.util.List;

/**
 * 长对话摘要生成端口：把较早历史合并进已有摘要并控制在 maxChars 字符内。
 * prod 可接入真实模型摘要，local 使用确定性截断摘要实现。
 */
public interface ConversationSummarizer {

    String summarize(String tenantId, String sessionId, String existingSummary,
                     List<ConversationMessage> messagesToCompress, int maxChars);
}
