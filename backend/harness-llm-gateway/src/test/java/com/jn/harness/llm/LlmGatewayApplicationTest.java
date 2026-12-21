package com.jn.harness.llm;

import com.jn.harness.llm.auth.VirtualKey;
import com.jn.harness.llm.auth.VirtualKeyService;
import com.jn.harness.llm.metering.MeteringRecord;
import com.jn.harness.llm.metering.MeteringService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = com.jn.harness.llm.standalone.LlmGatewayApplication.class)
@AutoConfigureMockMvc
class LlmGatewayApplicationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private VirtualKeyService keys;

    @Autowired
    private MeteringService metering;

    @Test
    void httpNonStreamCallReturnsMeteringAndSceneRouting() throws Exception {
        VirtualKey key = keys.issue("tenant-http", Set.of("report-gen"));
        String body = """
                {"model":"report-gen","scene":"chapter-summary","temperature":0.2,"max_tokens":256,
                 "messages":[{"role":"user","content":"请总结第一章内容"}]}
                """;
        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + key.apiKey())
                        .header("X-Trace-Id", "trace-http-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.object").value("chat.completion"))
                .andExpect(jsonPath("$.model").value("report-gen"))
                .andExpect(jsonPath("$.choices[0].message.role").value("assistant"))
                .andExpect(jsonPath("$.choices[0].message.content").value(containsString("确定性模型桩")))
                .andExpect(jsonPath("$.choices[0].finish_reason").value("stop"))
                .andExpect(jsonPath("$.usage.total_tokens").value(greaterThan(0)))
                .andExpect(jsonPath("$.x_harness.actualModel").value("qwen2.5-7b-stub"))
                .andExpect(jsonPath("$.x_harness.backendId").value("stub-small"))
                .andExpect(jsonPath("$.x_harness.scene").value("chapter-summary"))
                .andExpect(jsonPath("$.x_harness.sceneMatched").value(true))
                .andExpect(jsonPath("$.x_harness.cacheHit").value(false))
                .andExpect(jsonPath("$.x_harness.tenantId").value("tenant-http"))
                .andExpect(jsonPath("$.x_harness.traceId").value("trace-http-1"))
                .andExpect(jsonPath("$.metering.tenantId").value("tenant-http"))
                .andExpect(jsonPath("$.metering.logicalModel").value("report-gen"))
                .andExpect(jsonPath("$.metering.totalTokens").value(greaterThan(0)))
                .andExpect(jsonPath("$.metering.cost").value(greaterThan(0.0)));

        List<MeteringRecord> records = metering.query("tenant-http", null, null, null);
        assertEquals(1, records.size());
        MeteringRecord record = records.get(0);
        assertEquals("report-gen", record.logicalModel());
        assertEquals("qwen2.5-7b-stub", record.actualModel());
        assertEquals("stub-small", record.backendId());
        assertTrue(record.totalTokens() > 0);
        assertFalse(record.cacheHit());
        assertFalse(record.degraded());
        assertTrue(record.cost() > 0.0);

        // 缺少 Authorization 头时支持请求体 apiKey 兜底
        VirtualKey bodyKey = keys.issue("tenant-body-key", Set.of("case-heal"));
        String bodyKeyBody = """
                {"model":"case-heal","apiKey":"%s",
                 "messages":[{"role":"user","content":"请求体 Key 兜底测试"}]}
                """.formatted(bodyKey.apiKey());
        mockMvc.perform(post("/v1/chat/completions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bodyKeyBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("case-heal"))
                .andExpect(jsonPath("$.x_harness.actualModel").value("deepseek-chat-stub"))
                .andExpect(jsonPath("$.metering.tenantId").value("tenant-body-key"));
    }

    @Test
    void httpNonStreamSecondIdenticalQueryHitsSemanticCache() throws Exception {
        VirtualKey key = keys.issue("tenant-cache", Set.of("report-gen"));
        String body = """
                {"model":"report-gen","messages":[{"role":"user","content":"重复查询语义缓存测试"}]}
                """;
        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + key.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.x_harness.actualModel").value("qwen2.5-72b-stub"))
                .andExpect(jsonPath("$.x_harness.cacheHit").value(false))
                .andExpect(jsonPath("$.usage.total_tokens").value(greaterThan(0)));

        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + key.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.x_harness.cacheHit").value(true))
                .andExpect(jsonPath("$.x_harness.actualModel").value("qwen2.5-72b-stub"))
                .andExpect(jsonPath("$.usage.total_tokens").value(0))
                .andExpect(jsonPath("$.metering.cost").value(0.0))
                .andExpect(jsonPath("$.metering.savedTokens").value(greaterThan(0)));

        List<MeteringRecord> records = metering.query("tenant-cache", null, null, null);
        assertEquals(2, records.size());
        assertFalse(records.get(0).cacheHit());
        assertTrue(records.get(1).cacheHit());
        assertEquals(0.0d, records.get(1).cost(), 1e-9);
        assertTrue(records.get(1).savedTokens() > 0);
    }

    @Test
    void httpStreamTransmitsChunksAndFinalMetering() throws Exception {
        VirtualKey key = keys.issue("tenant-stream", Set.of("rag-chat"));
        String body = """
                {"model":"rag-chat","scene":"faq","stream":true,
                 "messages":[{"role":"user","content":"差旅报销政策是什么"}]}
                """;
        MvcResult result = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + key.apiKey())
                        .header("X-Trace-Id", "trace-stream-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        assertTrue(result.getResponse().getContentType().startsWith("text/event-stream"));
        String content = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertTrue(content.contains("chat.completion.chunk"));
        assertTrue(content.contains("\"delta\""));
        assertTrue(content.contains("\"content\""));
        assertTrue(content.contains("\"usage\""));
        assertTrue(content.contains("\"metering\""));
        assertTrue(content.contains("\"total_tokens\""));
        assertTrue(content.contains("\"qwen2.5-7b-stub\""));
        assertTrue(content.contains("\"tenant-stream\""));
        assertTrue(content.trim().endsWith("data: [DONE]"));
        long dataEvents = content.lines().filter(line -> line.startsWith("data: ")).count();
        assertTrue(dataEvents >= 3, "至少应包含分片事件、最终计量事件与 [DONE]");

        List<MeteringRecord> records = metering.query("tenant-stream", null, null, null);
        assertEquals(1, records.size());
        MeteringRecord record = records.get(0);
        assertEquals("rag-chat", record.logicalModel());
        assertEquals("qwen2.5-7b-stub", record.actualModel());
        assertEquals("stub-small", record.backendId());
        assertTrue(record.totalTokens() > 0);
        assertFalse(record.cacheHit());
    }

    @Test
    void httpReturnsRecognizableErrorCodes() throws Exception {
        String payload = """
                {"model":"rag-chat","messages":[{"role":"user","content":"你好"}]}
                """;
        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer invalid-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value(40101))
                .andExpect(jsonPath("$.error.errorCode").value("AUTH_FAILED"))
                .andExpect(jsonPath("$.error.message").value("虚拟 Key 无效或已停用"));

        VirtualKey restricted = keys.issue("tenant-error", Set.of("report-gen"));
        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + restricted.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value(40301))
                .andExpect(jsonPath("$.error.errorCode").value("FORBIDDEN"));

        VirtualKey allModels = keys.issue("tenant-error", Set.of("*"));
        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + allModels.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"unknown-model","messages":[{"role":"user","content":"你好"}]}
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value(40400))
                .andExpect(jsonPath("$.error.errorCode").value("NOT_FOUND"));

        mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + allModels.apiKey())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"model":"rag-chat","messages":[]}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value(40001))
                .andExpect(jsonPath("$.error.errorCode").value("VALIDATION_ERROR"));
    }

    @Test
    void httpUnknownPathReturnsNotFoundAndUnsupportedMethodReturnsMethodNotAllowed() throws Exception {
        // 未映射路径：404 NOT_FOUND 统一错误体，不再误报 500 INTERNAL_ERROR
        mockMvc.perform(get("/api/console/llm/models"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value(40400))
                .andExpect(jsonPath("$.error.errorCode").value("NOT_FOUND"))
                .andExpect(jsonPath("$.error.type").value("not_found"))
                .andExpect(jsonPath("$.error.message").value("请求路径不存在"));

        mockMvc.perform(post("/api/console/llm/keys")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value(40400))
                .andExpect(jsonPath("$.error.errorCode").value("NOT_FOUND"));

        // 已映射路径的不支持方法：405 METHOD_NOT_ALLOWED 统一错误体
        mockMvc.perform(get("/v1/chat/completions"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.error.code").value(40500))
                .andExpect(jsonPath("$.error.errorCode").value("METHOD_NOT_ALLOWED"))
                .andExpect(jsonPath("$.error.type").value("method_not_allowed"))
                .andExpect(jsonPath("$.error.message").value("不支持的请求方法: GET"));
    }
}
