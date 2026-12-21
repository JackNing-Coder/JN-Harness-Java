package com.jn.harness.protocol.mcp;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** HTTP/SSE MCP 客户端传输：向外部 MCP 服务 POST JSON-RPC 请求，支持 JSON 与 SSE 两种响应体。 */
public class HttpMcpClientTransport implements McpClientTransport {

    private final URI endpoint;
    private final HttpClient client;
    private final Duration requestTimeout;

    public HttpMcpClientTransport(String endpointUrl) {
        this(URI.create(endpointUrl));
    }

    public HttpMcpClientTransport(URI endpoint) {
        this(endpoint, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
                Duration.ofSeconds(5));
    }

    public HttpMcpClientTransport(URI endpoint, HttpClient client, Duration requestTimeout) {
        if (endpoint == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "MCP HTTP 传输缺少外部服务地址");
        }
        this.endpoint = endpoint;
        this.client = client == null ? HttpClient.newHttpClient() : client;
        this.requestTimeout = requestTimeout == null || requestTimeout.isZero() || requestTimeout.isNegative()
                ? Duration.ofSeconds(5) : requestTimeout;
    }

    public URI endpoint() {
        return endpoint;
    }

    @Override
    public String send(String jsonRpcRequest) {
        try {
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(requestTimeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonRpcRequest == null ? "" : jsonRpcRequest))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("endpoint", endpoint.toString());
                details.put("status", status);
                throw new HarnessException(ErrorCode.PROTOCOL_ERROR,
                        "MCP 外部服务返回 HTTP " + status, details);
            }
            String body = response.body() == null ? "" : response.body();
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            if (contentType.toLowerCase().contains("text/event-stream")) {
                return extractSseData(body);
            }
            return body;
        } catch (HarnessException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("endpoint", endpoint.toString());
            throw new HarnessException(ErrorCode.TIMEOUT, "MCP 外部服务调用被中断", details);
        } catch (IOException ex) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("endpoint", endpoint.toString());
            details.put("cause", ex.getClass().getSimpleName());
            if (ex.getMessage() != null) {
                details.put("causeMessage", ex.getMessage());
            }
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR,
                    "MCP 外部服务通信失败: " + (ex.getMessage() == null
                            ? ex.getClass().getSimpleName() : ex.getMessage()), details);
        }
    }

    /** 从 SSE 响应体中提取最后一个事件的 data 负载。 */
    static String extractSseData(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        StringBuilder data = new StringBuilder();
        String lastData = "";
        for (String rawLine : body.replace("\r\n", "\n").split("\n")) {
            String line = rawLine.stripTrailing();
            if (line.isEmpty()) {
                if (data.length() > 0) {
                    lastData = data.toString();
                    data.setLength(0);
                }
                continue;
            }
            if (line.startsWith("data:")) {
                if (data.length() > 0) {
                    data.append('\n');
                }
                data.append(line.substring("data:".length()).stripLeading());
            }
        }
        if (data.length() > 0) {
            lastData = data.toString();
        }
        return lastData.isBlank() ? body.trim() : lastData;
    }
}
