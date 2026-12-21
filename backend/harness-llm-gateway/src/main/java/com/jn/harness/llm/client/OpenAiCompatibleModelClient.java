package com.jn.harness.llm.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.llm.model.ChatMessage;
import com.jn.harness.llm.model.ModelCallRequest;
import com.jn.harness.llm.model.ModelResponse;
import com.jn.harness.llm.model.ToolCall;
import com.jn.harness.llm.model.ToolSpec;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** OpenAI 兼容协议客户端：支持 DeepSeek / Qwen / 自托 SGLang+Triton 的非流式与 SSE 流式调用。 */
public class OpenAiCompatibleModelClient implements ModelClient {

    private final OpenAiCompatibleConfig config;
    private final HttpClient httpClient;

    public OpenAiCompatibleModelClient(OpenAiCompatibleConfig config) {
        if (config == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "OpenAI 兼容客户端配置不能为空");
        }
        this.config = config;
        this.httpClient = HttpClient.newBuilder().connectTimeout(config.timeout()).build();
    }

    public OpenAiCompatibleConfig config() {
        return config;
    }

    @Override
    public ModelResponse chat(ModelCallRequest request) {
        String actualModel = resolveActualModel(request);
        HttpRequest httpRequest = buildHttpRequest(request, actualModel, false);
        try {
            HttpResponse<String> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw upstreamStatusError(request, response.statusCode(), response.body());
            }
            return parseChatResponse(request, response.body(), actualModel);
        } catch (HttpTimeoutException e) {
            throw timeoutError(request);
        } catch (IOException e) {
            throw upstreamIoError(request, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HarnessException(ErrorCode.CANCELLED, "上游模型调用被取消",
                    backendDetails(request));
        }
    }

    @Override
    public ModelResponse stream(ModelCallRequest request, Consumer<String> onChunk) {
        String actualModel = resolveActualModel(request);
        HttpRequest httpRequest = buildHttpRequest(request, actualModel, true);
        StringBuilder content = new StringBuilder();
        String finishReason = "stop";
        int inputTokens = -1;
        int outputTokens = -1;
        try {
            HttpResponse<InputStream> response =
                    httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw upstreamStatusError(request, response.statusCode(), readQuietly(response.body()));
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || !trimmed.startsWith("data:")) {
                        continue;
                    }
                    String payload = trimmed.substring(5).trim();
                    if (payload.isEmpty()) {
                        continue;
                    }
                    if ("[DONE]".equals(payload)) {
                        break;
                    }
                    JsonNode node = JsonUtils.mapper().readTree(payload);
                    JsonNode choices = node.path("choices");
                    if (choices.isArray() && !choices.isEmpty()) {
                        JsonNode first = choices.get(0);
                        String delta = first.path("delta").path("content").asText("");
                        if (!delta.isEmpty()) {
                            content.append(delta);
                            if (onChunk != null) {
                                onChunk.accept(delta);
                            }
                        }
                        String finish = first.path("finish_reason").asText("");
                        if (!finish.isBlank() && !"null".equals(finish)) {
                            finishReason = finish;
                        }
                    }
                    JsonNode usage = node.path("usage");
                    if (!usage.isMissingNode() && !usage.isNull()) {
                        int prompt = usage.path("prompt_tokens").asInt(-1);
                        int completion = usage.path("completion_tokens").asInt(-1);
                        if (prompt >= 0) {
                            inputTokens = prompt;
                        }
                        if (completion >= 0) {
                            outputTokens = completion;
                        }
                    }
                }
            }
            String text = content.toString();
            if (inputTokens < 0) {
                inputTokens = DeterministicStubModelClient.estimateTokens(joinedMessages(request));
            }
            if (outputTokens < 0) {
                outputTokens = DeterministicStubModelClient.estimateTokens(text);
            }
            return new ModelResponse(text, actualModel, inputTokens, outputTokens, finishReason,
                    Map.of("provider", config.provider().name(), "stream", true));
        } catch (HttpTimeoutException e) {
            throw timeoutError(request);
        } catch (HarnessException e) {
            throw e;
        } catch (IOException e) {
            throw upstreamIoError(request, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HarnessException(ErrorCode.CANCELLED, "上游模型流式调用被取消",
                    backendDetails(request));
        }
    }

    private HttpRequest buildHttpRequest(ModelCallRequest request, String actualModel, boolean stream) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", actualModel);
        List<Map<String, Object>> messages = new ArrayList<>();
        for (ChatMessage message : request.messages()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("role", message.role());
            item.put("content", message.content() == null ? "" : message.content());
            if ("assistant".equals(message.role()) && message.hasToolCalls()) {
                List<Map<String, Object>> toolCalls = new ArrayList<>();
                for (ToolCall call : message.toolCalls()) {
                    Map<String, Object> toolCallItem = new LinkedHashMap<>();
                    toolCallItem.put("id", call.id());
                    toolCallItem.put("type", "function");
                    Map<String, Object> function = new LinkedHashMap<>();
                    function.put("name", call.name());
                    function.put("arguments", JsonUtils.toJson(call.arguments()));
                    toolCallItem.put("function", function);
                    toolCalls.add(toolCallItem);
                }
                item.put("tool_calls", toolCalls);
            }
            if ("tool".equals(message.role()) && !message.toolCallId().isBlank()) {
                item.put("tool_call_id", message.toolCallId());
            }
            messages.add(item);
        }
        payload.put("messages", messages);
        if (!request.tools().isEmpty()) {
            List<Map<String, Object>> tools = new ArrayList<>();
            for (ToolSpec tool : request.tools()) {
                Map<String, Object> toolItem = new LinkedHashMap<>();
                toolItem.put("type", "function");
                Map<String, Object> function = new LinkedHashMap<>();
                function.put("name", tool.name());
                function.put("description", tool.description());
                function.put("parameters", tool.parameters());
                toolItem.put("function", function);
                tools.add(toolItem);
            }
            payload.put("tools", tools);
        }
        Double temperature = effectiveTemperature(actualModel, request.temperature());
        if (temperature != null) {
            payload.put("temperature", temperature);
        }
        payload.put("max_tokens", request.maxTokens());
        payload.put("stream", stream);

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(config.chatCompletionsUrl()))
                .timeout(config.timeout())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(payload), StandardCharsets.UTF_8));
        if (!config.apiKey().isBlank()) {
            builder.header("Authorization", "Bearer " + config.apiKey());
        }
        return builder.build();
    }

    private ModelResponse parseChatResponse(ModelCallRequest request, String body, String actualModel) {
        try {
            JsonNode root = JsonUtils.mapper().readTree(body);
            JsonNode choices = root.path("choices");
            JsonNode first = choices.isArray() && !choices.isEmpty() ? choices.get(0) : null;
            JsonNode messageNode = first == null ? null : first.path("message");
            String content = messageNode == null ? "" : messageNode.path("content").asText("");
            if ("null".equals(content)) {
                content = "";
            }
            String finishReason = first == null ? "stop" : first.path("finish_reason").asText("stop");
            if (finishReason == null || finishReason.isBlank() || "null".equals(finishReason)) {
                finishReason = "stop";
            }
            List<ToolCall> toolCalls = parseToolCalls(messageNode);
            JsonNode usage = root.path("usage");
            int inputTokens = usage.path("prompt_tokens")
                    .asInt(DeterministicStubModelClient.estimateTokens(joinedMessages(request)));
            String fallbackOutput = content.isBlank() && !toolCalls.isEmpty()
                    ? JsonUtils.toJson(toolCalls) : content;
            int outputTokens = usage.path("completion_tokens")
                    .asInt(DeterministicStubModelClient.estimateTokens(fallbackOutput));
            String model = root.path("model").asText(actualModel);
            if (model == null || model.isBlank()) {
                model = actualModel;
            }
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("provider", config.provider().name());
            metadata.put("requestedModel", request.actualModel() == null ? actualModel : request.actualModel());
            if (messageNode != null) {
                JsonNode reasoning = messageNode.path("reasoning_content");
                if (!reasoning.isMissingNode() && !reasoning.isNull()) {
                    String reasoningText = reasoning.asText("");
                    if (!reasoningText.isBlank()) {
                        metadata.put("reasoningContentPresent", true);
                        metadata.put("reasoningContentLength", reasoningText.length());
                    }
                }
            }
            return new ModelResponse(content, model, inputTokens, outputTokens, finishReason, metadata, toolCalls);
        } catch (JsonProcessingException e) {
            throw new HarnessException(ErrorCode.MODEL_UPSTREAM_ERROR, "上游模型响应解析失败",
                    backendDetails(request));
        }
    }

    /** 解析 OpenAI 兼容响应中的 message.tool_calls；函数名为空或非法的调用被忽略，参数非 JSON 对象时按空参数处理。 */
    private static List<ToolCall> parseToolCalls(JsonNode messageNode) {
        if (messageNode == null || messageNode.isMissingNode() || messageNode.isNull()) {
            return List.of();
        }
        JsonNode calls = messageNode.path("tool_calls");
        if (!calls.isArray() || calls.isEmpty()) {
            return List.of();
        }
        List<ToolCall> result = new ArrayList<>();
        for (JsonNode call : calls) {
            JsonNode function = call.path("function");
            String name = function.path("name").asText("");
            if (name.isBlank()) {
                continue;
            }
            String id = call.path("id").asText("");
            result.add(new ToolCall(id, name, parseArguments(function.path("arguments"))));
        }
        return result;
    }

    private static Map<String, Object> parseArguments(JsonNode argumentsNode) {
        if (argumentsNode == null || argumentsNode.isMissingNode() || argumentsNode.isNull()) {
            return Map.of();
        }
        if (argumentsNode.isObject()) {
            return JsonUtils.toMap(argumentsNode);
        }
        String raw = argumentsNode.asText("");
        if (raw.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode parsed = JsonUtils.mapper().readTree(raw);
            if (parsed.isObject()) {
                return JsonUtils.toMap(parsed);
            }
        } catch (JsonProcessingException ignored) {
            // 参数非合法 JSON 时按空参数处理，交由工具治理校验
        }
        return Map.of();
    }

    private String resolveActualModel(ModelCallRequest request) {
        if (request != null && request.actualModel() != null && !request.actualModel().isBlank()) {
            return request.actualModel();
        }
        return config.actualModel();
    }

    /** 部分推理模型（如 kimi-k3 系列）仅支持省略 temperature 或取 0.0/1.0，其他取值时省略参数由上游采用默认。 */
    private static Double effectiveTemperature(String actualModel, double temperature) {
        if (actualModel != null && actualModel.toLowerCase(Locale.ROOT).startsWith("kimi-k3")) {
            return temperature == 0.0d || temperature == 1.0d ? temperature : null;
        }
        return temperature;
    }

    private HarnessException upstreamStatusError(ModelCallRequest request, int status, String body) {
        Map<String, Object> details = new LinkedHashMap<>(backendDetails(request));
        details.put("status", status);
        String upstreamMessage = upstreamErrorMessage(body);
        if (!upstreamMessage.isBlank()) {
            details.put("upstreamMessage", upstreamMessage);
        }
        String message = "上游模型返回错误状态: " + status
                + (upstreamMessage.isBlank() ? "" : "（" + upstreamMessage + "）");
        return new HarnessException(ErrorCode.MODEL_UPSTREAM_ERROR, message, details);
    }

    /** 提取并脱敏上游错误信息：优先取 error.message，其次 error/message 文本或原始正文，去除密钥并截断。 */
    private String upstreamErrorMessage(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        String text = body.trim();
        try {
            JsonNode root = JsonUtils.mapper().readTree(text);
            JsonNode errorNode = root.path("error");
            if (errorNode.isObject()) {
                String nested = errorNode.path("message").asText("");
                if (!nested.isBlank()) {
                    text = nested;
                }
            } else if (errorNode.isTextual() && !errorNode.asText().isBlank()) {
                text = errorNode.asText();
            } else {
                String message = root.path("message").asText("");
                if (!message.isBlank()) {
                    text = message;
                }
            }
        } catch (JsonProcessingException ignored) {
            // 非 JSON 错误体按纯文本处理
        }
        text = text.replaceAll("\\s+", " ").trim();
        String apiKey = config.apiKey();
        if (apiKey != null && !apiKey.isBlank()) {
            text = text.replace(apiKey, "***");
        }
        text = text.replaceAll("sk-[A-Za-z0-9_\\-]{6,}", "sk-***");
        if (text.length() > 200) {
            text = text.substring(0, 200) + "...";
        }
        return text;
    }

    private HarnessException timeoutError(ModelCallRequest request) {
        return new HarnessException(ErrorCode.TIMEOUT, "上游模型调用超时", backendDetails(request));
    }

    private HarnessException upstreamIoError(ModelCallRequest request, IOException e) {
        if (Thread.currentThread().isInterrupted()) {
            return new HarnessException(ErrorCode.CANCELLED, "上游模型调用被取消", backendDetails(request));
        }
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return new HarnessException(ErrorCode.MODEL_UPSTREAM_ERROR, "上游模型调用失败: " + message,
                backendDetails(request));
    }

    private Map<String, Object> backendDetails(ModelCallRequest request) {
        String backendId = request == null || request.backendId() == null || request.backendId().isBlank()
                ? "unknown" : request.backendId();
        return Map.of("backendId", backendId, "provider", config.provider().name());
    }

    private static String joinedMessages(ModelCallRequest request) {
        StringBuilder sb = new StringBuilder();
        if (request != null && request.messages() != null) {
            for (ChatMessage message : request.messages()) {
                sb.append(message.role()).append(':').append(message.content()).append('\n');
            }
        }
        return sb.toString();
    }

    private static String readQuietly(InputStream errorStream) {
        try (InputStream ignored = errorStream) {
            byte[] bytes = ignored.readNBytes(4096);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // 错误响应体仅用于释放连接并提取错误信息，读取失败无需处理
            return "";
        }
    }
}
