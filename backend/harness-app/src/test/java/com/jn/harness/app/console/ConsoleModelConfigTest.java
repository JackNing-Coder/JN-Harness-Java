package com.jn.harness.app.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.app.console.service.ConsoleModelConfigService;
import com.jn.harness.app.console.service.ConsoleModelConfigStore;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.app.web.TraceFilter;
import com.jn.harness.llm.resilience.ResilientModelInvoker;
import com.jn.harness.llm.routing.BackendEndpoint;
import com.jn.harness.llm.routing.ModelRegistry;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用户自定义大模型配置控制台集成测试：覆盖创建与列表掩码、重名冲突、跨租户隔离、
 * 编辑留空保留 Key、Provider 预设与校验、启用路由注册、持久化重载与路由恢复。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ConsoleModelConfigTest {

    private static final String BASE = "/api/console/llm/model-configs";
    private static final String CONSOLE_ACTION = ConsoleRequestContext.CONSOLE_ACTION;
    private static final Path CONFIG_FILE = Path.of(System.getProperty("java.io.tmpdir"), "jn-harness-test",
            "console-model-configs-" + UUID.randomUUID() + ".json");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("harness.console.model-config-file", CONFIG_FILE::toString);
    }

    @AfterAll
    static void cleanup() throws IOException {
        Files.deleteIfExists(CONFIG_FILE);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ModelRegistry modelRegistry;

    @Autowired
    private ResilientModelInvoker resilientModelInvoker;

    @Autowired
    private AuditService auditService;

    @Autowired
    private ConsoleModelConfigStore configStore;

    @Autowired
    private ConsoleModelConfigService configService;

    @Autowired
    private AgentCatalog agentCatalog;

    // ------------------------------------------------------------------ 创建 / 列表 / 掩码 / 审计

    @Test
    void createAndListMaskApiKeyWithoutPlaintext() throws Exception {
        String tenant = uniqueTenant("model-create");
        String apiKey = "sk-deepseek-secret-123456";
        String masked = "sk-d…3456";

        MvcResult createResult = postJson("", tenant, Map.of(
                "name", "deepseek-生产",
                "provider", "deepseek",
                "model", "deepseek-chat",
                "apiKey", apiKey,
                "enabled", true));
        assertEquals(200, createResult.getResponse().getStatus());
        String createRaw = raw(createResult);
        assertFalse(createRaw.contains(apiKey), "创建响应不得包含明文 apiKey");
        assertFalse(createRaw.contains("\"apiKey\""), "创建响应不得包含 apiKey 字段");
        JsonNode created = objectMapper.readTree(createRaw);
        String configId = created.path("configId").asText();
        assertFalse(configId.isBlank());
        assertEquals("deepseek-生产", created.path("name").asText());
        assertEquals("deepseek", created.path("provider").asText());
        assertEquals("https://api.deepseek.com/v1", created.path("baseUrl").asText());
        assertEquals("deepseek-chat", created.path("model").asText());
        assertEquals(masked, created.path("maskedApiKey").asText());
        assertTrue(created.path("hasApiKey").asBoolean());
        assertTrue(created.path("enabled").asBoolean());
        assertEquals("custom:" + tenant + ":" + configId, created.path("logicalModelId").asText());
        assertFalse(created.path("createdAt").asText().isBlank());
        assertFalse(created.path("updatedAt").asText().isBlank());

        MvcResult listResult = getCall("", tenant);
        assertEquals(200, listResult.getResponse().getStatus());
        String listRaw = raw(listResult);
        assertFalse(listRaw.contains(apiKey), "列表不得包含明文 apiKey");
        assertFalse(listRaw.contains("\"apiKey\""), "列表不得包含 apiKey 字段");
        JsonNode list = objectMapper.readTree(listRaw);
        assertEquals(1, list.path("total").asInt());
        JsonNode item = list.path("items").get(0);
        assertEquals(configId, item.path("configId").asText());
        assertEquals(masked, item.path("maskedApiKey").asText());
        assertTrue(item.path("hasApiKey").asBoolean());

        List<AuditRecord> tenantAudits = auditService.findAll().stream()
                .filter(record -> tenant.equals(record.tenantId())).toList();
        assertTrue(tenantAudits.stream().anyMatch(record ->
                        CONSOLE_ACTION.equals(record.category())
                                && "MODEL_CONFIG_CREATED".equals(String.valueOf(record.detail().get("action")))
                                && configId.equals(String.valueOf(record.detail().get("configId")))),
                "创建配置应写 CONSOLE_ACTION 审计");
        tenantAudits.forEach(record -> {
            assertFalse(record.summary() != null && record.summary().contains(apiKey), "审计摘要不得包含明文");
            assertFalse(record.detail().containsKey("apiKey"), "审计明细不得包含 apiKey 字段");
            record.detail().values().forEach(value -> assertFalse(String.valueOf(value).contains(apiKey),
                    "审计明细不得包含明文 apiKey"));
        });

        String persisted = Files.readString(CONFIG_FILE, StandardCharsets.UTF_8);
        assertTrue(persisted.contains(configId), "配置应写入持久化 JSON 文件");
        assertTrue(persisted.contains("deepseek-生产"));
    }

    @Test
    void duplicateNameWithinTenantReturnsConflict() throws Exception {
        String tenant = uniqueTenant("model-dup");
        String otherTenant = uniqueTenant("model-dup-other");
        Map<String, Object> body = Map.of(
                "name", "同名模型",
                "provider", "local-stub",
                "model", "local-demo");

        assertEquals(200, postJson("", tenant, body).getResponse().getStatus());
        MvcResult duplicate = postJson("", tenant, Map.of(
                "name", "同名模型",
                "provider", "local-stub",
                "model", "local-other"));
        assertEquals(409, duplicate.getResponse().getStatus());
        assertError(duplicate, 40900, "CONFLICT");

        MvcResult otherTenantCreate = postJson("", otherTenant, body);
        assertEquals(200, otherTenantCreate.getResponse().getStatus(), "不同租户允许同名配置");
    }

    @Test
    void crossTenantAccessReturnsNotFound() throws Exception {
        String tenant = uniqueTenant("model-cross");
        String otherTenant = uniqueTenant("model-cross-other");
        JsonNode created = json(postJson("", tenant, Map.of(
                "name", "跨租户模型",
                "provider", "local-stub",
                "model", "local-demo")));
        String configId = created.path("configId").asText();

        JsonNode otherList = json(getCall("", otherTenant));
        assertEquals(0, otherList.path("total").asInt(), "列表应按租户隔离");

        MvcResult crossUpdate = putJson("/" + configId, otherTenant, Map.of(
                "name", "篡改名称",
                "provider", "local-stub",
                "model", "local-demo"));
        assertEquals(404, crossUpdate.getResponse().getStatus());
        assertError(crossUpdate, 40400, "NOT_FOUND");

        MvcResult crossDisable = postJson("/" + configId + "/disable", otherTenant, null);
        assertEquals(404, crossDisable.getResponse().getStatus());
        assertError(crossDisable, 40400, "NOT_FOUND");

        MvcResult crossEnable = postJson("/" + configId + "/enable", otherTenant, null);
        assertEquals(404, crossEnable.getResponse().getStatus());
        assertError(crossEnable, 40400, "NOT_FOUND");

        MvcResult crossTest = postJson("/" + configId + "/test", otherTenant, null);
        assertEquals(404, crossTest.getResponse().getStatus());
        assertError(crossTest, 40400, "NOT_FOUND");

        MvcResult crossDelete = deleteJson("/" + configId, otherTenant);
        assertEquals(404, crossDelete.getResponse().getStatus());
        assertError(crossDelete, 40400, "NOT_FOUND");

        JsonNode tenantList = json(getCall("", tenant));
        assertEquals(1, tenantList.path("total").asInt(), "跨租户删除不得生效");
        assertEquals("跨租户模型", tenantList.path("items").get(0).path("name").asText());
    }

    // ------------------------------------------------------------------ 编辑留空保留 Key

    @Test
    void updateWithBlankApiKeyKeepsExistingKey() throws Exception {
        String tenant = uniqueTenant("model-keep");
        String apiKey = "sk-keep-secret-9876";
        String masked = "sk-k…9876";
        JsonNode created = json(postJson("", tenant, Map.of(
                "name", "保留密钥模型",
                "provider", "deepseek",
                "model", "deepseek-chat",
                "apiKey", apiKey)));
        String configId = created.path("configId").asText();

        Map<String, Object> updateBody = new LinkedHashMap<>();
        updateBody.put("name", "保留密钥模型-已编辑");
        updateBody.put("provider", "deepseek");
        updateBody.put("baseUrl", "https://api.deepseek.com/v1");
        updateBody.put("model", "deepseek-reasoner");
        updateBody.put("apiKey", "");
        updateBody.put("enabled", true);
        MvcResult updateResult = putJson("/" + configId, tenant, updateBody);
        assertEquals(200, updateResult.getResponse().getStatus());
        String updateRaw = raw(updateResult);
        assertFalse(updateRaw.contains(apiKey), "更新响应不得包含明文 apiKey");
        JsonNode updated = objectMapper.readTree(updateRaw);
        assertEquals(masked, updated.path("maskedApiKey").asText());
        assertTrue(updated.path("hasApiKey").asBoolean());
        assertEquals("deepseek-reasoner", updated.path("model").asText());
        assertEquals("保留密钥模型-已编辑", updated.path("name").asText());

        String persisted = Files.readString(CONFIG_FILE, StandardCharsets.UTF_8);
        assertTrue(persisted.contains(apiKey), "留空编辑应保留原 apiKey 持久化值");
        BackendEndpoint backend = modelRegistry.backend("console-user-" + configId).orElseThrow();
        assertEquals(apiKey, backend.apiKey(), "路由后端应保留原 apiKey");
        assertEquals("deepseek-reasoner", backend.actualModel());

        MvcResult renameDuplicate = putJson("/" + configId, tenant, Map.of(
                "name", "保留密钥模型-已编辑",
                "provider", "deepseek",
                "model", "deepseek-chat",
                "enabled", true));
        assertEquals(200, renameDuplicate.getResponse().getStatus(), "编辑保留自身名称不应冲突");
    }

    // ------------------------------------------------------------------ local-stub 与校验

    @Test
    void localStubRequiresNoKeyAndUsesDefaultBaseUrl() throws Exception {
        String tenant = uniqueTenant("model-local");
        MvcResult createResult = postJson("", tenant, Map.of(
                "name", "本地桩演示",
                "provider", "local-stub",
                "model", "local-demo"));
        assertEquals(200, createResult.getResponse().getStatus());
        JsonNode created = json(createResult);
        String configId = created.path("configId").asText();
        assertEquals("stub://local", created.path("baseUrl").asText());
        assertEquals("", created.path("maskedApiKey").asText());
        assertFalse(created.path("hasApiKey").asBoolean());
        assertTrue(created.path("enabled").asBoolean(), "未传 enabled 时默认启用");

        String backendId = "console-user-" + configId;
        String logicalModelId = "custom:" + tenant + ":" + configId;
        BackendEndpoint backend = modelRegistry.backend(backendId).orElseThrow();
        assertEquals("LOCAL_STUB", backend.provider().name());
        assertEquals("stub://local", backend.baseUrl());
        assertEquals("local-demo", backend.actualModel());
        assertEquals("", backend.apiKey());
        assertTrue(modelRegistry.logicalModel(logicalModelId).isPresent(), "启用配置应注册逻辑模型");
        assertFalse(modelRegistry.logicalModel(logicalModelId).orElseThrow().semanticCacheEnabled(),
                "自定义逻辑模型应关闭语义缓存");

        MvcResult testResult = postJson("/" + configId + "/test", tenant, null);
        assertEquals(200, testResult.getResponse().getStatus());
        JsonNode testBody = json(testResult);
        assertTrue(testBody.path("ok").asBoolean());
        assertEquals(backendId, testBody.path("backendId").asText());
        assertEquals("local-demo", testBody.path("actualModel").asText());
        assertTrue(testBody.path("durationMs").asLong() >= 0L);

        MvcResult missingKey = postJson("", tenant, Map.of(
                "name", "缺少密钥",
                "provider", "deepseek",
                "model", "deepseek-chat"));
        assertEquals(400, missingKey.getResponse().getStatus());
        assertError(missingKey, 40001, "VALIDATION_ERROR");

        MvcResult openaiMissingBaseUrl = postJson("", tenant, Map.of(
                "name", "缺少地址",
                "provider", "openai-compatible",
                "model", "custom-model",
                "apiKey", "sk-openai-123456"));
        assertEquals(400, openaiMissingBaseUrl.getResponse().getStatus());
        assertError(openaiMissingBaseUrl, 40001, "VALIDATION_ERROR");

        MvcResult unknownProvider = postJson("", tenant, Map.of(
                "name", "未知提供方",
                "provider", "unknown-provider",
                "model", "m"));
        assertEquals(400, unknownProvider.getResponse().getStatus());
        assertError(unknownProvider, 40001, "VALIDATION_ERROR");

        MvcResult badProtocol = postJson("", tenant, Map.of(
                "name", "非法协议",
                "provider", "sglang-triton",
                "baseUrl", "ftp://localhost:8000/v1",
                "model", "qwen",
                "apiKey", "sk-sglang-123456"));
        assertEquals(400, badProtocol.getResponse().getStatus());
        assertError(badProtocol, 40001, "VALIDATION_ERROR");

        MvcResult missingName = postJson("", tenant, Map.of(
                "provider", "local-stub",
                "model", "local-demo"));
        assertEquals(400, missingName.getResponse().getStatus());
        assertError(missingName, 40001, "VALIDATION_ERROR");

        MvcResult missingModel = postJson("", tenant, Map.of(
                "name", "缺少模型",
                "provider", "local-stub"));
        assertEquals(400, missingModel.getResponse().getStatus());
        assertError(missingModel, 40001, "VALIDATION_ERROR");
    }

    // ------------------------------------------------------------------ 持久化重载与路由恢复

    @Test
    void reloadKeepsConfigsAndEnabledStateAndRestoresRoutes() throws Exception {
        String tenant = uniqueTenant("model-reload");
        String apiKey = "sk-reload-secret-2468";
        JsonNode enabledLocal = json(postJson("", tenant, Map.of(
                "name", "重载本地桩",
                "provider", "local-stub",
                "model", "local-reload",
                "enabled", true)));
        JsonNode enabledRemote = json(postJson("", tenant, Map.of(
                "name", "重载远端",
                "provider", "deepseek",
                "model", "deepseek-chat",
                "apiKey", apiKey,
                "enabled", true)));
        JsonNode disabled = json(postJson("", tenant, Map.of(
                "name", "重载停用",
                "provider", "local-stub",
                "model", "local-disabled",
                "enabled", false)));

        String localId = enabledLocal.path("configId").asText();
        String remoteId = enabledRemote.path("configId").asText();
        String disabledId = disabled.path("configId").asText();
        String localBackend = "console-user-" + localId;
        String localLogical = "custom:" + tenant + ":" + localId;
        String remoteBackend = "console-user-" + remoteId;
        String remoteLogical = "custom:" + tenant + ":" + remoteId;
        String disabledBackend = "console-user-" + disabledId;
        String disabledLogical = "custom:" + tenant + ":" + disabledId;
        String remoteMasked = "sk-r…2468";

        assertTrue(modelRegistry.logicalModel(localLogical).isPresent());
        assertTrue(modelRegistry.logicalModel(remoteLogical).isPresent());
        assertTrue(modelRegistry.logicalModel(disabledLogical).isEmpty(), "停用配置不应注册逻辑模型");
        assertTrue(modelRegistry.backend(disabledBackend).isEmpty());

        // 模拟重启：清空内存路由后从持久化文件重新加载并恢复启用路由
        modelRegistry.unregisterLogicalModel(localLogical);
        modelRegistry.unregisterBackend(localBackend);
        resilientModelInvoker.unregisterClient(localBackend);
        modelRegistry.unregisterLogicalModel(remoteLogical);
        modelRegistry.unregisterBackend(remoteBackend);
        resilientModelInvoker.unregisterClient(remoteBackend);
        assertTrue(modelRegistry.logicalModel(localLogical).isEmpty());
        assertTrue(modelRegistry.logicalModel(remoteLogical).isEmpty());

        configStore.load();
        configService.restoreRoutes();

        assertTrue(modelRegistry.logicalModel(localLogical).isPresent(), "重载后应恢复启用本地桩路由");
        assertTrue(modelRegistry.backend(localBackend).isPresent());
        assertEquals("local-reload", modelRegistry.backend(localBackend).orElseThrow().actualModel());
        assertTrue(modelRegistry.logicalModel(remoteLogical).isPresent(), "重载后应恢复启用远端路由");
        assertEquals(apiKey, modelRegistry.backend(remoteBackend).orElseThrow().apiKey(),
                "重载后应保留原始 apiKey");
        assertTrue(modelRegistry.logicalModel(disabledLogical).isEmpty(), "停用配置重载后仍不应注册路由");

        MvcResult listResult = getCall("", tenant);
        assertEquals(200, listResult.getResponse().getStatus());
        String listRaw = raw(listResult);
        assertFalse(listRaw.contains(apiKey), "重载后列表仍不得返回明文 apiKey");
        JsonNode items = objectMapper.readTree(listRaw).path("items");
        assertEquals(3, items.size());
        JsonNode localItem = findByField(items, "configId", localId);
        assertNotNull(localItem);
        assertTrue(localItem.path("enabled").asBoolean());
        assertFalse(localItem.path("hasApiKey").asBoolean());
        JsonNode remoteItem = findByField(items, "configId", remoteId);
        assertNotNull(remoteItem);
        assertTrue(remoteItem.path("enabled").asBoolean());
        assertEquals(remoteMasked, remoteItem.path("maskedApiKey").asText());
        assertTrue(remoteItem.path("hasApiKey").asBoolean());
        JsonNode disabledItem = findByField(items, "configId", disabledId);
        assertNotNull(disabledItem);
        assertFalse(disabledItem.path("enabled").asBoolean(), "重载后停用状态应保留");
    }

    // ------------------------------------------------------------------ 路由调用 / 测试连接 / Agent 覆盖

    @Test
    void enabledConfigRoutesChatAndRejectsAfterDisableOrDelete() throws Exception {
        String tenant = uniqueTenant("model-chat");
        String otherTenant = uniqueTenant("model-chat-other");
        JsonNode created = json(postJson("", tenant, Map.of(
                "name", "对话路由本地桩",
                "provider", "local-stub",
                "model", "local-chat-model")));
        String configId = created.path("configId").asText();
        String logicalModelId = "custom:" + tenant + ":" + configId;
        String backendId = "console-user-" + configId;

        String keyId = issueKey(tenant);
        Map<String, Object> chatBody = Map.of(
                "keyId", keyId,
                "logicalModel", logicalModelId,
                "messages", List.of(Map.of("role", "user", "content", "请验证自定义模型路由")));

        MvcResult chatResult = postAbsolute("/api/console/llm/chat", tenant, chatBody);
        assertEquals(200, chatResult.getResponse().getStatus());
        JsonNode chat = json(chatResult);
        JsonNode harness = chat.path("x_harness");
        assertEquals(logicalModelId, harness.path("logicalModel").asText());
        assertEquals(backendId, harness.path("backendId").asText(), "应命中自定义配置注册的后端");
        assertEquals("local-chat-model", harness.path("actualModel").asText());
        assertEquals("LOCAL_STUB", harness.path("provider").asText());
        assertFalse(harness.path("degraded").asBoolean());
        assertFalse(harness.path("cacheHit").asBoolean());
        assertFalse(harness.path("sceneMatched").asBoolean(), "自定义模型不应命中内置场景映射");
        assertTrue(chat.path("content").asText().contains("确定性模型桩"));

        // 跨租户调用 custom: 逻辑模型返回 FORBIDDEN
        String otherKeyId = issueKey(otherTenant);
        Map<String, Object> crossBody = Map.of(
                "keyId", otherKeyId,
                "logicalModel", logicalModelId,
                "messages", List.of(Map.of("role", "user", "content", "跨租户调用")));
        MvcResult crossResult = postAbsolute("/api/console/llm/chat", otherTenant, crossBody);
        assertEquals(403, crossResult.getResponse().getStatus());
        assertError(crossResult, 40301, "FORBIDDEN");

        // 停用后路由注销，调用被拒
        assertEquals(200, postJson("/" + configId + "/disable", tenant, null).getResponse().getStatus());
        MvcResult disabledChat = postAbsolute("/api/console/llm/chat", tenant, chatBody);
        assertEquals(404, disabledChat.getResponse().getStatus());
        assertError(disabledChat, 40400, "NOT_FOUND");

        // 重新启用后可再次调用
        assertEquals(200, postJson("/" + configId + "/enable", tenant, null).getResponse().getStatus());
        assertEquals(200, postAbsolute("/api/console/llm/chat", tenant, chatBody).getResponse().getStatus());

        // 删除后路由注销，调用被拒
        assertEquals(200, deleteJson("/" + configId, tenant).getResponse().getStatus());
        MvcResult deletedChat = postAbsolute("/api/console/llm/chat", tenant, chatBody);
        assertEquals(404, deletedChat.getResponse().getStatus());
        assertError(deletedChat, 40400, "NOT_FOUND");
    }

    @Test
    void testConnectionFailureSanitizesMessageAndNeverLeaksKey() throws Exception {
        String tenant = uniqueTenant("model-test-fail");
        String apiKey = "sk-fail-secret-13579";
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] payload = "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(401, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            JsonNode created = json(postJson("", tenant, Map.of(
                    "name", "失败连接配置",
                    "provider", "sglang-triton",
                    "baseUrl", baseUrl,
                    "model", "qwen-chat",
                    "apiKey", apiKey,
                    "enabled", true)));
            String configId = created.path("configId").asText();

            MvcResult testResult = postJson("/" + configId + "/test", tenant, null);
            assertEquals(200, testResult.getResponse().getStatus());
            String failRaw = raw(testResult);
            assertFalse(failRaw.contains(apiKey), "失败测试响应不得泄露明文 apiKey");
            assertFalse(failRaw.contains("\"apiKey\""), "失败测试响应不得包含 apiKey 字段");
            JsonNode failBody = objectMapper.readTree(failRaw);
            assertEquals(configId, failBody.path("configId").asText());
            assertFalse(failBody.path("ok").asBoolean());
            assertEquals("console-user-" + configId, failBody.path("backendId").asText());
            assertTrue(failBody.path("durationMs").asLong() >= 0L);
            assertEquals("MODEL_UPSTREAM_ERROR", failBody.path("errorCode").asText());
            assertFalse(failBody.path("message").asText().isBlank(), "失败测试应返回脱敏后的错误信息");

            JsonNode okConfig = json(postJson("", tenant, Map.of(
                    "name", "成功连接本地桩",
                    "provider", "local-stub",
                    "model", "local-test-ok")));
            MvcResult okResult = postJson("/" + okConfig.path("configId").asText() + "/test", tenant, null);
            assertEquals(200, okResult.getResponse().getStatus());
            String okRaw = raw(okResult);
            assertFalse(okRaw.contains("\"apiKey\""), "成功测试响应不得包含 apiKey 字段");
            assertTrue(json(okResult).path("ok").asBoolean());

            List<AuditRecord> tenantAudits = auditService.findAll().stream()
                    .filter(record -> tenant.equals(record.tenantId())).toList();
            assertTrue(tenantAudits.stream().anyMatch(record ->
                            CONSOLE_ACTION.equals(record.category())
                                    && "MODEL_CONFIG_TESTED".equals(String.valueOf(record.detail().get("action")))),
                    "测试连接应写 MODEL_CONFIG_TESTED 审计");
            tenantAudits.forEach(record -> {
                assertFalse(record.summary() != null && record.summary().contains(apiKey), "审计摘要不得包含明文");
                assertFalse(record.detail().containsKey("apiKey"), "审计明细不得包含 apiKey 字段");
                record.detail().values().forEach(value -> assertFalse(String.valueOf(value).contains(apiKey),
                        "审计明细不得包含明文 apiKey"));
            });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void agentExecutionWithLogicalModelOverrideRoutesToSelectedModelAndSkipsScriptedBranch() throws Exception {
        String tenant = uniqueTenant("model-agent");
        String otherTenant = uniqueTenant("model-agent-other");
        agentCatalog.enableForTenant(tenant, AgentCatalog.REPORT_GEN);

        JsonNode created = json(postJson("", tenant, Map.of(
                "name", "Agent 覆盖模型",
                "provider", "local-stub",
                "model", "local-agent-model")));
        String configId = created.path("configId").asText();
        String logicalModelId = "custom:" + tenant + ":" + configId;

        String executionId = "exec-model-override-" + uniqueSuffix();
        Map<String, Object> submitBody = new LinkedHashMap<>();
        submitBody.put("agentId", AgentCatalog.REPORT_GEN);
        submitBody.put("input", "多轮自主执行：生成季度经营报告");
        submitBody.put("executionId", executionId);
        submitBody.put("logicalModel", logicalModelId);
        MvcResult submitResult = postAbsolute("/api/console/agents/executions", tenant, submitBody);
        assertEquals(200, submitResult.getResponse().getStatus());
        JsonNode execution = json(submitResult);
        assertEquals(executionId, execution.path("executionId").asText());
        assertEquals("COMPLETED", execution.path("status").asText());
        assertEquals(1, execution.path("iterations").asInt(), "覆盖模型应跳过脚本化多轮分支");
        String conclusion = execution.path("conclusion").asText();
        assertTrue(conclusion.contains("确定性模型桩"), "应由所选自定义模型返回回复: " + conclusion);
        assertTrue(conclusion.contains("local-agent-model"));
        assertFalse(conclusion.contains("已完成多轮自主执行"), "不应走脚本化分支");
        assertFalse(execution.path("trace").findValuesAsText("phase").contains("TOOL_CALL"),
                "覆盖模型应跳过脚本化工具调用");

        JsonNode events = execution.path("events");
        JsonNode started = findByField(events, "type", "EXECUTION_STARTED");
        assertNotNull(started, "应包含执行开始事件");
        assertEquals(logicalModelId, started.path("payload").path("logicalModel").asText(),
                "开始事件应记录覆盖后的逻辑模型");
        JsonNode modelRequest = findByField(events, "type", "MODEL_REQUEST");
        assertNotNull(modelRequest, "应包含模型请求事件");
        assertEquals(logicalModelId, modelRequest.path("payload").path("logicalModel").asText(),
                "模型请求事件应携带覆盖后的逻辑模型");

        // 跨租户 logicalModel 被拒 FORBIDDEN
        MvcResult crossSubmit = postAbsolute("/api/console/agents/executions", otherTenant, Map.of(
                "agentId", AgentCatalog.REPORT_GEN,
                "input", "跨租户覆盖",
                "logicalModel", logicalModelId));
        assertEquals(403, crossSubmit.getResponse().getStatus());
        assertError(crossSubmit, 40301, "FORBIDDEN");

        // 不存在、未注册与停用的逻辑模型返回 NOT_FOUND
        MvcResult missingConfig = postAbsolute("/api/console/agents/executions", tenant, Map.of(
                "agentId", AgentCatalog.REPORT_GEN,
                "input", "不存在的配置",
                "logicalModel", "custom:" + tenant + ":" + UUID.randomUUID()));
        assertEquals(404, missingConfig.getResponse().getStatus());
        assertError(missingConfig, 40400, "NOT_FOUND");

        MvcResult unknownModel = postAbsolute("/api/console/agents/executions", tenant, Map.of(
                "agentId", AgentCatalog.REPORT_GEN,
                "input", "未知模型",
                "logicalModel", "no-such-logical-model"));
        assertEquals(404, unknownModel.getResponse().getStatus());
        assertError(unknownModel, 40400, "NOT_FOUND");

        assertEquals(200, postJson("/" + configId + "/disable", tenant, null).getResponse().getStatus());
        MvcResult disabledSubmit = postAbsolute("/api/console/agents/executions", tenant, Map.of(
                "agentId", AgentCatalog.REPORT_GEN,
                "input", "已停用配置",
                "logicalModel", logicalModelId));
        assertEquals(404, disabledSubmit.getResponse().getStatus());
        assertError(disabledSubmit, 40400, "NOT_FOUND");
    }

    // ------------------------------------------------------------------ 辅助方法

    private MvcResult getCall(String path, String tenantId) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.get(BASE + path)
                        .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                        .header(TraceFilter.HEADER_USER_ID, "console-user"))
                .andReturn();
    }

    private MvcResult postJson(String path, String tenantId, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.post(BASE + path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-user")
                .contentType(MediaType.APPLICATION_JSON);
        if (body != null) {
            builder.content(objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(builder).andReturn();
    }

    private MvcResult postAbsolute(String path, String tenantId, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.post(path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-user")
                .contentType(MediaType.APPLICATION_JSON);
        if (body != null) {
            builder.content(objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(builder).andReturn();
    }

    private String issueKey(String tenantId) throws Exception {
        MvcResult result = postAbsolute("/api/console/llm/keys", tenantId,
                Map.of("allowedLogicalModels", List.of("*")));
        assertEquals(200, result.getResponse().getStatus());
        return json(result).path("keyId").asText();
    }

    private MvcResult putJson(String path, String tenantId, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.put(BASE + path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-user")
                .contentType(MediaType.APPLICATION_JSON);
        if (body != null) {
            builder.content(objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(builder).andReturn();
    }

    private MvcResult deleteJson(String path, String tenantId) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.delete(BASE + path)
                        .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                        .header(TraceFilter.HEADER_USER_ID, "console-user"))
                .andReturn();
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

    private static String uniqueTenant(String prefix) {
        return prefix + "-" + uniqueSuffix();
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
