package com.jn.harness.app.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.app.console.service.ConsoleLlmModeService;
import com.jn.harness.app.console.service.ConsoleLlmModeStore;
import com.jn.harness.app.console.service.ConsoleModelConfigStore;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.app.web.TraceFilter;
import com.jn.harness.llm.LlmGatewayService;
import com.jn.harness.llm.resilience.ResilientModelInvoker;
import com.jn.harness.llm.routing.BackendEndpoint;
import com.jn.harness.llm.routing.LogicalModelDefinition;
import com.jn.harness.llm.routing.ModelRegistry;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 平台默认调用模式控制台集成测试：覆盖默认读取与首次启动默认、切换到 openai-compatible 后平台默认调用
 * 命中 platform-remote 且语义缓存清空、无效/停用/local-stub/跨租户校验拒绝、切回 stub 还原并注销、
 * 配置停用/删除/改为 local-stub 自动回退以及重启后模式保留与损坏文件回退。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConsoleLlmModeTest {

    private static final String MODE_PATH = "/api/console/llm/mode";
    private static final String CONFIG_PATH = "/api/console/llm/model-configs";
    private static final String CHAT_PATH = "/api/console/llm/chat";
    private static final String CONSOLE_ACTION = ConsoleRequestContext.CONSOLE_ACTION;
    private static final Path CONFIG_FILE = Path.of(System.getProperty("java.io.tmpdir"), "jn-harness-test",
            "console-model-configs-mode-" + UUID.randomUUID() + ".json");
    private static final Path MODE_FILE = Path.of(System.getProperty("java.io.tmpdir"), "jn-harness-test",
            "console-llm-mode-" + UUID.randomUUID() + ".json");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("harness.console.model-config-file", CONFIG_FILE::toString);
        registry.add("harness.console.llm-mode-file", MODE_FILE::toString);
    }

    @AfterAll
    static void cleanup() throws IOException {
        Files.deleteIfExists(CONFIG_FILE);
        Files.deleteIfExists(MODE_FILE);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private Environment environment;

    @Autowired
    private LlmGatewayService gateway;

    @Autowired
    private ModelRegistry modelRegistry;

    @Autowired
    private ResilientModelInvoker resilientModelInvoker;

    @Autowired
    private AuditService auditService;

    @Autowired
    private ConsoleModelConfigStore configStore;

    @Autowired
    private ConsoleLlmModeStore modeStore;

    @Autowired
    private ConsoleLlmModeService modeService;

    // ------------------------------------------------------------------ 1. 默认读取与首次启动默认

    @Test
    @Order(1)
    void defaultModeReadsStubAndFirstStartDefaultComesFromConfig() throws Exception {
        assertFalse(Files.exists(MODE_FILE), "初始不应存在模式持久化文件");
        String tenant = uniqueTenant("mode-default");

        MvcResult result = getCall(MODE_PATH, tenant);
        assertEquals(200, result.getResponse().getStatus());
        String raw = raw(result);
        assertFalse(raw.contains("apiKey"), "模式响应不得包含 apiKey 字段");
        JsonNode body = objectMapper.readTree(raw);
        assertEquals("stub", body.path("mode").asText());
        assertAbsent(body, "platformModelConfigId");
        assertAbsent(body, "platformModelConfigName");
        assertAbsent(body, "updatedAt");

        assertEquals("stub", environment.getProperty("harness.llm.mode"),
                "local profile 首次启动默认模式应为 stub");
        assertEquals("stub-large", modelRegistry.logicalModel("report-gen").orElseThrow().defaultBackendId());
        assertTrue(modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).isEmpty(),
                "stub 模式下不应注册 platform-remote 后端");
        assertTrue(modeService.current().mode().equals("stub"));
    }

    // ------------------------------------------------------------------ 2. 切换 openai-compatible 与平台默认调用

    @Test
    @Order(2)
    void switchToOpenaiCompatibleRebindsPlatformModelsRoutesRemoteAndClearsCache() throws Exception {
        String tenant = uniqueTenant("mode-remote");
        String apiKey = "sk-platform-secret-2468";
        AtomicReference<String> authorization = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String payload = "{\"id\":\"chatcmpl-platform\",\"object\":\"chat.completion\",\"model\":\"qwen-platform\","
                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"平台远端回复内容\"},"
                    + "\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":6,\"total_tokens\":18}}";
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            JsonNode created = json(postJson(CONFIG_PATH, tenant, Map.of(
                    "name", "平台远端模型",
                    "provider", "sglang-triton",
                    "baseUrl", baseUrl,
                    "model", "qwen-platform",
                    "apiKey", apiKey,
                    "enabled", true)));
            String configId = created.path("configId").asText();
            String keyId = issueKey(tenant);

            // 先以 stub 模式调用一次，写入语义缓存
            Map<String, Object> stubChat = Map.of(
                    "keyId", keyId,
                    "logicalModel", "report-gen",
                    "scene", "report-draft",
                    "messages", List.of(Map.of("role", "user", "content", "平台默认模式缓存测试")));
            MvcResult stubResult = postJson(CHAT_PATH, tenant, stubChat);
            assertEquals(200, stubResult.getResponse().getStatus());
            assertEquals("stub-large", json(stubResult).path("x_harness").path("backendId").asText());
            assertTrue(gateway.cache().totalEntries() > 0, "stub 调用后应写入语义缓存");

            MvcResult updateResult = putJson(MODE_PATH, tenant,
                    Map.of("mode", "openai-compatible", "platformModelConfigId", configId));
            assertEquals(200, updateResult.getResponse().getStatus());
            String updateRaw = raw(updateResult);
            assertFalse(updateRaw.contains(apiKey), "模式响应不得包含明文 apiKey");
            assertFalse(updateRaw.contains("\"apiKey\""), "模式响应不得包含 apiKey 字段");
            JsonNode updated = objectMapper.readTree(updateRaw);
            assertEquals("openai-compatible", updated.path("mode").asText());
            assertEquals(configId, updated.path("platformModelConfigId").asText());
            assertEquals("平台远端模型", updated.path("platformModelConfigName").asText());
            assertFalse(updated.path("updatedAt").asText().isBlank(), "切换后应记录 updatedAt");

            BackendEndpoint backend = modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).orElseThrow();
            assertEquals("SGLANG_TRITON", backend.provider().name());
            assertEquals(baseUrl, backend.baseUrl());
            assertEquals("qwen-platform", backend.actualModel());
            assertEquals(apiKey, backend.apiKey());
            assertEquals(0d, backend.inputPricePer1k());
            assertEquals(0d, backend.outputPricePer1k());

            assertAllBuiltinsBoundTo(ModelRegistry.PLATFORM_REMOTE_BACKEND);
            assertEquals(0, gateway.cache().totalEntries(), "切换模式后应清空语义缓存");

            authorization.set(null);
            MvcResult remoteResult = postJson(CHAT_PATH, tenant, stubChat);
            assertEquals(200, remoteResult.getResponse().getStatus());
            JsonNode remote = json(remoteResult);
            JsonNode harness = remote.path("x_harness");
            assertEquals(ModelRegistry.PLATFORM_REMOTE_BACKEND, harness.path("backendId").asText());
            assertEquals("qwen-platform", harness.path("actualModel").asText());
            assertEquals("SGLANG_TRITON", harness.path("provider").asText());
            assertFalse(harness.path("cacheHit").asBoolean(), "切换清空后首次调用不应命中旧缓存");
            assertFalse(harness.path("degraded").asBoolean());
            assertTrue(harness.path("sceneMatched").asBoolean(), "重绑后应保留原场景映射");
            assertEquals("平台远端回复内容", remote.path("content").asText());
            assertNotNull(authorization.get(), "远端调用应携带 Authorization 头");
            assertTrue(authorization.get().contains("Bearer " + apiKey), "远端调用应携带 Bearer Key");

            MvcResult ragResult = postJson(CHAT_PATH, tenant, Map.of(
                    "keyId", keyId,
                    "logicalModel", "rag-chat",
                    "scene", "faq",
                    "messages", List.of(Map.of("role", "user", "content", "FAQ 场景平台远端调用"))));
            assertEquals(200, ragResult.getResponse().getStatus());
            JsonNode ragHarness = json(ragResult).path("x_harness");
            assertEquals(ModelRegistry.PLATFORM_REMOTE_BACKEND, ragHarness.path("backendId").asText());
            assertTrue(ragHarness.path("sceneMatched").asBoolean());

            List<AuditRecord> tenantAudits = tenantAudits(tenant);
            assertTrue(tenantAudits.stream().anyMatch(record ->
                            CONSOLE_ACTION.equals(record.category())
                                    && ConsoleLlmModeService.ACTION_CHANGED.equals(
                                            String.valueOf(record.detail().get("action")))
                                    && "stub".equals(String.valueOf(record.detail().get("fromMode")))
                                    && "openai-compatible".equals(String.valueOf(record.detail().get("toMode")))
                                    && configId.equals(String.valueOf(record.detail().get("platformModelConfigId")))),
                    "手动切换应写 LLM_MODE_CHANGED 审计");
            assertNoSecret(tenantAudits, apiKey);

            String persisted = Files.readString(MODE_FILE, StandardCharsets.UTF_8);
            assertTrue(persisted.contains("openai-compatible"), "模式文件应记录 openai-compatible");
            assertTrue(persisted.contains(configId), "模式文件应记录所选配置标识");
            assertFalse(persisted.contains(apiKey), "模式文件不得包含明文 apiKey");
        } finally {
            server.stop(0);
        }
    }

    // ------------------------------------------------------------------ 3. 校验与拒绝

    @Test
    @Order(3)
    void invalidDisabledLocalStubAndCrossTenantSelectionsAreRejected() throws Exception {
        String tenant = uniqueTenant("mode-validate");
        String otherTenant = uniqueTenant("mode-validate-other");
        assertEquals(200, putJson(MODE_PATH, tenant, Map.of("mode", "stub")).getResponse().getStatus());

        String localId = json(postJson(CONFIG_PATH, tenant, Map.of(
                "name", "校验本地桩", "provider", "local-stub", "model", "local-validate"))).path("configId").asText();
        String disabledId = json(postJson(CONFIG_PATH, tenant, Map.of(
                "name", "校验停用远端", "provider", "deepseek", "model", "deepseek-chat",
                "apiKey", "sk-validate-disabled-0001", "enabled", false))).path("configId").asText();
        String remoteId = json(postJson(CONFIG_PATH, tenant, Map.of(
                "name", "校验可用远端", "provider", "sglang-triton",
                "baseUrl", "http://127.0.0.1:9999/v1", "model", "qwen-validate",
                "apiKey", "sk-validate-remote-0002", "enabled", true))).path("configId").asText();
        String otherTenantId = json(postJson(CONFIG_PATH, otherTenant, Map.of(
                "name", "他租户远端", "provider", "deepseek", "model", "deepseek-chat",
                "apiKey", "sk-validate-other-0003", "enabled", true))).path("configId").asText();

        assertValidationError(putJson(MODE_PATH, tenant, Map.of("mode", "remote")), 400, 40001);
        assertValidationError(putJson(MODE_PATH, tenant, null), 400, 40001);
        assertValidationError(putJson(MODE_PATH, tenant, Map.of("mode", "openai-compatible")), 400, 40001);
        assertValidationError(putJson(MODE_PATH, tenant,
                Map.of("mode", "openai-compatible", "platformModelConfigId", "missing-config")), 404, 40400);
        assertValidationError(putJson(MODE_PATH, tenant,
                Map.of("mode", "openai-compatible", "platformModelConfigId", localId)), 400, 40001);
        assertValidationError(putJson(MODE_PATH, tenant,
                Map.of("mode", "openai-compatible", "platformModelConfigId", disabledId)), 400, 40001);
        assertValidationError(putJson(MODE_PATH, tenant,
                Map.of("mode", "openai-compatible", "platformModelConfigId", otherTenantId)), 404, 40400);

        assertValidationError(putJson(MODE_PATH, tenant,
                Map.of("mode", "stub", "platformModelConfigId", "missing-config")), 404, 40400);
        assertValidationError(putJson(MODE_PATH, tenant,
                Map.of("mode", "stub", "platformModelConfigId", localId)), 400, 40001);
        assertValidationError(putJson(MODE_PATH, tenant,
                Map.of("mode", "stub", "platformModelConfigId", disabledId)), 400, 40001);
        assertValidationError(putJson(MODE_PATH, tenant,
                Map.of("mode", "stub", "platformModelConfigId", otherTenantId)), 404, 40400);

        JsonNode unchanged = json(getCall(MODE_PATH, tenant));
        assertEquals("stub", unchanged.path("mode").asText(), "校验失败后模式应保持 stub");
        assertAbsent(unchanged, "platformModelConfigId");
        assertTrue(modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).isEmpty());

        // stub 可提供合法 ID 作为下次切回预选
        MvcResult stubWithId = putJson(MODE_PATH, tenant,
                Map.of("mode", "stub", "platformModelConfigId", remoteId));
        assertEquals(200, stubWithId.getResponse().getStatus());
        JsonNode preselected = json(stubWithId);
        assertEquals("stub", preselected.path("mode").asText());
        assertEquals(remoteId, preselected.path("platformModelConfigId").asText());
        assertEquals("校验可用远端", preselected.path("platformModelConfigName").asText());

        MvcResult stubWithoutId = putJson(MODE_PATH, tenant, Map.of("mode", "stub"));
        assertEquals(200, stubWithoutId.getResponse().getStatus());
        JsonNode cleared = json(stubWithoutId);
        assertEquals("stub", cleared.path("mode").asText());
        assertAbsent(cleared, "platformModelConfigId");
        assertTrue(modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).isEmpty());
    }

    // ------------------------------------------------------------------ 4. 切回 stub 还原并注销

    @Test
    @Order(4)
    void switchBackToStubRestoresBuiltinRoutesAndUnregistersPlatformRemote() throws Exception {
        String tenant = uniqueTenant("mode-back");
        String configId = json(postJson(CONFIG_PATH, tenant, Map.of(
                "name", "切回测试远端", "provider", "sglang-triton",
                "baseUrl", "http://127.0.0.1:9999/v1", "model", "qwen-back",
                "apiKey", "sk-back-secret-0004", "enabled", true))).path("configId").asText();

        assertEquals(200, putJson(MODE_PATH, tenant,
                Map.of("mode", "openai-compatible", "platformModelConfigId", configId)).getResponse().getStatus());
        assertTrue(modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).isPresent());
        assertEquals(ModelRegistry.PLATFORM_REMOTE_BACKEND,
                modelRegistry.logicalModel("report-gen").orElseThrow().defaultBackendId());

        MvcResult stubResult = putJson(MODE_PATH, tenant, Map.of("mode", "stub"));
        assertEquals(200, stubResult.getResponse().getStatus());
        JsonNode stubMode = json(stubResult);
        assertEquals("stub", stubMode.path("mode").asText());
        assertAbsent(stubMode, "platformModelConfigId");
        assertFalse(stubMode.path("updatedAt").asText().isBlank());

        assertTrue(modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).isEmpty(),
                "切回 stub 应注销 platform-remote 后端");
        assertTrue(resilientModelInvoker.isCircuitOpen(ModelRegistry.PLATFORM_REMOTE_BACKEND)
                == false, "切回 stub 后 platform-remote 不应残留熔断状态");

        LogicalModelDefinition reportGen = modelRegistry.logicalModel("report-gen").orElseThrow();
        assertEquals("stub-large", reportGen.defaultBackendId());
        assertEquals("stub-small", reportGen.sceneBackends().get("chapter-summary"));
        assertEquals("stub-large", reportGen.sceneBackends().get("report-draft"));
        assertEquals("stub-fallback", reportGen.fallbackBackendId());
        assertTrue(reportGen.semanticCacheEnabled());

        LogicalModelDefinition ragChat = modelRegistry.logicalModel("rag-chat").orElseThrow();
        assertEquals("stub-chat", ragChat.defaultBackendId());
        assertEquals("stub-small", ragChat.sceneBackends().get("faq"));
        assertEquals("stub-fallback", ragChat.fallbackBackendId());
        assertTrue(ragChat.semanticCacheEnabled());

        assertStubModel("customer-followup", "stub-chat", false);
        assertStubModel("stress-orchestration", "stub-large", false);
        assertStubModel("defect-triage", "stub-large", false);
        assertStubModel("case-heal", "stub-chat", false);

        String keyId = issueKey(tenant);
        MvcResult chatResult = postJson(CHAT_PATH, tenant, Map.of(
                "keyId", keyId,
                "logicalModel", "report-gen",
                "scene", "report-draft",
                "messages", List.of(Map.of("role", "user", "content", "切回 stub 后的调用"))));
        assertEquals(200, chatResult.getResponse().getStatus());
        JsonNode chat = json(chatResult);
        assertEquals("stub-large", chat.path("x_harness").path("backendId").asText());
        assertEquals("LOCAL_STUB", chat.path("x_harness").path("provider").asText());
        assertTrue(chat.path("content").asText().contains("确定性模型桩"));

        assertTrue(tenantAudits(tenant).stream().anyMatch(record ->
                        CONSOLE_ACTION.equals(record.category())
                                && ConsoleLlmModeService.ACTION_CHANGED.equals(
                                        String.valueOf(record.detail().get("action")))
                                && "openai-compatible".equals(String.valueOf(record.detail().get("fromMode")))
                                && "stub".equals(String.valueOf(record.detail().get("toMode")))),
                "切回 stub 应写 LLM_MODE_CHANGED 审计");
    }

    // ------------------------------------------------------------------ 5. 配置生命周期自动回退

    @Test
    @Order(5)
    void disablingDeletingOrChangingCurrentPlatformConfigToLocalStubFallsBackToStub() throws Exception {
        String tenant = uniqueTenant("mode-fallback");
        String secretA = "sk-fallback-secret-0005";
        String secretB = "sk-fallback-secret-0006";
        String secretD = "sk-fallback-secret-0007";
        assertEquals(200, putJson(MODE_PATH, tenant, Map.of("mode", "stub")).getResponse().getStatus());

        String remoteA = json(postJson(CONFIG_PATH, tenant, Map.of(
                "name", "自动回退远端A", "provider", "sglang-triton",
                "baseUrl", "http://127.0.0.1:9999/v1", "model", "qwen-a",
                "apiKey", secretA, "enabled", true))).path("configId").asText();
        String remoteB = json(postJson(CONFIG_PATH, tenant, Map.of(
                "name", "自动回退远端B", "provider", "sglang-triton",
                "baseUrl", "http://127.0.0.1:9999/v1", "model", "qwen-b",
                "apiKey", secretB, "enabled", true))).path("configId").asText();

        assertEquals(200, putJson(MODE_PATH, tenant,
                Map.of("mode", "openai-compatible", "platformModelConfigId", remoteA))
                .getResponse().getStatus());
        assertEquals("openai-compatible", json(getCall(MODE_PATH, tenant)).path("mode").asText());

        // 停用非当前平台远端配置不触发回退
        assertEquals(200, postJson(CONFIG_PATH + "/" + remoteB + "/disable", tenant, null)
                .getResponse().getStatus());
        JsonNode stillRemote = json(getCall(MODE_PATH, tenant));
        assertEquals("openai-compatible", stillRemote.path("mode").asText());
        assertEquals(remoteA, stillRemote.path("platformModelConfigId").asText());
        assertTrue(modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).isPresent());

        // 停用当前平台远端配置触发回退
        assertEquals(200, postJson(CONFIG_PATH + "/" + remoteA + "/disable", tenant, null)
                .getResponse().getStatus());
        assertFallbackState(tenant);
        assertEquals("stub-large", modelRegistry.logicalModel("report-gen").orElseThrow().defaultBackendId());
        assertTrue(modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).isEmpty());
        assertTrue(hasFallbackAudit(tenant, "CONFIG_DISABLED", remoteA),
                "停用当前配置应写 LLM_MODE_FALLBACK(CONFIG_DISABLED) 审计");

        // 重新启用并切换后删除当前配置触发回退
        assertEquals(200, postJson(CONFIG_PATH + "/" + remoteA + "/enable", tenant, null)
                .getResponse().getStatus());
        assertEquals(200, putJson(MODE_PATH, tenant,
                Map.of("mode", "openai-compatible", "platformModelConfigId", remoteA))
                .getResponse().getStatus());
        assertEquals("openai-compatible", json(getCall(MODE_PATH, tenant)).path("mode").asText());
        assertEquals(200, deleteCall(CONFIG_PATH + "/" + remoteA, tenant).getResponse().getStatus());
        assertFallbackState(tenant);
        assertTrue(hasFallbackAudit(tenant, "CONFIG_DELETED", remoteA),
                "删除当前配置应写 LLM_MODE_FALLBACK(CONFIG_DELETED) 审计");

        // 更新当前配置为 local-stub 触发回退
        String remoteD = json(postJson(CONFIG_PATH, tenant, Map.of(
                "name", "自动回退远端D", "provider", "sglang-triton",
                "baseUrl", "http://127.0.0.1:9999/v1", "model", "qwen-d",
                "apiKey", secretD, "enabled", true))).path("configId").asText();
        assertEquals(200, putJson(MODE_PATH, tenant,
                Map.of("mode", "openai-compatible", "platformModelConfigId", remoteD))
                .getResponse().getStatus());
        assertEquals(200, putJson(CONFIG_PATH + "/" + remoteD, tenant, Map.of(
                "name", "自动回退远端D", "provider", "local-stub", "model", "local-switched",
                "enabled", true)).getResponse().getStatus());
        assertFallbackState(tenant);
        assertTrue(hasFallbackAudit(tenant, "CONFIG_CHANGED_TO_LOCAL_STUB", remoteD),
                "改为 local-stub 应写 LLM_MODE_FALLBACK(CONFIG_CHANGED_TO_LOCAL_STUB) 审计");
        BackendEndpoint switched = modelRegistry.backend("console-user-" + remoteD).orElseThrow();
        assertEquals("LOCAL_STUB", switched.provider().name());
        assertEquals("local-switched", switched.actualModel());

        assertNoSecret(tenantAudits(tenant), secretA);
        assertNoSecret(tenantAudits(tenant), secretB);
        assertNoSecret(tenantAudits(tenant), secretD);
    }

    // ------------------------------------------------------------------ 6. 重启持久化与损坏文件回退

    @Test
    @Order(6)
    void modePersistsAcrossRestartAndInvalidOrCorruptFileFallsBackToStub() throws Exception {
        String tenant = uniqueTenant("mode-restart");
        String apiKey = "sk-restart-secret-0008";
        assertEquals(200, putJson(MODE_PATH, tenant, Map.of("mode", "stub")).getResponse().getStatus());
        String configId = json(postJson(CONFIG_PATH, tenant, Map.of(
                "name", "重启保留远端", "provider", "sglang-triton",
                "baseUrl", "http://127.0.0.1:9999/v1", "model", "qwen-restart",
                "apiKey", apiKey, "enabled", true))).path("configId").asText();
        assertEquals(200, putJson(MODE_PATH, tenant,
                Map.of("mode", "openai-compatible", "platformModelConfigId", configId))
                .getResponse().getStatus());

        String persisted = Files.readString(MODE_FILE, StandardCharsets.UTF_8);
        assertTrue(persisted.contains("openai-compatible"));
        assertTrue(persisted.contains(configId));
        assertFalse(persisted.contains(apiKey), "模式文件不得包含明文 apiKey");

        // 模拟重启：重置内置路由与 platform-remote 后从持久化文件重新应用
        resetBuiltinsToStub();
        assertTrue(modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).isEmpty());
        modeStore.load();
        modeService.applyOnStartup();
        JsonNode restarted = json(getCall(MODE_PATH, tenant));
        assertEquals("openai-compatible", restarted.path("mode").asText(), "重启后应保留模式");
        assertEquals(configId, restarted.path("platformModelConfigId").asText());
        assertEquals("重启保留远端", restarted.path("platformModelConfigName").asText());
        assertEquals(ModelRegistry.PLATFORM_REMOTE_BACKEND,
                modelRegistry.logicalModel("report-gen").orElseThrow().defaultBackendId());
        BackendEndpoint backend = modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).orElseThrow();
        assertEquals("qwen-restart", backend.actualModel());
        assertEquals(apiKey, backend.apiKey());

        // 引用配置不存在时启动回退 stub 并写回 stub
        Files.writeString(MODE_FILE, "{\"mode\":\"openai-compatible\","
                + "\"platformModelConfigId\":\"missing-config\","
                + "\"updatedAt\":\"2026-01-01T00:00:00Z\"}", StandardCharsets.UTF_8);
        modeStore.load();
        modeService.applyOnStartup();
        assertFallbackState(tenant);
        assertEquals("stub-large", modelRegistry.logicalModel("report-gen").orElseThrow().defaultBackendId());
        String rewritten = Files.readString(MODE_FILE, StandardCharsets.UTF_8);
        assertTrue(rewritten.contains("\"stub\""), "启动回退 stub 后应写回模式文件");
        assertFalse(rewritten.contains("missing-config"));
        assertTrue(auditService.findAll().stream().anyMatch(record ->
                        CONSOLE_ACTION.equals(record.category())
                                && ConsoleLlmModeService.ACTION_FALLBACK.equals(
                                        String.valueOf(record.detail().get("action")))
                                && "PLATFORM_CONFIG_NOT_FOUND".equals(
                                        String.valueOf(record.detail().get("reason")))
                                && "missing-config".equals(String.valueOf(record.detail().get("configId")))),
                "启动回退应写 LLM_MODE_FALLBACK 审计");

        // 持久化文件损坏：解析失败按无持久化设置处理，不阻断启动并回退 stub
        Files.writeString(MODE_FILE, "not-json", StandardCharsets.UTF_8);
        modeStore.load();
        modeService.applyOnStartup();
        assertFallbackState(tenant);
        assertEquals("stub-large", modelRegistry.logicalModel("report-gen").orElseThrow().defaultBackendId());

        // 无持久化设置且 harness.llm.mode=openai-compatible 但无可用平台远端配置时回退 stub
        Files.deleteIfExists(MODE_FILE);
        modeStore.load();
        resetBuiltinsToStub();
        ConsoleLlmModeService firstStartRemote = new ConsoleLlmModeService(configStore, modeStore, gateway,
                auditService, "openai-compatible");
        firstStartRemote.applyOnStartup();
        assertEquals("stub", firstStartRemote.current().mode(),
                "无持久化设置且无可用平台远端配置时应回退 stub");
        assertTrue(modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).isEmpty());
        assertEquals("stub-large", modelRegistry.logicalModel("report-gen").orElseThrow().defaultBackendId());
    }

    // ------------------------------------------------------------------ 7. 平台远端配置更新联动

    @Test
    @Order(7)
    void updatingCurrentPlatformConfigRebindsPlatformRemoteAndClearsCache() throws Exception {
        String tenant = uniqueTenant("mode-rebind");
        String secretA = "sk-rebind-secret-1111";
        String secretB = "sk-rebind-secret-2222";
        assertEquals(200, putJson(MODE_PATH, tenant, Map.of("mode", "stub")).getResponse().getStatus());

        List<String> upstreamModels = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        List<String> authorizations = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String model = objectMapper.readTree(body).path("model").asText();
                upstreamModels.add(model);
                authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
                String payload = "{\"id\":\"chatcmpl-rebind\",\"object\":\"chat.completion\",\"model\":\""
                        + model + "\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                        + "\"content\":\"回复来自:" + model + "\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}";
                byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (IOException ignored) {
                // 客户端提前断开无需处理
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            String configId = json(postJson(CONFIG_PATH, tenant, Map.of(
                    "name", "平台联动远端", "provider", "openai-compatible",
                    "baseUrl", baseUrl, "model", "model-a",
                    "apiKey", secretA, "enabled", true))).path("configId").asText();
            assertEquals(200, putJson(MODE_PATH, tenant,
                    Map.of("mode", "openai-compatible", "platformModelConfigId", configId))
                    .getResponse().getStatus());
            assertAllBuiltinsBoundTo(ModelRegistry.PLATFORM_REMOTE_BACKEND);
            assertEquals("model-a", modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND)
                    .orElseThrow().actualModel());

            String keyId = issueKey(tenant);
            Map<String, Object> chatBody = Map.of(
                    "keyId", keyId,
                    "logicalModel", "report-gen",
                    "scene", "report-draft",
                    "messages", List.of(Map.of("role", "user", "content", "平台远端联动缓存测试")));
            JsonNode firstChat = json(postJson(CHAT_PATH, tenant, chatBody));
            assertEquals(ModelRegistry.PLATFORM_REMOTE_BACKEND,
                    firstChat.path("x_harness").path("backendId").asText());
            assertEquals("model-a", firstChat.path("x_harness").path("actualModel").asText());
            assertFalse(firstChat.path("x_harness").path("cacheHit").asBoolean());
            assertEquals("回复来自:model-a", firstChat.path("content").asText());
            assertTrue(gateway.cache().totalEntries() > 0, "首次平台默认调用应写入语义缓存");

            // 更新当前平台远端配置的 model（留空 apiKey 保留原 Key）→ 立即重绑并清空缓存
            Map<String, Object> updateModel = new LinkedHashMap<>();
            updateModel.put("name", "平台联动远端");
            updateModel.put("provider", "openai-compatible");
            updateModel.put("baseUrl", baseUrl);
            updateModel.put("model", "model-b");
            updateModel.put("apiKey", "");
            updateModel.put("enabled", true);
            MvcResult updateModelResult = putJson(CONFIG_PATH + "/" + configId, tenant, updateModel);
            assertEquals(200, updateModelResult.getResponse().getStatus());
            assertFalse(raw(updateModelResult).contains(secretA), "更新响应不得包含明文 apiKey");
            assertEquals("model-b", json(updateModelResult).path("model").asText());

            BackendEndpoint rebound = modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).orElseThrow();
            assertEquals("model-b", rebound.actualModel(), "更新 model 后 platform-remote 应立即切换");
            assertEquals(secretA, rebound.apiKey(), "留空 apiKey 应保留原 Key");
            assertAllBuiltinsBoundTo(ModelRegistry.PLATFORM_REMOTE_BACKEND);
            assertEquals(0, gateway.cache().totalEntries(), "平台远端配置更新后应清空语义缓存");
            assertTrue(tenantAudits(tenant).stream().anyMatch(record ->
                            CONSOLE_ACTION.equals(record.category())
                                    && ConsoleLlmModeService.ACTION_REBOUND.equals(
                                            String.valueOf(record.detail().get("action")))
                                    && configId.equals(String.valueOf(record.detail().get("configId")))
                                    && "model-b".equals(String.valueOf(record.detail().get("model")))),
                    "平台远端配置更新应写 LLM_MODE_REBOUND 审计");

            int callsBeforeSecond = upstreamModels.size();
            MvcResult secondResult = postJson(CHAT_PATH, tenant, chatBody);
            assertEquals(200, secondResult.getResponse().getStatus());
            JsonNode secondChat = json(secondResult);
            assertFalse(secondChat.path("x_harness").path("cacheHit").asBoolean(), "缓存清空后不应命中旧模型答案");
            assertEquals("model-b", secondChat.path("x_harness").path("actualModel").asText());
            assertEquals("回复来自:model-b", secondChat.path("content").asText());
            assertEquals(callsBeforeSecond + 1, upstreamModels.size());
            assertEquals("model-b", upstreamModels.get(upstreamModels.size() - 1));
            assertTrue(gateway.cache().totalEntries() > 0, "更新后新模型调用应重新写入缓存");

            // 轮换 apiKey → 立即重绑、清空缓存，后续调用携带新 Key
            Map<String, Object> updateKey = new LinkedHashMap<>(updateModel);
            updateKey.put("apiKey", secretB);
            MvcResult updateKeyResult = putJson(CONFIG_PATH + "/" + configId, tenant, updateKey);
            assertEquals(200, updateKeyResult.getResponse().getStatus());
            JsonNode updatedKeyBody = json(updateKeyResult);
            assertEquals("sk-r…2222", updatedKeyBody.path("maskedApiKey").asText());
            assertFalse(raw(updateKeyResult).contains(secretB), "更新响应不得包含明文新 apiKey");
            assertEquals(secretB, modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).orElseThrow().apiKey());
            assertEquals(0, gateway.cache().totalEntries(), "轮换 apiKey 后应清空语义缓存");

            MvcResult thirdResult = postJson(CHAT_PATH, tenant, chatBody);
            assertEquals(200, thirdResult.getResponse().getStatus());
            JsonNode thirdChat = json(thirdResult);
            assertFalse(thirdChat.path("x_harness").path("cacheHit").asBoolean());
            assertEquals("回复来自:model-b", thirdChat.path("content").asText());
            assertTrue(authorizations.get(authorizations.size() - 1).contains("Bearer " + secretB),
                    "重绑后调用应携带新 Key");

            // 更新其他配置不应影响当前平台远端路由与缓存
            int cacheBeforeOther = gateway.cache().totalEntries();
            String otherId = json(postJson(CONFIG_PATH, tenant, Map.of(
                    "name", "非当前远端", "provider", "openai-compatible",
                    "baseUrl", baseUrl, "model", "model-other",
                    "apiKey", "sk-other-secret-3333", "enabled", true))).path("configId").asText();
            assertEquals(200, putJson(CONFIG_PATH + "/" + otherId, tenant, Map.of(
                    "name", "非当前远端", "provider", "openai-compatible",
                    "baseUrl", baseUrl, "model", "model-other-2",
                    "apiKey", "", "enabled", true)).getResponse().getStatus());
            assertEquals("model-b", modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND)
                    .orElseThrow().actualModel(), "更新非当前配置不应重绑 platform-remote");
            assertEquals(secretB, modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND)
                    .orElseThrow().apiKey());
            assertEquals(cacheBeforeOther, gateway.cache().totalEntries(), "更新非当前配置不应清空语义缓存");

            // 将当前平台远端配置更新为停用 → 自动回退 stub
            Map<String, Object> disableBody = new LinkedHashMap<>(updateKey);
            disableBody.put("apiKey", "");
            disableBody.put("enabled", false);
            assertEquals(200, putJson(CONFIG_PATH + "/" + configId, tenant, disableBody).getResponse().getStatus());
            assertFallbackState(tenant);
            assertTrue(hasFallbackAudit(tenant, "CONFIG_DISABLED", configId),
                    "更新为停用应写 LLM_MODE_FALLBACK(CONFIG_DISABLED) 审计");
            assertNoSecret(tenantAudits(tenant), secretA);
            assertNoSecret(tenantAudits(tenant), secretB);
        } finally {
            server.stop(0);
        }
    }

    // ------------------------------------------------------------------ 辅助方法

    private MvcResult getCall(String path, String tenantId) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.get(path)
                        .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                        .header(TraceFilter.HEADER_USER_ID, "console-user"))
                .andReturn();
    }

    private MvcResult postJson(String path, String tenantId, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.post(path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-user")
                .contentType(MediaType.APPLICATION_JSON);
        if (body != null) {
            builder.content(objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(builder).andReturn();
    }

    private MvcResult putJson(String path, String tenantId, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.put(path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-user")
                .contentType(MediaType.APPLICATION_JSON);
        if (body != null) {
            builder.content(objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(builder).andReturn();
    }

    private MvcResult deleteCall(String path, String tenantId) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.delete(path)
                        .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                        .header(TraceFilter.HEADER_USER_ID, "console-user"))
                .andReturn();
    }

    private String issueKey(String tenantId) throws Exception {
        MvcResult result = postJson("/api/console/llm/keys", tenantId,
                Map.of("allowedLogicalModels", List.of("*")));
        assertEquals(200, result.getResponse().getStatus());
        return json(result).path("keyId").asText();
    }

    private String raw(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(raw(result));
    }

    private void assertValidationError(MvcResult result, int code, int errorCode) throws Exception {
        assertEquals(code, result.getResponse().getStatus());
        JsonNode error = json(result).path("error");
        assertEquals(errorCode, error.path("code").asInt());
        assertEquals(code == 400 ? "VALIDATION_ERROR" : "NOT_FOUND", error.path("errorCode").asText());
    }

    private void assertAbsent(JsonNode node, String field) {
        JsonNode value = node.path(field);
        assertTrue(value.isMissingNode() || value.isNull(), "字段应缺省或为空: " + field);
    }

    private void assertAllBuiltinsBoundTo(String backendId) {
        List<String> names = List.of("report-gen", "rag-chat", "customer-followup",
                "stress-orchestration", "defect-triage", "case-heal");
        for (String name : names) {
            LogicalModelDefinition definition = modelRegistry.logicalModel(name).orElseThrow();
            assertEquals(backendId, definition.defaultBackendId(), name + " 默认后端应重绑");
            assertEquals(backendId, definition.fallbackBackendId(), name + " 降级后端应重绑");
            definition.sceneBackends().values()
                    .forEach(sceneBackend -> assertEquals(backendId, sceneBackend, name + " 场景后端应重绑"));
        }
        assertTrue(modelRegistry.logicalModel("report-gen").orElseThrow().semanticCacheEnabled());
        assertEquals(2, modelRegistry.logicalModel("report-gen").orElseThrow().sceneBackends().size());
        assertTrue(modelRegistry.logicalModel("rag-chat").orElseThrow().semanticCacheEnabled());
        assertEquals(1, modelRegistry.logicalModel("rag-chat").orElseThrow().sceneBackends().size());
        assertFalse(modelRegistry.logicalModel("customer-followup").orElseThrow().semanticCacheEnabled());
        assertFalse(modelRegistry.logicalModel("stress-orchestration").orElseThrow().semanticCacheEnabled());
        assertFalse(modelRegistry.logicalModel("defect-triage").orElseThrow().semanticCacheEnabled());
        assertFalse(modelRegistry.logicalModel("case-heal").orElseThrow().semanticCacheEnabled());
    }

    private void assertStubModel(String name, String defaultBackend, boolean cacheEnabled) {
        LogicalModelDefinition definition = modelRegistry.logicalModel(name).orElseThrow();
        assertEquals(defaultBackend, definition.defaultBackendId());
        assertEquals("stub-fallback", definition.fallbackBackendId());
        assertTrue(definition.sceneBackends().isEmpty());
        assertEquals(cacheEnabled, definition.semanticCacheEnabled());
    }

    private void assertFallbackState(String tenant) throws Exception {
        JsonNode mode = json(getCall(MODE_PATH, tenant));
        assertEquals("stub", mode.path("mode").asText());
        assertAbsent(mode, "platformModelConfigId");
        assertTrue(modelRegistry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).isEmpty());
    }

    private boolean hasFallbackAudit(String tenant, String reason, String configId) {
        return tenantAudits(tenant).stream().anyMatch(record ->
                CONSOLE_ACTION.equals(record.category())
                        && ConsoleLlmModeService.ACTION_FALLBACK.equals(
                                String.valueOf(record.detail().get("action")))
                        && reason.equals(String.valueOf(record.detail().get("reason")))
                        && configId.equals(String.valueOf(record.detail().get("configId"))));
    }

    private List<AuditRecord> tenantAudits(String tenant) {
        return auditService.findAll().stream()
                .filter(record -> tenant.equals(record.tenantId())).toList();
    }

    private void assertNoSecret(List<AuditRecord> audits, String secret) {
        audits.forEach(record -> {
            assertFalse(record.summary() != null && record.summary().contains(secret), "审计摘要不得包含明文");
            assertFalse(record.detail().containsKey("apiKey"), "审计明细不得包含 apiKey 字段");
            record.detail().values().forEach(value -> assertFalse(String.valueOf(value).contains(secret),
                    "审计明细不得包含明文 apiKey"));
        });
    }

    /** 将 6 个内置逻辑模型重置为原始桩路由，并注销 platform-remote（模拟进程重启后的初始注册状态）。 */
    private void resetBuiltinsToStub() {
        modelRegistry.registerLogicalModel(LogicalModelDefinition.of("report-gen", "stub-large")
                .withScene("chapter-summary", "stub-small")
                .withScene("report-draft", "stub-large")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(true));
        modelRegistry.registerLogicalModel(LogicalModelDefinition.of("rag-chat", "stub-chat")
                .withScene("faq", "stub-small")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(true));
        modelRegistry.registerLogicalModel(LogicalModelDefinition.of("customer-followup", "stub-chat")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(false));
        modelRegistry.registerLogicalModel(LogicalModelDefinition.of("stress-orchestration", "stub-large")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(false));
        modelRegistry.registerLogicalModel(LogicalModelDefinition.of("defect-triage", "stub-large")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(false));
        modelRegistry.registerLogicalModel(LogicalModelDefinition.of("case-heal", "stub-chat")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(false));
        modelRegistry.unregisterBackend(ModelRegistry.PLATFORM_REMOTE_BACKEND);
        resilientModelInvoker.unregisterClient(ModelRegistry.PLATFORM_REMOTE_BACKEND);
    }

    private static String uniqueTenant(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
