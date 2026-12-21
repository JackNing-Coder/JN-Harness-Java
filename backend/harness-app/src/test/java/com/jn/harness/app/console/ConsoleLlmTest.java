package com.jn.harness.app.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.app.web.TraceFilter;
import com.jn.harness.llm.auth.VirtualKey;
import com.jn.harness.llm.auth.VirtualKeyService;
import com.jn.harness.llm.routing.BackendEndpoint;
import com.jn.harness.llm.routing.LogicalModelDefinition;
import com.jn.harness.llm.routing.ModelProvider;
import com.jn.harness.llm.routing.ModelRegistry;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.metrics.MetricsService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LLM 网关控制台集成测试：覆盖概览、虚拟 Key 列表掩码与租户隔离、模型场景映射与后端掩码、
 * 路由解释、语义缓存统计、配额快照与计量查询。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ConsoleLlmTest {

    private static final String BASE = "/api/console/llm";
    private static final String CONSOLE_ACTION = ConsoleRequestContext.CONSOLE_ACTION;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private VirtualKeyService virtualKeyService;

    @Autowired
    private ModelRegistry modelRegistry;

    @Autowired
    private AuditService auditService;

    @Autowired
    private MetricsService metricsService;

    // ------------------------------------------------------------------ 4.1 查询类端点

    @Test
    void overviewExposesCountsCacheQuotaAndTodayMetering() throws Exception {
        String tenant = uniqueTenant("llm-overview");
        virtualKeyService.issue(tenant, Set.of("*"));

        MvcResult result = getCall("/overview", tenant);
        assertEquals(200, result.getResponse().getStatus());
        JsonNode body = json(result);
        assertEquals(tenant, body.path("tenantId").asText());
        assertEquals(1, body.path("keyCount").asInt());
        assertEquals(1, body.path("enabledKeyCount").asInt());
        assertTrue(body.path("logicalModelCount").asInt() >= 6, "应至少注册 6 个内置逻辑模型");
        assertTrue(body.path("backendCount").asInt() >= 4, "应至少注册 4 个内置桩后端");

        JsonNode cache = body.path("cache");
        assertTrue(cache.has("hits"));
        assertTrue(cache.has("misses"));
        assertTrue(cache.has("writes"));
        assertTrue(cache.has("savedCalls"));
        assertTrue(cache.has("savedTokens"));
        assertTrue(cache.has("hitRate"));
        assertTrue(cache.has("totalEntries"));
        assertEquals(0.9, cache.path("threshold").asDouble(), 1e-9);

        JsonNode quota = body.path("quota");
        assertEquals(tenant, quota.path("tenantId").asText());
        assertEquals(60L, quota.path("rpmLimit").asLong());
        assertEquals(0L, quota.path("rpmUsed").asLong());
        assertEquals(60L, quota.path("rpmRemaining").asLong());
        assertEquals(1_000_000L, quota.path("monthlyTokenLimit").asLong());
        assertEquals(0L, quota.path("usedTokens").asLong());
        assertEquals(60_000L, quota.path("windowMillis").asLong());

        JsonNode metering = body.path("metering");
        assertEquals(tenant, metering.path("tenantId").asText());
        assertEquals(0L, metering.path("calls").asLong());
        assertEquals(0L, metering.path("totalTokens").asLong());
        assertEquals(0L, metering.path("savedTokens").asLong());
        assertTrue(metering.path("byModel").isObject());
    }

    @Test
    void keyListMasksApiKeyAndFiltersByTenant() throws Exception {
        String tenant = uniqueTenant("llm-keys");
        String otherTenant = uniqueTenant("llm-keys-other");
        VirtualKey key = virtualKeyService.issue(tenant, Set.of("report-gen"));
        String expectedMask = key.apiKey().substring(0, 8) + "…"
                + key.apiKey().substring(key.apiKey().length() - 4);

        MvcResult result = getCall("/keys", tenant);
        assertEquals(200, result.getResponse().getStatus());
        String rawBody = raw(result);
        JsonNode body = objectMapper.readTree(rawBody);
        assertEquals(1, body.path("total").asInt());
        JsonNode items = body.path("items");
        assertEquals(1, items.size());
        JsonNode item = items.get(0);
        assertEquals(key.keyId(), item.path("keyId").asText());
        assertEquals(tenant, item.path("tenantId").asText());
        assertEquals(expectedMask, item.path("maskedKey").asText());
        assertEquals(1, item.path("allowedLogicalModels").size());
        assertEquals("report-gen", item.path("allowedLogicalModels").get(0).asText());
        assertTrue(item.path("enabled").asBoolean());
        assertFalse(item.path("createdAt").asText().isBlank());
        assertFalse(item.has("apiKey"), "列表不得包含 apiKey 字段");
        assertFalse(rawBody.contains(key.apiKey()), "列表不得包含 apiKey 明文");
        assertFalse(rawBody.contains("\"apiKey\""));

        MvcResult otherResult = getCall("/keys", otherTenant);
        assertEquals(200, otherResult.getResponse().getStatus());
        JsonNode otherBody = json(otherResult);
        assertEquals(0, otherBody.path("total").asInt());
        assertEquals(0, otherBody.path("items").size());
    }

    @Test
    void modelsExposeLogicalModelSceneMappingAndMaskedBackendKeys() throws Exception {
        String tenant = uniqueTenant("llm-models");
        String secretKey = "sk-backend-secret-654321";
        modelRegistry.registerBackend(new BackendEndpoint("console-secret-backend", ModelProvider.DEEPSEEK, null,
                "deepseek-chat", secretKey, 0.002, 0.008));
        modelRegistry.registerLogicalModel(LogicalModelDefinition.of("console-secret-model", "console-secret-backend")
                .withSemanticCacheEnabled(false));
        String expectedMask = secretKey.substring(0, 8) + "…" + secretKey.substring(secretKey.length() - 4);

        MvcResult result = getCall("/models", tenant);
        assertEquals(200, result.getResponse().getStatus());
        String rawBody = raw(result);
        assertFalse(rawBody.contains(secretKey), "模型视图不得返回后端 apiKey 明文");
        assertFalse(rawBody.contains("\"apiKey\""), "后端密钥只能以 maskedApiKey 字段返回");
        JsonNode body = objectMapper.readTree(rawBody);

        JsonNode backends = body.path("backends");
        assertTrue(backends.isArray());
        JsonNode stubSmall = findByField(backends, "backendId", "stub-small");
        assertNotNull(stubSmall, "应包含 stub-small 桩后端");
        assertEquals("LOCAL_STUB", stubSmall.path("provider").asText());
        assertEquals("qwen2.5-7b-stub", stubSmall.path("actualModel").asText());
        assertEquals("", stubSmall.path("maskedApiKey").asText());
        assertFalse(stubSmall.has("apiKey"));

        JsonNode secretBackend = findByField(backends, "backendId", "console-secret-backend");
        assertNotNull(secretBackend, "应包含新注册后端");
        assertEquals("DEEPSEEK", secretBackend.path("provider").asText());
        assertEquals(expectedMask, secretBackend.path("maskedApiKey").asText());
        assertEquals(0.002, secretBackend.path("inputPricePer1k").asDouble(), 1e-9);
        assertEquals(0.008, secretBackend.path("outputPricePer1k").asDouble(), 1e-9);

        JsonNode models = body.path("logicalModels");
        assertTrue(models.isArray());
        JsonNode reportGen = findByField(models, "logicalModel", "report-gen");
        assertNotNull(reportGen, "应包含 report-gen 逻辑模型");
        assertEquals("stub-large", reportGen.path("defaultBackendId").asText());
        assertEquals("stub-small", reportGen.path("sceneBackends").path("chapter-summary").asText());
        assertEquals("stub-large", reportGen.path("sceneBackends").path("report-draft").asText());
        assertEquals("stub-fallback", reportGen.path("fallbackBackendId").asText());
        assertTrue(reportGen.path("semanticCacheEnabled").asBoolean());

        JsonNode ragChat = findByField(models, "logicalModel", "rag-chat");
        assertNotNull(ragChat, "应包含 rag-chat 逻辑模型");
        assertEquals("stub-chat", ragChat.path("defaultBackendId").asText());
        assertEquals("stub-small", ragChat.path("sceneBackends").path("faq").asText());
        assertEquals("stub-fallback", ragChat.path("fallbackBackendId").asText());
        assertTrue(ragChat.path("semanticCacheEnabled").asBoolean());

        JsonNode customerFollowup = findByField(models, "logicalModel", "customer-followup");
        assertNotNull(customerFollowup, "应包含 customer-followup 逻辑模型");
        assertEquals("stub-chat", customerFollowup.path("defaultBackendId").asText());
        assertFalse(customerFollowup.path("semanticCacheEnabled").asBoolean());
        for (String name : List.of("stress-orchestration", "defect-triage", "case-heal", "console-secret-model")) {
            assertNotNull(findByField(models, "logicalModel", name), "缺少逻辑模型: " + name);
        }
    }

    @Test
    void routeExplainResolvesSceneBackendFallbackAndValidatesInput() throws Exception {
        String tenant = uniqueTenant("llm-route");
        String secretKey = "sk-route-secret-abcdef";
        modelRegistry.registerBackend(new BackendEndpoint("console-route-secret-backend", ModelProvider.QWEN, null,
                "qwen-route-model", secretKey, 0.004, 0.012));
        modelRegistry.registerLogicalModel(
                LogicalModelDefinition.of("console-route-secret-model", "console-route-secret-backend"));

        MvcResult chapterResult = postJson("/route/explain", tenant, null,
                Map.of("logicalModel", "report-gen", "scene", "chapter-summary"));
        assertEquals(200, chapterResult.getResponse().getStatus());
        JsonNode chapter = json(chapterResult);
        assertEquals("report-gen", chapter.path("logicalModel").asText());
        assertEquals("chapter-summary", chapter.path("scene").asText());
        assertTrue(chapter.path("sceneMatched").asBoolean(), "chapter-summary 应命中场景分流");
        assertEquals("stub-small", chapter.path("backend").path("backendId").asText());
        assertEquals("qwen2.5-7b-stub", chapter.path("backend").path("actualModel").asText());
        assertFalse(chapter.path("backend").has("apiKey"));
        assertEquals("stub-fallback", chapter.path("fallbackBackend").path("backendId").asText());
        assertEquals("stub-small", chapter.path("sceneBackends").path("chapter-summary").asText());
        assertEquals("stub-large", chapter.path("sceneBackends").path("report-draft").asText());

        MvcResult draftResult = postJson("/route/explain", tenant, null,
                Map.of("logicalModel", "report-gen", "scene", "report-draft"));
        assertEquals(200, draftResult.getResponse().getStatus());
        JsonNode draft = json(draftResult);
        assertTrue(draft.path("sceneMatched").asBoolean());
        assertEquals("stub-large", draft.path("backend").path("backendId").asText());
        assertEquals("qwen2.5-72b-stub", draft.path("backend").path("actualModel").asText());

        MvcResult unknownSceneResult = postJson("/route/explain", tenant, null,
                Map.of("logicalModel", "report-gen", "scene", "unknown-scene"));
        assertEquals(200, unknownSceneResult.getResponse().getStatus());
        JsonNode unknownScene = json(unknownSceneResult);
        assertFalse(unknownScene.path("sceneMatched").asBoolean(), "未知场景应回退默认后端");
        assertEquals("stub-large", unknownScene.path("backend").path("backendId").asText());
        assertEquals("stub-fallback", unknownScene.path("fallbackBackend").path("backendId").asText());

        MvcResult secretResult = postJson("/route/explain", tenant, null,
                Map.of("logicalModel", "console-route-secret-model"));
        assertEquals(200, secretResult.getResponse().getStatus());
        String secretRaw = raw(secretResult);
        assertFalse(secretRaw.contains(secretKey), "路由解释不得返回后端密钥明文");
        JsonNode secretBody = objectMapper.readTree(secretRaw);
        assertEquals("console-route-secret-backend", secretBody.path("backend").path("backendId").asText());
        assertEquals(secretKey.substring(0, 8) + "…" + secretKey.substring(secretKey.length() - 4),
                secretBody.path("backend").path("maskedApiKey").asText());
        assertTrue(secretBody.path("fallbackBackend").isMissingNode(), "未配置降级后端时不应返回 fallbackBackend");

        MvcResult unknownModelResult = postJson("/route/explain", tenant, null,
                Map.of("logicalModel", "no-such-model"));
        assertEquals(404, unknownModelResult.getResponse().getStatus());
        assertError(unknownModelResult, 40400, "NOT_FOUND");

        MvcResult emptyBodyResult = postJson("/route/explain", tenant, null, Map.of());
        assertEquals(400, emptyBodyResult.getResponse().getStatus());
        assertError(emptyBodyResult, 40001, "VALIDATION_ERROR");
    }

    @Test
    void cacheQuotaAndMeteringEndpointsExposeExpectedFields() throws Exception {
        String tenant = uniqueTenant("llm-stats");

        MvcResult cacheResult = getCall("/cache/stats", tenant);
        assertEquals(200, cacheResult.getResponse().getStatus());
        JsonNode cache = json(cacheResult);
        assertTrue(cache.has("hits"));
        assertTrue(cache.has("misses"));
        assertTrue(cache.has("writes"));
        assertTrue(cache.has("savedCalls"));
        assertTrue(cache.has("savedTokens"));
        assertTrue(cache.has("hitRate"));
        assertTrue(cache.has("totalEntries"));
        assertEquals(0.9, cache.path("threshold").asDouble(), 1e-9);
        double hitRate = cache.path("hitRate").asDouble();
        assertTrue(hitRate >= 0.0d && hitRate <= 1.0d, "命中率应在 0 到 1 之间");
        assertTrue(cache.path("totalEntries").asInt() >= 0);

        MvcResult quotaResult = getCall("/quotas", tenant);
        assertEquals(200, quotaResult.getResponse().getStatus());
        JsonNode quota = json(quotaResult);
        assertEquals(tenant, quota.path("tenantId").asText());
        assertEquals(60L, quota.path("rpmLimit").asLong());
        assertEquals(0L, quota.path("rpmUsed").asLong());
        assertEquals(60L, quota.path("rpmRemaining").asLong());
        assertEquals(0.0, quota.path("rpmUtilization").asDouble(), 1e-9);
        assertEquals(1_000_000L, quota.path("monthlyTokenLimit").asLong());
        assertEquals(0L, quota.path("usedTokens").asLong());
        assertEquals(1_000_000L, quota.path("monthlyTokensRemaining").asLong());
        assertEquals(0.0, quota.path("tokenUtilization").asDouble(), 1e-9);
        assertEquals(60_000L, quota.path("windowMillis").asLong());

        MvcResult meteringResult = getCall("/metering?limit=5", tenant);
        assertEquals(200, meteringResult.getResponse().getStatus());
        JsonNode metering = json(meteringResult);
        assertEquals(0, metering.path("totalRecords").asInt());
        assertTrue(metering.path("records").isArray());
        assertEquals(0, metering.path("records").size());
        JsonNode summary = metering.path("summary");
        assertEquals(tenant, summary.path("tenantId").asText());
        assertEquals(0L, summary.path("calls").asLong());
        assertEquals(0L, summary.path("cacheHits").asLong());
        assertTrue(summary.path("byModel").isObject());

        MvcResult badFromResult = getCall("/metering?from=not-a-time", tenant);
        assertEquals(400, badFromResult.getResponse().getStatus());
        assertError(badFromResult, 40001, "VALIDATION_ERROR");

        MvcResult badLimitResult = getCall("/metering?limit=0", tenant);
        assertEquals(400, badLimitResult.getResponse().getStatus());
        assertError(badLimitResult, 40001, "VALIDATION_ERROR");

        MvcResult missingTenantResult = mockMvc.perform(MockMvcRequestBuilders.get(BASE + "/overview")).andReturn();
        assertEquals(400, missingTenantResult.getResponse().getStatus());
        assertError(missingTenantResult, 40001, "VALIDATION_ERROR");
    }

    // ------------------------------------------------------------------ 4.2 签发 / 停用启用 / 对话

    @Test
    void keyIssueReturnsPlaintextOnceAndDisableEnableControlAccess() throws Exception {
        String tenant = uniqueTenant("llm-issue");
        String otherTenant = uniqueTenant("llm-issue-other");

        MvcResult issueResult = postJson("/keys", tenant, null, Map.of("allowedLogicalModels", List.of("report-gen")));
        assertEquals(200, issueResult.getResponse().getStatus());
        String issueRaw = raw(issueResult);
        JsonNode issued = objectMapper.readTree(issueRaw);
        String keyId = issued.path("keyId").asText();
        String apiKey = issued.path("apiKey").asText();
        assertFalse(keyId.isBlank());
        assertEquals(tenant, issued.path("tenantId").asText());
        assertTrue(apiKey.startsWith("sk-harness-" + tenant + "-"), "明文 Key 应带租户前缀");
        String expectedMask = apiKey.substring(0, 8) + "…" + apiKey.substring(apiKey.length() - 4);
        assertEquals(expectedMask, issued.path("maskedKey").asText());
        assertNotEquals(apiKey, issued.path("maskedKey").asText());
        assertEquals(1, issued.path("allowedLogicalModels").size());
        assertEquals("report-gen", issued.path("allowedLogicalModels").get(0).asText());
        assertTrue(issued.path("enabled").asBoolean());
        assertFalse(issued.path("createdAt").asText().isBlank());
        assertFalse(issued.path("notice").asText().isBlank(), "签发响应应提示保存明文");

        MvcResult listResult = getCall("/keys", tenant);
        String listRaw = raw(listResult);
        assertFalse(listRaw.contains(apiKey), "Key 列表不得返回明文");
        assertFalse(listRaw.contains("\"apiKey\""), "Key 列表不得包含 apiKey 字段");
        JsonNode listBody = objectMapper.readTree(listRaw);
        JsonNode item = findByField(listBody.path("items"), "keyId", keyId);
        assertNotNull(item, "列表应包含刚签发的 Key");
        assertFalse(item.has("apiKey"));
        assertEquals(expectedMask, item.path("maskedKey").asText());

        MvcResult crossDisable = postJson("/keys/" + keyId + "/disable", otherTenant, null, null);
        assertEquals(404, crossDisable.getResponse().getStatus());
        assertError(crossDisable, 40400, "NOT_FOUND");
        assertTrue(virtualKeyService.findByKeyId(keyId).orElseThrow().enabled(), "跨租户停用不得生效");

        MvcResult disableResult = postJson("/keys/" + keyId + "/disable", tenant, null, null);
        assertEquals(200, disableResult.getResponse().getStatus());
        String disableRaw = raw(disableResult);
        assertFalse(disableRaw.contains(apiKey), "停用响应不得返回明文");
        JsonNode disabled = objectMapper.readTree(disableRaw);
        assertEquals(keyId, disabled.path("keyId").asText());
        assertFalse(disabled.path("enabled").asBoolean());
        assertEquals(expectedMask, disabled.path("maskedKey").asText());

        MvcResult enableResult = postJson("/keys/" + keyId + "/enable", tenant, null, null);
        assertEquals(200, enableResult.getResponse().getStatus());
        assertTrue(json(enableResult).path("enabled").asBoolean());

        MvcResult wildcardResult = postJson("/keys", tenant, null, Map.of());
        assertEquals(200, wildcardResult.getResponse().getStatus());
        JsonNode wildcard = json(wildcardResult);
        assertEquals(1, wildcard.path("allowedLogicalModels").size());
        assertEquals("*", wildcard.path("allowedLogicalModels").get(0).asText(), "未限制模型时默认通配符 *");

        MvcResult blankModelResult = postJson("/keys", tenant, null, Map.of("allowedLogicalModels", List.of(" ")));
        assertEquals(400, blankModelResult.getResponse().getStatus());
        assertError(blankModelResult, 40001, "VALIDATION_ERROR");

        List<AuditRecord> tenantAudits = auditService.findAll().stream()
                .filter(r -> tenant.equals(r.tenantId())).toList();
        assertTrue(hasAuditAction(tenantAudits, CONSOLE_ACTION, "llm.key.issue", keyId), "签发应写审计");
        assertTrue(hasAuditAction(tenantAudits, CONSOLE_ACTION, "llm.key.disable", keyId), "停用应写审计");
        assertTrue(hasAuditAction(tenantAudits, CONSOLE_ACTION, "llm.key.enable", keyId), "启用应写审计");
        tenantAudits.forEach(record -> {
            assertFalse(record.summary() != null && record.summary().contains(apiKey), "审计摘要不得包含明文");
            record.detail().values().forEach(value -> assertFalse(String.valueOf(value).contains(apiKey),
                    "审计明细不得包含明文 apiKey"));
        });
    }

    @Test
    void restrictedKeyChatRoutesToSceneBackendAndRecordsMetering() throws Exception {
        String tenant = uniqueTenant("llm-chat");
        String otherTenant = uniqueTenant("llm-chat-other");
        JsonNode issued = objectMapper.readTree(raw(postJson("/keys", tenant, null,
                Map.of("allowedLogicalModels", List.of("report-gen")))));
        String keyId = issued.path("keyId").asText();
        String apiKey = issued.path("apiKey").asText();
        String traceId = "trace-llm-chat-" + uniqueSuffix();

        Map<String, Object> chapterBody = Map.of(
                "keyId", keyId,
                "logicalModel", "report-gen",
                "scene", "chapter-summary",
                "messages", List.of(Map.of("role", "user", "content", "请总结季度经营报告第一章")));
        MvcResult chapterResult = postJson("/chat", tenant, traceId, chapterBody);
        assertEquals(200, chapterResult.getResponse().getStatus());
        String chapterRaw = raw(chapterResult);
        assertFalse(chapterRaw.contains(apiKey), "对话响应不得回显 apiKey");
        JsonNode chapter = objectMapper.readTree(chapterRaw);
        assertTrue(chapter.path("id").asText().startsWith("chatcmpl-"));
        assertEquals("chat.completion", chapter.path("object").asText());
        assertEquals("report-gen", chapter.path("model").asText());
        assertEquals("stop", chapter.path("finishReason").asText());
        String content = chapter.path("content").asText();
        assertTrue(content.contains("确定性模型桩"), "应返回确定性模型桩回复");
        assertTrue(content.contains("qwen2.5-7b-stub"), "chapter-summary 场景应路由到 stub-small");

        JsonNode usage = chapter.path("usage");
        long promptTokens = usage.path("prompt_tokens").asLong();
        long completionTokens = usage.path("completion_tokens").asLong();
        long totalTokens = usage.path("total_tokens").asLong();
        assertTrue(promptTokens > 0L);
        assertTrue(completionTokens > 0L);
        assertEquals(promptTokens + completionTokens, totalTokens);

        JsonNode harness = chapter.path("x_harness");
        assertEquals("report-gen", harness.path("logicalModel").asText());
        assertEquals("chapter-summary", harness.path("scene").asText());
        assertEquals("qwen2.5-7b-stub", harness.path("actualModel").asText());
        assertEquals("stub-small", harness.path("backendId").asText());
        assertEquals("LOCAL_STUB", harness.path("provider").asText());
        assertTrue(harness.path("sceneMatched").asBoolean());
        assertFalse(harness.path("degraded").asBoolean());
        assertFalse(harness.path("cacheHit").asBoolean());
        assertTrue(harness.path("attempts").asInt() >= 1);
        assertTrue(harness.path("cost").asDouble() > 0.0d);
        assertEquals(traceId, harness.path("traceId").asText());
        assertTrue(harness.path("savedTokens").isMissingNode(), "非缓存命中不应返回 savedTokens");

        JsonNode metering = chapter.path("metering");
        assertEquals(tenant, metering.path("tenantId").asText());
        assertEquals(1L, metering.path("calls").asLong());
        assertEquals(0L, metering.path("cacheHits").asLong());
        assertEquals(totalTokens, metering.path("totalTokens").asLong());
        assertEquals(0L, metering.path("savedTokens").asLong());
        assertTrue(metering.path("totalCost").asDouble() > 0.0d);
        assertEquals(1L, metering.path("byModel").path("report-gen").path("calls").asLong());

        Map<String, Object> draftBody = Map.of(
                "apiKey", apiKey,
                "logicalModel", "report-gen",
                "scene", "report-draft",
                "messages", List.of(Map.of("role", "user", "content", "请生成季度经营报告第二章草稿")));
        MvcResult draftResult = postJson("/chat", tenant, null, draftBody);
        assertEquals(200, draftResult.getResponse().getStatus());
        JsonNode draft = json(draftResult);
        assertEquals("stub-large", draft.path("x_harness").path("backendId").asText());
        assertEquals("qwen2.5-72b-stub", draft.path("x_harness").path("actualModel").asText());
        assertTrue(draft.path("x_harness").path("sceneMatched").asBoolean());
        assertEquals(2L, draft.path("metering").path("calls").asLong());
        assertEquals(2L, draft.path("metering").path("byModel").path("report-gen").path("calls").asLong());

        MvcResult crossKeyId = postJson("/chat", otherTenant, null, chapterBody);
        assertEquals(404, crossKeyId.getResponse().getStatus());
        assertError(crossKeyId, 40400, "NOT_FOUND");

        Map<String, Object> crossApiKeyBody = Map.of(
                "apiKey", apiKey,
                "logicalModel", "report-gen",
                "messages", List.of(Map.of("role", "user", "content", "跨租户调用")));
        MvcResult crossApiKey = postJson("/chat", otherTenant, null, crossApiKeyBody);
        assertEquals(401, crossApiKey.getResponse().getStatus());
        assertError(crossApiKey, 40101, "AUTH_FAILED");

        Map<String, Object> invalidKeyBody = Map.of(
                "apiKey", "sk-harness-invalid-xxx",
                "logicalModel", "report-gen",
                "messages", List.of(Map.of("role", "user", "content", "无效 Key")));
        MvcResult invalidKey = postJson("/chat", tenant, null, invalidKeyBody);
        assertEquals(401, invalidKey.getResponse().getStatus());
        assertError(invalidKey, 40101, "AUTH_FAILED");

        Map<String, Object> missingKeyBody = Map.of(
                "logicalModel", "report-gen",
                "messages", List.of(Map.of("role", "user", "content", "缺少 Key")));
        MvcResult missingKey = postJson("/chat", tenant, null, missingKeyBody);
        assertEquals(400, missingKey.getResponse().getStatus());
        assertError(missingKey, 40001, "VALIDATION_ERROR");

        Map<String, Object> missingMessagesBody = Map.of("keyId", keyId, "logicalModel", "report-gen");
        MvcResult missingMessages = postJson("/chat", tenant, null, missingMessagesBody);
        assertEquals(400, missingMessages.getResponse().getStatus());
        assertError(missingMessages, 40001, "VALIDATION_ERROR");

        Map<String, Object> forbiddenBody = Map.of(
                "keyId", keyId,
                "logicalModel", "rag-chat",
                "messages", List.of(Map.of("role", "user", "content", "越权模型")));
        MvcResult forbidden = postJson("/chat", tenant, null, forbiddenBody);
        assertEquals(403, forbidden.getResponse().getStatus());
        assertError(forbidden, 40301, "FORBIDDEN");

        List<AuditRecord> tenantAudits = auditService.findAll().stream()
                .filter(r -> tenant.equals(r.tenantId())).toList();
        assertTrue(tenantAudits.stream().anyMatch(r -> AuditService.CATEGORY_MODEL_CALL.equals(r.category())),
                "网关应写入 MODEL_CALL 审计");
        assertTrue(tenantAudits.stream().anyMatch(r -> CONSOLE_ACTION.equals(r.category())
                && "llm.chat".equals(String.valueOf(r.detail().get("action")))
                && Boolean.TRUE.equals(r.detail().get("success"))), "成功对话应写 CONSOLE_ACTION 审计");
        assertTrue(tenantAudits.stream().anyMatch(r -> CONSOLE_ACTION.equals(r.category())
                && "llm.chat".equals(String.valueOf(r.detail().get("action")))
                && Boolean.FALSE.equals(r.detail().get("success"))
                && "FORBIDDEN".equals(String.valueOf(r.detail().get("errorCode")))), "失败对话应记录失败审计");
        tenantAudits.forEach(record -> {
            assertFalse(record.summary() != null && record.summary().contains(apiKey), "审计摘要不得包含明文");
            record.detail().values().forEach(value -> assertFalse(String.valueOf(value).contains(apiKey),
                    "审计明细不得包含明文 apiKey"));
        });

        long modelCalls = metricsService.aggregate(tenant, null, null).modelCalls();
        assertTrue(modelCalls >= 2L, "指标应记录至少 2 次模型调用");
    }

    @Test
    void disabledKeyChatFailsWithAuthError() throws Exception {
        String tenant = uniqueTenant("llm-disabled");
        JsonNode issued = objectMapper.readTree(raw(postJson("/keys", tenant, null,
                Map.of("allowedLogicalModels", List.of("report-gen")))));
        String keyId = issued.path("keyId").asText();
        String apiKey = issued.path("apiKey").asText();

        MvcResult disableResult = postJson("/keys/" + keyId + "/disable", tenant, null, null);
        assertEquals(200, disableResult.getResponse().getStatus());
        assertFalse(json(disableResult).path("enabled").asBoolean());

        Map<String, Object> byKeyId = Map.of(
                "keyId", keyId,
                "logicalModel", "report-gen",
                "scene", "chapter-summary",
                "messages", List.of(Map.of("role", "user", "content", "停用后调用")));
        MvcResult keyIdCall = postJson("/chat", tenant, null, byKeyId);
        assertEquals(401, keyIdCall.getResponse().getStatus());
        assertError(keyIdCall, 40101, "AUTH_FAILED");

        Map<String, Object> byApiKey = Map.of(
                "apiKey", apiKey,
                "logicalModel", "report-gen",
                "messages", List.of(Map.of("role", "user", "content", "停用后调用")));
        MvcResult apiKeyCall = postJson("/chat", tenant, null, byApiKey);
        assertEquals(401, apiKeyCall.getResponse().getStatus());
        assertError(apiKeyCall, 40101, "AUTH_FAILED");

        MvcResult meteringResult = getCall("/metering", tenant);
        assertEquals(200, meteringResult.getResponse().getStatus());
        assertEquals(0, json(meteringResult).path("totalRecords").asInt(), "停用 Key 不得触发模型调用");

        MvcResult enableResult = postJson("/keys/" + keyId + "/enable", tenant, null, null);
        assertEquals(200, enableResult.getResponse().getStatus());
        assertTrue(json(enableResult).path("enabled").asBoolean());

        MvcResult enabledCall = postJson("/chat", tenant, null, byKeyId);
        assertEquals(200, enabledCall.getResponse().getStatus());
        JsonNode enabledChat = json(enabledCall);
        assertEquals("stub-small", enabledChat.path("x_harness").path("backendId").asText());
        assertFalse(enabledChat.path("x_harness").path("cacheHit").asBoolean());
        assertEquals(1L, enabledChat.path("metering").path("calls").asLong());
    }

    @Test
    void identicalChatTwiceHitsSemanticCacheAndIncreasesSavedTokens() throws Exception {
        String tenant = uniqueTenant("llm-cache");
        JsonNode issued = objectMapper.readTree(raw(postJson("/keys", tenant, null,
                Map.of("allowedLogicalModels", List.of("report-gen")))));
        String keyId = issued.path("keyId").asText();

        JsonNode cacheBefore = json(getCall("/cache/stats", tenant));
        long beforeHits = cacheBefore.path("hits").asLong();
        long beforeSavedCalls = cacheBefore.path("savedCalls").asLong();
        long beforeSavedTokens = cacheBefore.path("savedTokens").asLong();
        int beforeEntries = cacheBefore.path("totalEntries").asInt();

        Map<String, Object> chatBody = Map.of(
                "keyId", keyId,
                "logicalModel", "report-gen",
                "scene", "report-draft",
                "messages", List.of(Map.of("role", "user", "content", "语义缓存命中演示输入")));

        MvcResult firstResult = postJson("/chat", tenant, null, chatBody);
        assertEquals(200, firstResult.getResponse().getStatus());
        JsonNode first = json(firstResult);
        assertFalse(first.path("x_harness").path("cacheHit").asBoolean());
        assertEquals("stub-large", first.path("x_harness").path("backendId").asText());
        assertTrue(first.path("x_harness").path("sceneMatched").asBoolean());
        long firstTokens = first.path("usage").path("total_tokens").asLong();
        assertTrue(firstTokens > 0L);
        assertEquals(1L, first.path("metering").path("calls").asLong());
        assertEquals(0L, first.path("metering").path("cacheHits").asLong());
        assertEquals(0L, first.path("metering").path("savedTokens").asLong());

        MvcResult secondResult = postJson("/chat", tenant, null, chatBody);
        assertEquals(200, secondResult.getResponse().getStatus());
        JsonNode second = json(secondResult);
        assertEquals(first.path("content").asText(), second.path("content").asText(), "缓存命中应返回相同内容");
        JsonNode secondHarness = second.path("x_harness");
        assertTrue(secondHarness.path("cacheHit").asBoolean(), "相同输入第二次调用应命中语义缓存");
        assertEquals("stub-large", secondHarness.path("backendId").asText());
        assertEquals("qwen2.5-72b-stub", secondHarness.path("actualModel").asText());
        assertTrue(secondHarness.path("sceneMatched").asBoolean());
        assertEquals(0, secondHarness.path("attempts").asInt(), "缓存命中不执行上游尝试");
        assertEquals(0.0d, secondHarness.path("cost").asDouble(), 1e-9);
        assertEquals(firstTokens, secondHarness.path("savedTokens").asLong());
        assertEquals(0L, second.path("usage").path("prompt_tokens").asLong());
        assertEquals(0L, second.path("usage").path("completion_tokens").asLong());
        assertEquals(0L, second.path("usage").path("total_tokens").asLong());
        assertEquals(2L, second.path("metering").path("calls").asLong());
        assertEquals(1L, second.path("metering").path("cacheHits").asLong());
        assertEquals(firstTokens, second.path("metering").path("savedTokens").asLong());

        JsonNode cacheAfter = json(getCall("/cache/stats", tenant));
        assertEquals(beforeHits + 1L, cacheAfter.path("hits").asLong());
        assertEquals(beforeSavedCalls + 1L, cacheAfter.path("savedCalls").asLong());
        assertEquals(beforeSavedTokens + firstTokens, cacheAfter.path("savedTokens").asLong());
        assertEquals(beforeEntries + 1, cacheAfter.path("totalEntries").asInt());

        MvcResult meteringResult = getCall("/metering?limit=10", tenant);
        assertEquals(200, meteringResult.getResponse().getStatus());
        JsonNode metering = json(meteringResult);
        assertEquals(2, metering.path("totalRecords").asInt());
        JsonNode summary = metering.path("summary");
        assertEquals(2L, summary.path("calls").asLong());
        assertEquals(1L, summary.path("cacheHits").asLong());
        assertEquals(firstTokens, summary.path("savedTokens").asLong());
        JsonNode records = metering.path("records");
        assertEquals(2, records.size());
        assertTrue(records.get(0).path("cacheHit").asBoolean(), "最新记录在前且为缓存命中");
        assertEquals(firstTokens, records.get(0).path("savedTokens").asLong());
        assertEquals(0L, records.get(0).path("inputTokens").asLong());
        assertEquals(0L, records.get(0).path("outputTokens").asLong());
        assertFalse(records.get(1).path("cacheHit").asBoolean());
        assertEquals(firstTokens, records.get(1).path("totalTokens").asLong());

        JsonNode quota = json(getCall("/quotas", tenant));
        assertEquals(2L, quota.path("rpmUsed").asLong());
        assertEquals(58L, quota.path("rpmRemaining").asLong());
        assertEquals(firstTokens, quota.path("usedTokens").asLong());
        assertTrue(quota.path("rpmUtilization").asDouble() > 0.0d);
        assertTrue(quota.path("tokenUtilization").asDouble() > 0.0d);
    }

    // ------------------------------------------------------------------ 辅助方法

    private MvcResult getCall(String path, String tenantId) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.get(BASE + path)
                        .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                        .header(TraceFilter.HEADER_USER_ID, "console-user"))
                .andReturn();
    }

    private MvcResult postJson(String path, String tenantId, String traceId, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.post(BASE + path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-user")
                .contentType(MediaType.APPLICATION_JSON);
        if (traceId != null) {
            builder.header(TraceFilter.HEADER_TRACE_ID, traceId);
        }
        if (body != null) {
            builder.content(objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(builder).andReturn();
    }

    private String raw(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(raw(result));
    }

    private void assertError(MvcResult result, int code, String errorCode) throws Exception {
        JsonNode error = json(result).path("error");
        assertEquals(code, error.path("code").asInt());
        assertEquals(errorCode, error.path("errorCode").asText());
    }

    private static JsonNode findByField(JsonNode items, String field, String value) {
        if (items == null || !items.isArray()) {
            return null;
        }
        for (JsonNode item : items) {
            if (value.equals(item.path(field).asText())) {
                return item;
            }
        }
        return null;
    }

    private static boolean hasAuditAction(List<AuditRecord> audits, String category, String action, String keyId) {
        return audits.stream().anyMatch(record ->
                category.equals(record.category())
                        && action.equals(String.valueOf(record.detail().get("action")))
                        && keyId.equals(String.valueOf(record.detail().get("keyId"))));
    }

    private static String uniqueTenant(String prefix) {
        return prefix + "-" + uniqueSuffix();
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
