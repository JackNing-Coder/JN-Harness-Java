package com.jn.harness.llm.standalone;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.llm.LlmGatewayService;
import com.jn.harness.llm.model.ChatMessage;
import com.jn.harness.llm.model.LlmRequest;
import com.jn.harness.llm.model.LlmResponse;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 网关 HTTP 接口：OpenAI 兼容的 /v1/chat/completions，支持非流式与 SSE 流式调用。 */
@RestController
public class LlmGatewayController {

    private final LlmGatewayService gateway;

    public LlmGatewayController(LlmGatewayService gateway) {
        this.gateway = gateway;
    }

    public record MessagePayload(String role, String content) {
    }

    public record ChatCompletionPayload(
            String model,
            List<MessagePayload> messages,
            Boolean stream,
            String scene,
            Double temperature,
            @JsonProperty("max_tokens") Integer maxTokens,
            String apiKey) {
    }

    @PostMapping("/v1/chat/completions")
    public void chatCompletions(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Trace-Id", required = false) String traceId,
            @RequestBody(required = false) ChatCompletionPayload payload,
            HttpServletResponse response) throws IOException {
        if (payload == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "请求体不能为空");
        }
        String apiKey = extractApiKey(authorization);
        if (apiKey == null || apiKey.isBlank()) {
            apiKey = payload.apiKey();
        }
        if (payload.model() == null || payload.model().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "model 不能为空");
        }
        if (payload.messages() == null || payload.messages().isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "messages 不能为空");
        }
        List<ChatMessage> messages = new ArrayList<>();
        for (MessagePayload message : payload.messages()) {
            if (message == null) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "messages 元素不能为空");
            }
            messages.add(new ChatMessage(message.role(), message.content()));
        }
        boolean stream = Boolean.TRUE.equals(payload.stream());
        double temperature = payload.temperature() == null ? 0.7d : payload.temperature();
        int maxTokens = payload.maxTokens() == null ? 1024 : payload.maxTokens();
        LlmRequest request = new LlmRequest(apiKey, payload.model(), payload.scene(), messages, temperature,
                maxTokens, stream, null, traceId, Map.of());

        if (stream) {
            writeStreamResponse(request, response);
            return;
        }
        LlmResponse result = gateway.chat(request);
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        JsonUtils.mapper().writeValue(response.getOutputStream(), nonStreamBody(result));
        response.flushBuffer();
    }

    private void writeStreamResponse(LlmRequest request, HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_OK);
        response.setContentType("text/event-stream");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Cache-Control", "no-cache");
        OutputStream outputStream = response.getOutputStream();
        String completionId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "");
        try {
            LlmResponse result = gateway.stream(request,
                    chunk -> writeChunkSafely(outputStream, chunkEvent(completionId, request.logicalModel(), chunk)));
            writeData(outputStream, finalChunkEvent(completionId, request.logicalModel(), result));
            writeRaw(outputStream, "data: [DONE]\n\n");
            outputStream.flush();
        } catch (HarnessException e) {
            try {
                writeData(outputStream, errorEvent(e));
                writeRaw(outputStream, "data: [DONE]\n\n");
                outputStream.flush();
            } catch (IOException ignored) {
                // 下游连接已断开，无法再写入错误事件
            }
        } catch (UncheckedIOException e) {
            // 下游连接断开，提前终止流式输出
        }
    }

    private static void writeChunkSafely(OutputStream outputStream, String payload) {
        try {
            writeData(outputStream, payload);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeData(OutputStream outputStream, String payload) throws IOException {
        writeRaw(outputStream, "data: " + payload + "\n\n");
    }

    private static void writeRaw(OutputStream outputStream, String text) throws IOException {
        outputStream.write(text.getBytes(StandardCharsets.UTF_8));
        outputStream.flush();
    }

    private Map<String, Object> nonStreamBody(LlmResponse response) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", "chatcmpl-" + UUID.randomUUID().toString().replace("-", ""));
        body.put("object", "chat.completion");
        body.put("model", response.logicalModel());
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", response.content());
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", response.finishReason());
        body.put("choices", List.of(choice));
        body.put("usage", usageBody(response));
        body.put("x_harness", harnessBody(response));
        body.put("metering", meteringBody(response));
        return body;
    }

    private String chunkEvent(String completionId, String logicalModel, String chunk) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", completionId);
        body.put("object", "chat.completion.chunk");
        body.put("model", logicalModel);
        Map<String, Object> delta = new LinkedHashMap<>();
        delta.put("content", chunk);
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", delta);
        body.put("choices", List.of(choice));
        return JsonUtils.toJson(body);
    }

    private String finalChunkEvent(String completionId, String logicalModel, LlmResponse response) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", completionId);
        body.put("object", "chat.completion.chunk");
        body.put("model", logicalModel);
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", Map.of());
        choice.put("finish_reason", response.finishReason());
        body.put("choices", List.of(choice));
        body.put("usage", usageBody(response));
        body.put("x_harness", harnessBody(response));
        body.put("metering", meteringBody(response));
        return JsonUtils.toJson(body);
    }

    private String errorEvent(HarnessException exception) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", exception.errorCode().code());
        error.put("errorCode", exception.errorCode().name());
        error.put("message", exception.getMessage() == null ? exception.errorCode().defaultMessage() : exception.getMessage());
        if (!exception.details().isEmpty()) {
            error.put("details", exception.details());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        return JsonUtils.toJson(body);
    }

    private Map<String, Object> usageBody(LlmResponse response) {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("prompt_tokens", response.inputTokens());
        usage.put("completion_tokens", response.outputTokens());
        usage.put("total_tokens", response.totalTokens());
        return usage;
    }

    private Map<String, Object> harnessBody(LlmResponse response) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("logicalModel", response.logicalModel());
        meta.put("actualModel", response.actualModel());
        meta.put("backendId", response.backendId());
        meta.put("cacheHit", response.cacheHit());
        meta.put("degraded", response.degraded());
        if (response.scene() != null && !response.scene().isBlank()) {
            meta.put("scene", response.scene());
        }
        if (response.metadata() != null) {
            response.metadata().forEach((k, v) -> {
                if (k != null && v != null) {
                    meta.put(k, v);
                }
            });
        }
        return meta;
    }

    private Map<String, Object> meteringBody(LlmResponse response) {
        Map<String, Object> metering = new LinkedHashMap<>();
        metering.put("tenantId", response.metadata().get("tenantId"));
        metering.put("logicalModel", response.logicalModel());
        metering.put("actualModel", response.actualModel());
        metering.put("backendId", response.backendId());
        metering.put("inputTokens", response.inputTokens());
        metering.put("outputTokens", response.outputTokens());
        metering.put("totalTokens", response.totalTokens());
        metering.put("cacheHit", response.cacheHit());
        metering.put("degraded", response.degraded());
        Object cost = response.metadata().get("cost");
        metering.put("cost", cost == null ? 0.0d : cost);
        Object savedTokens = response.metadata().get("savedTokens");
        if (savedTokens != null) {
            metering.put("savedTokens", savedTokens);
        }
        return metering;
    }

    private static String extractApiKey(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            return null;
        }
        String trimmed = authorization.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String key = trimmed.substring(7).trim();
            return key.isEmpty() ? null : key;
        }
        return null;
    }
}
