package com.jn.harness.app.console.dto;

import java.util.List;

/**
 * 控制台 LLM 对话请求：apiKey 与 keyId 二者至少提供一个（apiKey 优先），
 * keyId 会按请求租户校验后取明文组装网关请求。
 */
public record LlmChatRequest(
        String apiKey,
        String keyId,
        String logicalModel,
        String scene,
        List<Message> messages,
        Double temperature,
        Integer maxTokens) {

    /** 对话消息：角色 + 内容。 */
    public record Message(String role, String content) {
    }
}
