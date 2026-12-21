package com.jn.harness.app.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.app.web.TraceFilter;
import com.jn.harness.llm.auth.VirtualKey;
import com.jn.harness.llm.auth.VirtualKeyService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAI 兼容网关入口 /v1/chat/completions 集成测试：校验虚拟 Key 鉴权、非流式与 SSE 流式响应、
 * 结束原因与最终计量，以及未授权访问的统一错误体。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class LlmGatewayEndpointTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private VirtualKeyService virtualKeyService;

    @Test
    void v1ChatCompletionsSupportsNonStreamAndSseStreamWithVirtualKey() throws Exception {
        String tenant = "v1-tenant-" + UUID.randomUUID().toString().substring(0, 8);
        VirtualKey key = virtualKeyService.issue(tenant, Set.of("case-heal"));

        MvcResult nonStream = mockMvc.perform(MockMvcRequestBuilders.post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + key.apiKey())
                        .header(TraceFilter.HEADER_TRACE_ID, "trace-v1-nonstream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "model", "case-heal",
                                "messages", List.of(Map.of("role", "user", "content", "v1 非流式测试 " + tenant))))))
                .andReturn();
        assertEquals(200, nonStream.getResponse().getStatus());
        String rawBody = nonStream.getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode body = objectMapper.readTree(rawBody);
        assertTrue(body.path("id").asText().startsWith("chatcmpl-"));
        assertEquals("chat.completion", body.path("object").asText());
        assertEquals("case-heal", body.path("model").asText());
        JsonNode choice = body.path("choices").get(0);
        assertTrue(choice.path("message").path("content").asText().startsWith("[确定性模型桩|"));
        assertEquals("stop", choice.path("finish_reason").asText());
        assertTrue(body.path("usage").path("total_tokens").asInt() > 0);
        assertEquals("case-heal", body.path("x_harness").path("logicalModel").asText());
        assertEquals(tenant, body.path("metering").path("tenantId").asText());

        MvcResult stream = mockMvc.perform(MockMvcRequestBuilders.post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + key.apiKey())
                        .header(TraceFilter.HEADER_TRACE_ID, "trace-v1-stream")
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "model", "case-heal",
                                "stream", true,
                                "messages", List.of(Map.of("role", "user", "content", "v1 流式测试 " + tenant))))))
                .andReturn();
        assertEquals(200, stream.getResponse().getStatus());
        assertTrue(stream.getResponse().getContentType().startsWith("text/event-stream"));
        String sse = stream.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(sse.contains("chat.completion.chunk"));
        assertTrue(sse.contains("data: [DONE]"));

        List<JsonNode> events = new ArrayList<>();
        for (String line : sse.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("data: ") && !"data: [DONE]".equals(trimmed)) {
                events.add(objectMapper.readTree(trimmed.substring("data: ".length())));
            }
        }
        assertTrue(events.size() > 2, "流式响应应包含多个内容片段与结束片段");
        StringBuilder content = new StringBuilder();
        JsonNode finalEvent = null;
        for (JsonNode event : events) {
            assertEquals("chat.completion.chunk", event.path("object").asText());
            JsonNode chunkChoice = event.path("choices").get(0);
            content.append(chunkChoice.path("delta").path("content").asText(""));
            if (!chunkChoice.path("finish_reason").asText("").isBlank()) {
                finalEvent = event;
            }
        }
        assertTrue(content.toString().startsWith("[确定性模型桩|"));
        assertNotNull(finalEvent, "流式响应应包含结束片段");
        assertEquals("stop", finalEvent.path("choices").get(0).path("finish_reason").asText());
        assertTrue(finalEvent.path("usage").path("total_tokens").asInt() > 0);
        assertEquals("case-heal", finalEvent.path("x_harness").path("logicalModel").asText());
        assertEquals(tenant, finalEvent.path("metering").path("tenantId").asText());
    }

    @Test
    void v1ChatCompletionsRejectsMissingKeyAndUnauthorizedModelWithUnifiedErrors() throws Exception {
        String tenant = "v1-tenant-" + UUID.randomUUID().toString().substring(0, 8);
        VirtualKey limited = virtualKeyService.issue(tenant, Set.of("case-heal"));

        MvcResult missingKey = mockMvc.perform(MockMvcRequestBuilders.post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "model", "case-heal",
                                "messages", List.of(Map.of("role", "user", "content", "无 Key"))))))
                .andReturn();
        assertEquals(401, missingKey.getResponse().getStatus());
        JsonNode missingBody = objectMapper.readTree(
                missingKey.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals("AUTH_FAILED", missingBody.path("error").path("errorCode").asText());

        MvcResult forbidden = mockMvc.perform(MockMvcRequestBuilders.post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + limited.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "model", "report-gen",
                                "messages", List.of(Map.of("role", "user", "content", "未授权模型"))))))
                .andReturn();
        assertEquals(403, forbidden.getResponse().getStatus());
        JsonNode forbiddenBody = objectMapper.readTree(
                forbidden.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals("FORBIDDEN", forbiddenBody.path("error").path("errorCode").asText());
    }
}
