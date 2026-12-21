package com.jn.harness.app.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.app.console.config.ConsoleProperties;
import com.jn.harness.app.console.dto.ConsoleDemoSeedDto;
import com.jn.harness.app.console.service.ConsoleDemoRuntime;
import com.jn.harness.app.console.service.ConsoleDemoSeedService;
import com.jn.harness.app.console.service.ConsoleDemoSeedStore;
import com.jn.harness.app.web.TraceFilter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 演示数据初始化标记持久化集成测试（F-10）：
 * 验证首次初始化写入本机 JSON 标记文件（不含明文 Key），重启后新实例加载标记恢复已初始化状态与概览口径，
 * 并幂等重建内存态的演示工具与 Agent 注册（命中标记再次 seed / 启动恢复）；
 * 以及旧版本无标记但对象存储中演示文档已落盘时按实际数据判定已初始化、恢复标记且不重复写入数据。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConsoleDemoSeedPersistenceTest {

    private static final String OVERVIEW_PATH = "/api/console/overview";
    private static final String SEED_PATH = "/api/console/demo/seed";
    private static final Path SEED_FILE = Path.of(System.getProperty("java.io.tmpdir"), "jn-harness-test",
            "console-demo-seeds-" + UUID.randomUUID() + ".json");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("harness.console.demo-seed-file", SEED_FILE::toString);
    }

    @AfterAll
    static void cleanup() throws IOException {
        Files.deleteIfExists(SEED_FILE);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ConsoleProperties consoleProperties;

    @Autowired
    private ConsoleDemoSeedStore seedStore;

    @Autowired
    private ConsoleDemoSeedService seedService;

    @Autowired
    private AgentCatalog agentCatalog;

    @Autowired
    private AgentToolRegistry agentToolRegistry;

    // ------------------------------------------------------------------ 1. 重启后从持久化标记恢复

    @Test
    @Order(1)
    void restartRestoresSeededStateFromPersistedMarker() throws Exception {
        assertFalse(Files.exists(SEED_FILE), "初始不应存在演示数据初始化标记文件");
        String tenant = "console-seed-persist-" + uniqueSuffix();
        assertFalse(seedService.isSeeded(tenant), "未初始化租户不应判定为已初始化");

        MvcResult firstResult = postJson(SEED_PATH, tenant, null);
        assertEquals(200, firstResult.getResponse().getStatus(), () -> rawBody(firstResult));
        JsonNode first = json(firstResult);
        assertFalse(first.path("alreadySeeded").asBoolean(), "首次初始化应返回 alreadySeeded=false");
        assertTrue(Files.exists(SEED_FILE), "初始化成功后应写入持久化标记文件");

        String persisted = Files.readString(SEED_FILE, StandardCharsets.UTF_8);
        assertTrue(persisted.contains(tenant), "标记文件应包含租户首次初始化快照");
        assertTrue(persisted.contains(first.path("sessionId").asText()), "标记文件应保留首次会话标识");
        assertFalse(persisted.contains("sk-harness-"), "标记文件不得包含明文 apiKey");
        assertFalse(persisted.contains("\"apiKey\""), "标记文件不应包含 apiKey 字段");

        // 模拟重启：以同一持久化文件新建存储实例并加载
        ConsoleDemoSeedStore restartedStore = new ConsoleDemoSeedStore(consoleProperties, objectMapper);
        restartedStore.load();
        assertTrue(restartedStore.contains(tenant), "重启后应从标记文件恢复已初始化标记");
        ConsoleDemoSeedDto loaded = restartedStore.find(tenant).orElseThrow();
        assertEquals(tenant, loaded.tenantId());
        assertEquals(first.path("sessionId").asText(), loaded.sessionId());
        assertEquals(first.path("keyId").asText(), loaded.keyId());
        assertEquals(first.path("executionId").asText(), loaded.executionId());
        assertEquals(first.path("traceId").asText(), loaded.traceId());
        assertFalse(loaded.alreadySeeded(), "持久化快照应保留首次初始化原始快照");

        // 重启后概览 demoSeeded 与已落盘数据口径一致，重复 seed 幂等返回同一快照
        JsonNode overview = body(getCall(OVERVIEW_PATH, tenant));
        assertTrue(overview.path("demoSeeded").asBoolean(), "重启后概览演示数据状态应保持已初始化");
        assertTrue(overview.path("documentCount").asInt() >= 2);

        MvcResult secondResult = postJson(SEED_PATH, tenant, null);
        assertEquals(200, secondResult.getResponse().getStatus(), () -> rawBody(secondResult));
        JsonNode second = json(secondResult);
        assertTrue(second.path("alreadySeeded").asBoolean(), "重复初始化应返回 alreadySeeded=true");
        assertEquals(first.path("sessionId").asText(), second.path("sessionId").asText());

        // 重启后内存态注册丢失：命中持久化标记再次 seed 时应幂等重建演示工具与 Agent 注册
        agentCatalog.disableForTenant(tenant, ConsoleDemoSeedService.AGENT_APPROVAL);
        assertFalse(agentCatalog.isEnabledForTenant(tenant, ConsoleDemoSeedService.AGENT_APPROVAL),
                "模拟重启后演示 Agent 启用状态应视为丢失");
        MvcResult restoredResult = postJson(SEED_PATH, tenant, null);
        assertEquals(200, restoredResult.getResponse().getStatus(), () -> rawBody(restoredResult));
        assertTrue(json(restoredResult).path("alreadySeeded").asBoolean());
        assertTrue(agentCatalog.isEnabledForTenant(tenant, ConsoleDemoSeedService.AGENT_L3_GUARD),
                "命中标记重复 seed 后应重建 L3 拦截演示 Agent 启用状态");
        assertTrue(agentCatalog.isEnabledForTenant(tenant, ConsoleDemoSeedService.AGENT_APPROVAL),
                "命中标记重复 seed 后应重建审批演示 Agent 启用状态");
        assertTrue(agentCatalog.isEnabledForTenant(tenant, ConsoleDemoSeedService.AGENT_REPORT),
                "命中标记重复 seed 后应重建报告演示 Agent 启用状态");
        agentCatalog.require(tenant, ConsoleDemoSeedService.AGENT_APPROVAL);
        assertTrue(agentToolRegistry.isRegistered(ConsoleDemoRuntime.TOOL_CONSOLE_L3_WIPE),
                "命中标记重复 seed 后应重建演示工具注册");
        assertTrue(agentToolRegistry.isRegistered(ConsoleDemoRuntime.TOOL_CONSOLE_REFUND));
        assertTrue(agentToolRegistry.isRegistered(ConsoleDemoRuntime.TOOL_CONSOLE_SINK_WRITE));
    }

    // ------------------------------------------------------------------ 2. 无标记时按已落盘演示文档兜底恢复

    @Test
    @Order(2)
    void restartFallsBackToPersistedDemoDocumentsWhenMarkerMissing() throws Exception {
        String tenant = "console-seed-fallback-" + uniqueSuffix();
        MvcResult firstResult = postJson(SEED_PATH, tenant, null);
        assertEquals(200, firstResult.getResponse().getStatus(), () -> rawBody(firstResult));

        // 模拟旧版本重启：标记文件未落盘，内存标记清空，但演示文档仍保留在对象存储中
        Files.deleteIfExists(SEED_FILE);
        seedStore.load();
        assertFalse(seedStore.contains(tenant), "标记文件删除后内存标记应清空");
        assertTrue(seedService.isSeeded(tenant), "对象存储中已存在演示文档时应判定为已初始化");
        JsonNode overview = body(getCall(OVERVIEW_PATH, tenant));
        assertTrue(overview.path("demoSeeded").asBoolean(), "兜底判定下概览应显示已初始化");
        assertTrue(overview.path("documentCount").asInt() >= 2);

        int sessionsBefore = body(getCall("/api/console/sessions", tenant)).path("items").size();
        assertTrue(sessionsBefore >= 1, "首次初始化应创建演示会话");

        // 再次 seed 不重复写入数据，返回已初始化并恢复持久化标记
        MvcResult retryResult = postJson(SEED_PATH, tenant, null);
        assertEquals(200, retryResult.getResponse().getStatus(), () -> rawBody(retryResult));
        JsonNode retry = json(retryResult);
        assertTrue(retry.path("alreadySeeded").asBoolean(), "兜底恢复时应返回 alreadySeeded=true");
        assertEquals(tenant, retry.path("tenantId").asText());
        int sessionsAfter = body(getCall("/api/console/sessions", tenant)).path("items").size();
        assertEquals(sessionsBefore, sessionsAfter, "兜底恢复不应重复创建演示会话");

        ConsoleDemoSeedStore reloadedStore = new ConsoleDemoSeedStore(consoleProperties, objectMapper);
        reloadedStore.load();
        assertTrue(reloadedStore.contains(tenant), "兜底恢复后应重新写入持久化标记");
    }

    // ------------------------------------------------------------------ 3. 启动恢复内存态演示注册

    @Test
    @Order(3)
    void startupRestoreRebuildsDemoAgentRegistrationsFromPersistedMarker() throws Exception {
        String tenant = "console-seed-boot-" + uniqueSuffix();
        MvcResult firstResult = postJson(SEED_PATH, tenant, null);
        assertEquals(200, firstResult.getResponse().getStatus(), () -> rawBody(firstResult));

        // 模拟进程重启后内存态注册丢失：清除该租户演示 Agent 启用状态
        agentCatalog.disableForTenant(tenant, ConsoleDemoSeedService.AGENT_APPROVAL);
        assertFalse(agentCatalog.isEnabledForTenant(tenant, ConsoleDemoSeedService.AGENT_APPROVAL));

        // 启动恢复依据持久化标记重建内存态演示 Agent 与工具注册
        seedService.restoreDemoRegistrations();
        assertTrue(agentCatalog.isRegistered(ConsoleDemoSeedService.AGENT_APPROVAL));
        assertTrue(agentCatalog.isEnabledForTenant(tenant, ConsoleDemoSeedService.AGENT_APPROVAL),
                "启动恢复后应重新启用演示审批 Agent");
        agentCatalog.require(tenant, ConsoleDemoSeedService.AGENT_APPROVAL);
        assertTrue(agentToolRegistry.isRegistered(ConsoleDemoRuntime.TOOL_CONSOLE_REFUND),
                "启动恢复后演示工具应保持已注册");
    }

    // ------------------------------------------------------------------ 辅助方法

    private MvcResult getCall(String path, String tenantId) throws Exception {
        return mockMvc.perform(get(path)
                        .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                        .header(TraceFilter.HEADER_USER_ID, "console-user"))
                .andReturn();
    }

    private MvcResult postJson(String path, String tenantId, Object payload) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.post(path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-user")
                .contentType(MediaType.APPLICATION_JSON);
        if (payload != null) {
            builder.content(objectMapper.writeValueAsString(payload));
        }
        return mockMvc.perform(builder).andReturn();
    }

    private JsonNode body(MvcResult result) throws Exception {
        return objectMapper.readTree(rawBody(result));
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static String rawBody(MvcResult result) {
        try {
            return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        } catch (Exception ex) {
            return "";
        }
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
