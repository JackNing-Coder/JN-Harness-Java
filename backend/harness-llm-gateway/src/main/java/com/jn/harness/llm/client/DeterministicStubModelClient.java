package com.jn.harness.llm.client;

import com.jn.harness.llm.model.ChatMessage;
import com.jn.harness.llm.model.ModelCallRequest;
import com.jn.harness.llm.model.ModelResponse;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** 本地确定性模型桩：无需外部依赖即可稳定返回可预期的内容、token 估算与分片流式输出。 */
public class DeterministicStubModelClient implements ModelClient {

    private static final String DEFAULT_MARKER = "确定性模型桩";
    private static final int SUMMARY_LIMIT = 80;
    private static final int STREAM_CHUNK_SIZE = 12;

    private final String marker;

    public DeterministicStubModelClient() {
        this(DEFAULT_MARKER);
    }

    public DeterministicStubModelClient(String marker) {
        this.marker = marker == null || marker.isBlank() ? DEFAULT_MARKER : marker;
    }

    @Override
    public ModelResponse chat(ModelCallRequest request) {
        String actualModel = resolveModel(request);
        String reply = buildReply(request, actualModel);
        int inputTokens = estimateTokens(joinMessages(request.messages()));
        int outputTokens = estimateTokens(reply);
        return new ModelResponse(reply, actualModel, inputTokens, outputTokens, "stop", Map.of("stub", true));
    }

    @Override
    public ModelResponse stream(ModelCallRequest request, Consumer<String> onChunk) {
        ModelResponse response = chat(request);
        String content = response.content();
        for (int i = 0; i < content.length(); i += STREAM_CHUNK_SIZE) {
            String chunk = content.substring(i, Math.min(content.length(), i + STREAM_CHUNK_SIZE));
            if (onChunk != null) {
                onChunk.accept(chunk);
            }
        }
        return new ModelResponse(response.content(), response.actualModel(), response.inputTokens(),
                response.outputTokens(), response.finishReason(), Map.of("stub", true, "stream", true));
    }

    private String buildReply(ModelCallRequest request, String actualModel) {
        String summary = summarize(lastUserContent(request.messages()));
        return "[" + marker + "|" + actualModel + "] " + summary;
    }

    private static String resolveModel(ModelCallRequest request) {
        if (request.actualModel() != null && !request.actualModel().isBlank()) {
            return request.actualModel();
        }
        if (request.backendId() != null && !request.backendId().isBlank()) {
            return request.backendId();
        }
        return "stub";
    }

    private static String lastUserContent(List<ChatMessage> messages) {
        if (messages == null) {
            return "";
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage message = messages.get(i);
            if ("user".equals(message.role())) {
                return message.content();
            }
        }
        return messages.isEmpty() ? "" : messages.get(messages.size() - 1).content();
    }

    private static String summarize(String content) {
        if (content == null) {
            return "";
        }
        String compressed = content.replaceAll("\\s+", " ").trim();
        if (compressed.length() <= SUMMARY_LIMIT) {
            return compressed;
        }
        return compressed.substring(0, SUMMARY_LIMIT);
    }

    private static String joinMessages(List<ChatMessage> messages) {
        StringBuilder sb = new StringBuilder();
        if (messages != null) {
            for (ChatMessage message : messages) {
                sb.append(message.role()).append(':').append(message.content()).append('\n');
            }
        }
        return sb.toString();
    }

    /** 粗略 token 估算：每 4 个字符约 1 个 token，至少为 1。 */
    public static int estimateTokens(String text) {
        if (text == null) {
            return 1;
        }
        return Math.max(1, (text.length() + 3) / 4);
    }
}
