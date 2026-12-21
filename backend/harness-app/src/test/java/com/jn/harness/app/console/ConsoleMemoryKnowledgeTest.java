package com.jn.harness.app.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.app.web.TraceFilter;
import com.jn.harness.knowledge.ingest.DocumentIngestionPipeline;
import com.jn.harness.knowledge.ingest.DocumentIngestionRequest;
import com.jn.harness.knowledge.ingest.IngestionResult;
import com.jn.harness.knowledge.ingest.IngestionStatus;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.MetricPoint;
import com.jn.harness.knowledge.port.MetricStorePort;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.model.MemoryWriteRequest;
import com.jn.harness.memory.service.ConversationContextService;
import com.jn.harness.memory.service.MemoryCleanupService;
import com.jn.harness.memory.service.MemoryService;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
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
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 记忆与知识控制台集成测试：覆盖四层记忆浏览与计数筛选、租户隔离、记忆清理报告与审计、
 * 知识概览、图谱聚合与统一检索证据。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ConsoleMemoryKnowledgeTest {

    private static final String MEMORY_BASE = "/api/console/memories";
    private static final String KNOWLEDGE_BASE = "/api/console/knowledge";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MemoryService memoryService;

    @Autowired
    private ConversationContextService conversationContextService;

    @Autowired
    private AuditService auditService;

    @Autowired
    private DocumentIngestionPipeline ingestionPipeline;

    @Autowired
    private MetricStorePort metricStore;

    // ------------------------------------------------------------------ 5.1 记忆浏览

    @Test
    void memoryBrowserExposesLayersCountsFiltersAndTenantIsolation() throws Exception {
        String tenant = uniqueTenant("mem-browse");
        String otherTenant = uniqueTenant("mem-browse-other");
        String sessionA = "sess-a-" + uniqueSuffix();
        String sessionB = "sess-b-" + uniqueSuffix();

        MemoryRecord l0 = memoryService.saveCheckpoint(tenant, sessionA, "sales", "L0 会话检查点内容", Map.of());
        MemoryRecord l1 = memoryService.appendDailyNote(tenant, sessionA, "sales", "L1 日速记内容",
                "daily_note", sessionA, Map.of());
        MemoryRecord l2 = memoryService.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(tenant).sessionId(sessionA).domain("sales").type(MemoryType.PREFERENCE)
                .classification(MemoryClassification.INTERNAL).content("L2 偏好记忆内容")
                .confidence(0.9d).source("memory_add").metadata(Map.of("origin", "console-test")).build());
        MemoryRecord l2OtherSession = memoryService.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(tenant).sessionId(sessionB).domain("sales").type(MemoryType.FACT)
                .classification(MemoryClassification.INTERNAL).content("L2 事实记忆内容")
                .confidence(0.85d).source("memory_add").build());
        MemoryRecord l3 = memoryService.saveProfile(tenant, sessionA, "sales", "L3 画像内容",
                MemoryClassification.INTERNAL, MemoryType.PROFILE, Map.of());
        MemoryRecord inactive = memoryService.markInactive(l2OtherSession.memoryId(), null).orElseThrow();

        MvcResult sessionResult = getCall(MEMORY_BASE + "?sessionId=" + sessionA, tenant);
        assertEquals(200, sessionResult.getResponse().getStatus());
        JsonNode sessionBody = json(sessionResult);
        assertEquals(4, sessionBody.path("total").asInt());
        JsonNode items = sessionBody.path("items");
        assertEquals(4, items.size());

        JsonNode l0Item = findByField(items, "memoryId", l0.memoryId());
        assertNotNull(l0Item, "应包含 L0 会话检查点");
        assertEquals("L0", l0Item.path("layer").asText());
        assertEquals("CONVERSATION_CHECKPOINT", l0Item.path("type").asText());
        assertEquals("ACTIVE", l0Item.path("status").asText());
        assertEquals("L0 会话检查点内容", l0Item.path("content").asText());
        assertEquals("sales", l0Item.path("domain").asText());
        assertEquals(tenant, l0Item.path("tenantId").asText());
        assertEquals(sessionA, l0Item.path("sessionId").asText());
        assertFalse(l0Item.path("createdAt").asText().isBlank());
        assertFalse(l0Item.path("updatedAt").asText().isBlank());
        assertTrue(l0Item.path("expiresAt").isMissingNode(), "L0 记录不含过期时间");

        JsonNode l1Item = findByField(items, "memoryId", l1.memoryId());
        assertNotNull(l1Item, "应包含 L1 日速记");
        assertEquals("L1", l1Item.path("layer").asText());
        assertEquals("DAILY_NOTE", l1Item.path("type").asText());
        assertEquals("ACTIVE", l1Item.path("status").asText());
        assertEquals("L1 日速记内容", l1Item.path("content").asText());
        assertTrue(l1Item.has("expiresAt"), "L1 日速记应带 7 天过期时间");

        JsonNode l2Item = findByField(items, "memoryId", l2.memoryId());
        assertNotNull(l2Item, "应包含 L2 原子记忆");
        assertEquals("L2", l2Item.path("layer").asText());
        assertEquals("PREFERENCE", l2Item.path("type").asText());
        assertEquals("L2 偏好记忆内容", l2Item.path("content").asText());
        assertEquals("memory_add", l2Item.path("source").asText());
        assertEquals("console-test", l2Item.path("metadata").path("origin").asText());
        assertEquals(0.9d, l2Item.path("confidence").asDouble(), 1e-9);

        JsonNode l3Item = findByField(items, "memoryId", l3.memoryId());
        assertNotNull(l3Item, "应包含 L3 画像");
        assertEquals("L3", l3Item.path("layer").asText());
        assertEquals("PROFILE", l3Item.path("type").asText());
        assertEquals("L3 画像内容", l3Item.path("content").asText());

        JsonNode counts = sessionBody.path("counts");
        assertEquals(1L, counts.path("l0").asLong());
        assertEquals(1L, counts.path("l1").asLong());
        assertEquals(1L, counts.path("l2").asLong());
        assertEquals(1L, counts.path("l3").asLong());
        assertEquals(4L, counts.path("total").asLong());

        MvcResult layerResult = getCall(MEMORY_BASE + "?sessionId=" + sessionA + "&layer=L2", tenant);
        assertEquals(200, layerResult.getResponse().getStatus());
        JsonNode layerBody = json(layerResult);
        assertEquals(1, layerBody.path("total").asInt());
        assertEquals(l2.memoryId(), layerBody.path("items").get(0).path("memoryId").asText());
        assertEquals(4L, layerBody.path("counts").path("total").asLong(), "层级筛选不改变各层计数");

        MvcResult typeResult = getCall(MEMORY_BASE + "?sessionId=" + sessionA + "&type=PREFERENCE", tenant);
        assertEquals(200, typeResult.getResponse().getStatus());
        JsonNode typeBody = json(typeResult);
        assertEquals(1, typeBody.path("total").asInt());
        assertEquals(l2.memoryId(), typeBody.path("items").get(0).path("memoryId").asText());
        assertEquals(1L, typeBody.path("counts").path("l2").asLong());
        assertEquals(1L, typeBody.path("counts").path("total").asLong());

        MvcResult tenantResult = getCall(MEMORY_BASE, tenant);
        assertEquals(200, tenantResult.getResponse().getStatus());
        JsonNode tenantBody = json(tenantResult);
        assertEquals(4, tenantBody.path("total").asInt(), "默认不含已失效记录");
        assertTrue(findByField(tenantBody.path("items"), "memoryId", inactive.memoryId()) == null,
                "默认列表不应包含 INACTIVE 记录");
        assertEquals(1L, tenantBody.path("counts").path("l2").asLong());
        assertEquals(4L, tenantBody.path("counts").path("total").asLong());

        MvcResult inactiveResult = getCall(MEMORY_BASE + "?includeInactive=true", tenant);
        assertEquals(200, inactiveResult.getResponse().getStatus());
        JsonNode inactiveBody = json(inactiveResult);
        assertEquals(5, inactiveBody.path("total").asInt());
        assertEquals(2L, inactiveBody.path("counts").path("l2").asLong());
        assertEquals(5L, inactiveBody.path("counts").path("total").asLong());
        JsonNode inactiveItem = findByField(inactiveBody.path("items"), "memoryId", inactive.memoryId());
        assertNotNull(inactiveItem, "includeInactive=true 应包含已失效记录");
        assertEquals("INACTIVE", inactiveItem.path("status").asText());

        MvcResult detailResult = getCall(MEMORY_BASE + "/" + l2.memoryId(), tenant);
        assertEquals(200, detailResult.getResponse().getStatus());
        JsonNode detail = json(detailResult);
        assertEquals(l2.memoryId(), detail.path("memoryId").asText());
        assertEquals("L2 偏好记忆内容", detail.path("content").asText());
        assertEquals("L2", detail.path("layer").asText());

        MvcResult crossResult = getCall(MEMORY_BASE + "/" + l2.memoryId(), otherTenant);
        assertEquals(404, crossResult.getResponse().getStatus());
        assertError(crossResult, 40400, "NOT_FOUND");

        MvcResult missingResult = getCall(MEMORY_BASE + "/no-such-memory", tenant);
        assertEquals(404, missingResult.getResponse().getStatus());
        assertError(missingResult, 40400, "NOT_FOUND");

        MvcResult badLayerResult = getCall(MEMORY_BASE + "?layer=L9", tenant);
        assertEquals(400, badLayerResult.getResponse().getStatus());
        assertError(badLayerResult, 40001, "VALIDATION_ERROR");

        MvcResult badTypeResult = getCall(MEMORY_BASE + "?type=UNKNOWN", tenant);
        assertEquals(400, badTypeResult.getResponse().getStatus());
        assertError(badTypeResult, 40001, "VALIDATION_ERROR");

        MvcResult missingTenantResult = mockMvc.perform(MockMvcRequestBuilders.get(MEMORY_BASE)).andReturn();
        assertEquals(400, missingTenantResult.getResponse().getStatus());
        assertError(missingTenantResult, 40001, "VALIDATION_ERROR");
    }

    // ------------------------------------------------------------------ 5.2 记忆清理与报告

    @Test
    void memoryCleanupReportsCompletedStatusAndScopesStayIsolated() throws Exception {
        String tenant = uniqueTenant("mem-cleanup");
        String otherTenant = uniqueTenant("mem-cleanup-other");
        String sessionA = "sess-a-" + uniqueSuffix();
        String sessionB = "sess-b-" + uniqueSuffix();

        memoryService.saveCheckpoint(tenant, sessionA, "sales", "待清理 L0", Map.of());
        memoryService.appendDailyNote(tenant, sessionA, "sales", "待清理 L1", "daily_note", sessionA, Map.of());
        memoryService.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(tenant).sessionId(sessionA).domain("sales").type(MemoryType.STYLE)
                .classification(MemoryClassification.INTERNAL).content("待清理 L2A")
                .confidence(0.9d).build());
        memoryService.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(tenant).sessionId(sessionB).domain("sales").type(MemoryType.FACT)
                .classification(MemoryClassification.INTERNAL).content("保留 L2B")
                .confidence(0.9d).build());
        memoryService.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(otherTenant).domain("sales").type(MemoryType.FACT)
                .classification(MemoryClassification.INTERNAL).content("其他租户 L2")
                .confidence(0.9d).build());
        conversationContextService.append(tenant, sessionA, "user", "会话 A 待清理消息");
        conversationContextService.append(tenant, sessionB, "user", "会话 B 保留消息");
        conversationContextService.append(otherTenant, sessionA, "user", "其他租户消息");

        MvcResult sessionCleanup = postJson(MEMORY_BASE + "/cleanup", tenant, null, Map.of("sessionId", sessionA));
        assertEquals(200, sessionCleanup.getResponse().getStatus());
        JsonNode report = json(sessionCleanup);
        assertTrue(report.path("reportId").asText().startsWith("cleanup-"));
        assertEquals("SESSION", report.path("scope").asText());
        assertEquals(tenant, report.path("tenantId").asText());
        assertEquals(sessionA, report.path("sessionId").asText());
        assertEquals("console-user", report.path("operator").asText());
        assertEquals("COMPLETED", report.path("status").asText());
        assertEquals(1L, report.path("l0Count").asLong());
        assertEquals(1L, report.path("l1Count").asLong());
        assertEquals(1L, report.path("l2Count").asLong());
        assertEquals(0L, report.path("l3Count").asLong());
        assertEquals(3L, report.path("memoryCount").asLong());
        assertEquals(1L, report.path("cacheCount").asLong());
        assertEquals(4L, report.path("totalCount").asLong());
        assertFalse(report.path("startedAt").asText().isBlank());
        assertFalse(report.path("completedAt").asText().isBlank());
        String sessionAuditId = report.path("auditRecordId").asText();
        assertFalse(sessionAuditId.isBlank());

        MvcResult afterSession = getCall(MEMORY_BASE, tenant);
        assertEquals(200, afterSession.getResponse().getStatus());
        JsonNode afterSessionBody = json(afterSession);
        assertEquals(1, afterSessionBody.path("total").asInt());
        assertEquals("保留 L2B", afterSessionBody.path("items").get(0).path("content").asText());
        assertEquals(0, conversationContextService.load(tenant, sessionA).recentMessages().size(),
                "会话 A 的对话上下文缓存应被清理");
        assertEquals(1, conversationContextService.load(tenant, sessionB).recentMessages().size(),
                "会话 B 的对话上下文缓存不应受影响");

        AuditRecord sessionAudit = auditService
                .findByCategory(MemoryCleanupService.AUDIT_CATEGORY_MEMORY_CLEANUP).stream()
                .filter(record -> sessionAuditId.equals(record.id()))
                .findFirst().orElse(null);
        assertNotNull(sessionAudit, "清理审计记录应可按 auditRecordId 查询");
        assertEquals(tenant, sessionAudit.tenantId());
        assertEquals("console-user", sessionAudit.userId());
        assertEquals("MEMORY_CLEANUP", sessionAudit.category());

        MvcResult tenantCleanup = postJson(MEMORY_BASE + "/cleanup", tenant, null, Map.of());
        assertEquals(200, tenantCleanup.getResponse().getStatus());
        JsonNode tenantReport = json(tenantCleanup);
        assertTrue(tenantReport.path("reportId").asText().startsWith("cleanup-"));
        assertEquals("TENANT", tenantReport.path("scope").asText());
        assertEquals(tenant, tenantReport.path("tenantId").asText());
        assertTrue(tenantReport.path("sessionId").isMissingNode(), "租户级清理报告不含 sessionId");
        assertEquals("console-user", tenantReport.path("operator").asText());
        assertEquals("COMPLETED", tenantReport.path("status").asText());
        assertEquals(0L, tenantReport.path("l0Count").asLong());
        assertEquals(0L, tenantReport.path("l1Count").asLong());
        assertEquals(1L, tenantReport.path("l2Count").asLong());
        assertEquals(0L, tenantReport.path("l3Count").asLong());
        assertEquals(1L, tenantReport.path("memoryCount").asLong());
        assertEquals(1L, tenantReport.path("cacheCount").asLong());
        assertEquals(2L, tenantReport.path("totalCount").asLong());
        String tenantAuditId = tenantReport.path("auditRecordId").asText();
        assertFalse(tenantAuditId.isBlank());
        assertFalse(tenantReport.path("reportId").asText().equals(report.path("reportId").asText()));

        AuditRecord tenantAudit = auditService
                .findByCategory(MemoryCleanupService.AUDIT_CATEGORY_MEMORY_CLEANUP).stream()
                .filter(record -> tenantAuditId.equals(record.id()))
                .findFirst().orElse(null);
        assertNotNull(tenantAudit, "租户级清理审计记录应可按 auditRecordId 查询");
        assertEquals(tenant, tenantAudit.tenantId());
        assertEquals("console-user", tenantAudit.userId());

        MvcResult afterTenant = getCall(MEMORY_BASE + "?includeInactive=true", tenant);
        assertEquals(200, afterTenant.getResponse().getStatus());
        JsonNode afterTenantBody = json(afterTenant);
        assertEquals(0, afterTenantBody.path("total").asInt());
        assertEquals(0L, afterTenantBody.path("counts").path("total").asLong());
        assertEquals(0, conversationContextService.load(tenant, sessionB).recentMessages().size());

        MvcResult otherMemories = getCall(MEMORY_BASE, otherTenant);
        assertEquals(200, otherMemories.getResponse().getStatus());
        assertEquals(1, json(otherMemories).path("total").asInt(), "清理不应影响其他租户记忆");
        assertEquals(1, conversationContextService.load(otherTenant, sessionA).recentMessages().size(),
                "清理不应影响其他租户对话上下文");

        MvcResult reportsResult = getCall(MEMORY_BASE + "/cleanup/reports", tenant);
        assertEquals(200, reportsResult.getResponse().getStatus());
        JsonNode reportsBody = json(reportsResult);
        assertEquals(2, reportsBody.path("total").asInt(), "应返回当前租户的两次清理报告");
        JsonNode items = reportsBody.path("items");
        JsonNode tenantEntry = findByField(items, "auditRecordId", tenantAuditId);
        assertNotNull(tenantEntry, "报告列表应包含租户级清理报告");
        assertEquals("TENANT", tenantEntry.path("scope").asText());
        assertEquals("COMPLETED", tenantEntry.path("status").asText());
        assertEquals(tenant, tenantEntry.path("tenantId").asText());
        assertEquals(2L, tenantEntry.path("totalCount").asLong());
        assertFalse(tenantEntry.path("reportId").asText().isBlank());
        assertFalse(tenantEntry.path("startedAt").asText().isBlank());
        assertFalse(tenantEntry.path("timestamp").asText().isBlank());
        assertTrue(tenantEntry.path("sessionId").isMissingNode(), "租户级清理报告条目不含 sessionId");

        JsonNode sessionEntry = findByField(items, "auditRecordId", sessionAuditId);
        assertNotNull(sessionEntry, "报告列表应包含会话级清理报告");
        assertEquals("SESSION", sessionEntry.path("scope").asText());
        assertEquals(sessionA, sessionEntry.path("sessionId").asText());
        assertEquals("console-user", sessionEntry.path("operator").asText());
        assertEquals(4L, sessionEntry.path("totalCount").asLong());
        assertEquals("COMPLETED", sessionEntry.path("status").asText());

        MvcResult otherReports = getCall(MEMORY_BASE + "/cleanup/reports", otherTenant);
        assertEquals(200, otherReports.getResponse().getStatus());
        assertEquals(0, json(otherReports).path("total").asInt(), "清理报告按租户隔离");
    }

    // ------------------------------------------------------------------ 5.3 知识概览、图谱与统一检索

    @Test
    void knowledgeOverviewGraphAndRetrievalExposeSourcesAndConfidence() throws Exception {
        String tenant = uniqueTenant("knowledge");
        String otherTenant = uniqueTenant("knowledge-other");
        String documentId = "doc-" + uniqueSuffix();
        String content = "产品:智能报表 | 适用于 | 客户:华东制造集团\n产品:智能报表 --包含--> 功能:自动对账";

        IngestionResult ingestion = ingestionPipeline.ingest(DocumentIngestionRequest
                .of(tenant, "demo.txt", content)
                .withDocumentId(documentId)
                .withClassification(Classification.INTERNAL)
                .withExtractGraph(true));
        assertEquals(IngestionStatus.COMPLETED, ingestion.status());
        assertEquals(tenant, ingestion.tenantId());
        assertEquals(documentId, ingestion.documentId());
        assertTrue(ingestion.vectorCount() >= 1, "入库应写入向量索引");
        assertEquals(1, ingestion.chunkCount());
        assertEquals(3, ingestion.graphNodeCount(), "两行关系应抽取 3 个实体节点");
        assertEquals(2, ingestion.graphEdgeCount(), "两行关系应抽取 2 条关系边");

        // 概览：文档/向量/图谱计数与摘要
        MvcResult overviewResult = getCall(KNOWLEDGE_BASE + "/overview", tenant);
        assertEquals(200, overviewResult.getResponse().getStatus());
        JsonNode overview = json(overviewResult);
        assertEquals(tenant, overview.path("tenantId").asText());
        assertEquals(1, overview.path("documentCount").asInt());
        assertEquals(ingestion.vectorCount(), overview.path("vectorCount").asInt());
        assertEquals(3, overview.path("graphNodeCount").asInt());
        assertEquals(2, overview.path("graphEdgeCount").asInt());
        assertEquals(ingestion.chunkCount(), overview.path("chunkCount").asInt());
        assertEquals(1, overview.path("ingestionJobCount").asInt());
        assertEquals(1, overview.path("completedJobCount").asInt());
        assertEquals(0, overview.path("failedJobCount").asInt());
        assertEquals(0L, overview.path("memoryCounts").path("total").asLong(),
                "该租户尚未写入记忆时摘要计数为 0");

        MvcResult otherOverviewResult = getCall(KNOWLEDGE_BASE + "/overview", otherTenant);
        assertEquals(200, otherOverviewResult.getResponse().getStatus());
        JsonNode otherOverview = json(otherOverviewResult);
        assertEquals(0, otherOverview.path("documentCount").asInt());
        assertEquals(0, otherOverview.path("vectorCount").asInt());
        assertEquals(0, otherOverview.path("graphNodeCount").asInt());
        assertEquals(0, otherOverview.path("ingestionJobCount").asInt());

        // 图谱聚合：节点、边、路径、置信度与来源
        MvcResult graphResult = getParams(KNOWLEDGE_BASE + "/graph", tenant,
                Map.of("topic", "智能报表", "limit", "10", "depth", "3"));
        assertEquals(200, graphResult.getResponse().getStatus());
        JsonNode graph = json(graphResult);
        assertEquals(tenant, graph.path("tenantId").asText());
        assertEquals("智能报表", graph.path("topic").asText());
        assertEquals(3, graph.path("depth").asInt());
        assertEquals(10, graph.path("limit").asInt());
        JsonNode graphNodes = graph.path("nodes");
        JsonNode graphEdges = graph.path("edges");
        JsonNode graphPaths = graph.path("paths");
        assertEquals(3, graphNodes.size(), "应包含锚点及关联的全部实体节点");
        assertEquals(2, graphEdges.size(), "应包含两条关系边");
        assertTrue(graphPaths.size() >= 1, "应聚合出至少一条路径");
        assertEquals(graphNodes.size(), graph.path("nodeCount").asInt());
        assertEquals(graphEdges.size(), graph.path("edgeCount").asInt());
        assertEquals(graphPaths.size(), graph.path("pathCount").asInt());
        assertTrue(graph.path("confidence").asDouble() > 0.0d, "图谱整体置信度应大于 0");
        assertTrue(graph.path("confidence").asDouble() <= 1.0d);

        JsonNode reportNode = findByField(graphNodes, "name", "智能报表");
        assertNotNull(reportNode, "图谱应包含主题实体“智能报表”");
        assertEquals("产品", reportNode.path("type").asText());
        assertEquals("INTERNAL", reportNode.path("classification").asText());
        assertEquals(documentId, reportNode.path("documentId").asText());
        assertEquals(documentId, reportNode.path("properties").path("source").asText());
        assertFalse(reportNode.path("properties").path("locator").asText().isBlank());
        assertNotNull(findByField(graphNodes, "name", "华东制造集团"), "图谱应包含客户实体");
        assertNotNull(findByField(graphNodes, "name", "自动对账"), "图谱应包含功能实体");

        JsonNode edge = graphEdges.get(0);
        assertEquals(documentId, edge.path("documentId").asText());
        assertEquals(documentId, edge.path("properties").path("source").asText());
        assertFalse(edge.path("type").asText().isBlank());
        assertFalse(edge.path("fromId").asText().isBlank());
        assertFalse(edge.path("toId").asText().isBlank());

        JsonNode path = graphPaths.get(0);
        assertFalse(path.path("summary").asText().isBlank());
        assertTrue(path.path("summary").asText().contains("智能报表"));
        assertTrue(path.path("confidence").asDouble() > 0.0d, "路径应携带置信度");
        assertTrue(path.path("nodes").size() >= 2);
        assertTrue(path.path("edges").size() >= 1);
        assertEquals(documentId, path.path("nodes").get(0).path("documentId").asText());

        MvcResult blankTopicGraph = getParams(KNOWLEDGE_BASE + "/graph", tenant,
                Map.of("limit", "10", "depth", "2"));
        assertEquals(200, blankTopicGraph.getResponse().getStatus());
        JsonNode blankTopicBody = json(blankTopicGraph);
        assertEquals(3, blankTopicBody.path("nodes").size());
        assertEquals(2, blankTopicBody.path("edges").size(), "双向路径聚合后关系边不重复");
        assertTrue(blankTopicBody.path("paths").size() >= 1);

        MvcResult emptyGraphResult = getParams(KNOWLEDGE_BASE + "/graph", tenant,
                Map.of("topic", "不存在的主题xyz"));
        assertEquals(200, emptyGraphResult.getResponse().getStatus());
        JsonNode emptyGraph = json(emptyGraphResult);
        assertEquals(0, emptyGraph.path("nodes").size());
        assertEquals(0, emptyGraph.path("edges").size());
        assertEquals(0, emptyGraph.path("paths").size());
        assertEquals(0.0d, emptyGraph.path("confidence").asDouble(), 1e-9);

        MvcResult otherGraphResult = getParams(KNOWLEDGE_BASE + "/graph", otherTenant,
                Map.of("topic", "智能报表"));
        assertEquals(200, otherGraphResult.getResponse().getStatus());
        assertEquals(0, json(otherGraphResult).path("nodes").size(), "图谱按租户隔离");

        for (String badQuery : List.of("limit=0", "limit=51", "depth=0", "depth=6", "limit=abc")) {
            MvcResult badGraph = getCall(KNOWLEDGE_BASE + "/graph?" + badQuery, tenant);
            assertEquals(400, badGraph.getResponse().getStatus(), "非法图谱参数应返回 400: " + badQuery);
            assertError(badGraph, 40001, "VALIDATION_ERROR");
        }

        // 统一检索：向量与图谱证据字段
        MvcResult retrieveResult = postJson(KNOWLEDGE_BASE + "/retrieve", tenant, null,
                Map.of("query", "智能报表", "topK", 5, "minSimilarity", 0.0d,
                        "sources", List.of("vector", "graph")));
        assertEquals(200, retrieveResult.getResponse().getStatus());
        JsonNode retrieve = json(retrieveResult);
        assertEquals(tenant, retrieve.path("tenantId").asText());
        assertEquals("智能报表", retrieve.path("query").asText());
        assertEquals("INTERNAL", retrieve.path("classification").asText());
        int count = retrieve.path("count").asInt();
        JsonNode evidence = retrieve.path("evidence");
        assertTrue(count >= 1, "统一检索应至少返回一条证据");
        assertEquals(count, evidence.size());
        assertEquals(count, retrieve.path("evidenceIds").size());
        int graphEvidenceCount = retrieve.path("sources").path("graph").asInt();
        assertTrue(graphEvidenceCount >= 1, "关键词应命中图谱节点证据");
        int vectorEvidenceCount = retrieve.path("sources").path("vector").asInt();
        assertEquals(0, retrieve.path("sources").path("metric").asInt());
        assertEquals(count, vectorEvidenceCount + graphEvidenceCount);
        for (int i = 0; i < evidence.size(); i++) {
            JsonNode item = evidence.get(i);
            assertEquals(retrieve.path("evidenceIds").get(i).asText(), item.path("evidenceId").asText());
            assertFalse(item.path("evidenceId").asText().isBlank());
            assertFalse(item.path("type").asText().isBlank());
            assertFalse(item.path("source").asText().isBlank());
            assertFalse(item.path("snippet").asText().isBlank());
        }

        // 仅图谱来源：返回节点证据并带置信度与来源文档
        MvcResult graphOnlyResult = postJson(KNOWLEDGE_BASE + "/retrieve", tenant, null,
                Map.of("query", "智能报表", "topK", 5, "sources", List.of("graph")));
        assertEquals(200, graphOnlyResult.getResponse().getStatus());
        JsonNode graphOnly = json(graphOnlyResult);
        assertEquals(0, graphOnly.path("sources").path("vector").asInt());
        assertTrue(graphOnly.path("sources").path("graph").asInt() >= 1);
        JsonNode graphEvidence = graphOnly.path("evidence").get(0);
        assertEquals("GRAPH", graphEvidence.path("type").asText());
        assertEquals(documentId, graphEvidence.path("source").asText());
        assertEquals("产品[智能报表]", graphEvidence.path("snippet").asText());
        assertEquals(1.0d, graphEvidence.path("confidence").asDouble(), 1e-9);
        assertTrue(graphEvidence.path("similarity").isMissingNode(), "图谱证据不带相似度字段");
        assertTrue(graphEvidence.path("evidenceId").asText().startsWith("graph:node:"));

        // 仅向量来源：全文查询命中向量证据并带相似度
        MvcResult vectorOnlyResult = postJson(KNOWLEDGE_BASE + "/retrieve", tenant, null,
                Map.of("query", content, "topK", 5, "minSimilarity", 0.0d, "sources", List.of("vector")));
        assertEquals(200, vectorOnlyResult.getResponse().getStatus());
        JsonNode vectorOnly = json(vectorOnlyResult);
        assertEquals(0, vectorOnly.path("sources").path("graph").asInt());
        assertTrue(vectorOnly.path("sources").path("vector").asInt() >= 1);
        JsonNode vectorEvidence = vectorOnly.path("evidence").get(0);
        assertEquals("VECTOR", vectorEvidence.path("type").asText());
        assertEquals("demo.txt", vectorEvidence.path("source").asText());
        assertTrue(vectorEvidence.path("similarity").asDouble() >= 0.0d);
        assertTrue(vectorEvidence.path("confidence").isMissingNode(), "向量证据不带置信度字段");
        assertEquals(documentId, vectorEvidence.path("metadata").path("documentId").asText());
        assertTrue(vectorEvidence.path("evidenceId").asText().startsWith("vec:"));

        // 省略 sources 时默认同时检索向量与图谱
        MvcResult defaultRetrieve = postJson(KNOWLEDGE_BASE + "/retrieve", tenant, null,
                Map.of("query", "智能报表"));
        assertEquals(200, defaultRetrieve.getResponse().getStatus());
        JsonNode defaultBody = json(defaultRetrieve);
        assertTrue(defaultBody.path("sources").path("graph").asInt() >= 1);
        assertEquals(0, defaultBody.path("sources").path("metric").asInt());

        // 其他租户检索不到该文档证据
        MvcResult otherRetrieve = postJson(KNOWLEDGE_BASE + "/retrieve", otherTenant, null,
                Map.of("query", "智能报表", "sources", List.of("vector", "graph")));
        assertEquals(200, otherRetrieve.getResponse().getStatus());
        assertEquals(0, json(otherRetrieve).path("count").asInt(), "统一检索按租户隔离");

        // 校验：缺查询、非法来源、非法 topK、非法 minSimilarity、缺租户头
        MvcResult missingQuery = postJson(KNOWLEDGE_BASE + "/retrieve", tenant, null, Map.of("topK", 5));
        assertEquals(400, missingQuery.getResponse().getStatus());
        assertError(missingQuery, 40001, "VALIDATION_ERROR");

        MvcResult badSource = postJson(KNOWLEDGE_BASE + "/retrieve", tenant, null,
                Map.of("query", "智能报表", "sources", List.of("unknown")));
        assertEquals(400, badSource.getResponse().getStatus());
        assertError(badSource, 40001, "VALIDATION_ERROR");

        MvcResult badTopK = postJson(KNOWLEDGE_BASE + "/retrieve", tenant, null,
                Map.of("query", "智能报表", "topK", 0));
        assertEquals(400, badTopK.getResponse().getStatus());
        assertError(badTopK, 40001, "VALIDATION_ERROR");

        MvcResult badSimilarity = postJson(KNOWLEDGE_BASE + "/retrieve", tenant, null,
                Map.of("query", "智能报表", "minSimilarity", 2.0d));
        assertEquals(400, badSimilarity.getResponse().getStatus());
        assertError(badSimilarity, 40001, "VALIDATION_ERROR");

        MvcResult missingTenant = mockMvc.perform(MockMvcRequestBuilders.post(KNOWLEDGE_BASE + "/retrieve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("query", "智能报表"))))
                .andReturn();
        assertEquals(400, missingTenant.getResponse().getStatus());
        assertError(missingTenant, 40001, "VALIDATION_ERROR");
    }

    // ------------------------------------------------------------------ 统一检索指标来源

    @Test
    void knowledgeRetrieveSupportsMetricSourceWithValidation() throws Exception {
        String tenant = uniqueTenant("metric-retrieve");
        String otherTenant = uniqueTenant("metric-retrieve-other");
        String metricName = "quarter_revenue";
        Instant from = Instant.parse("2026-01-01T00:00:00Z");
        Instant to = Instant.parse("2026-04-01T00:00:00Z");
        metricStore.write(List.of(
                new MetricPoint(tenant, metricName, Instant.parse("2026-02-01T00:00:00Z"),
                        Map.of("region", "east", "product", "erp"), 120.0d),
                new MetricPoint(tenant, metricName, Instant.parse("2026-02-15T00:00:00Z"),
                        Map.of("region", "east", "product", "erp"), 80.0d),
                new MetricPoint(tenant, metricName, Instant.parse("2026-02-20T00:00:00Z"),
                        Map.of("region", "west", "product", "crm"), 50.0d),
                new MetricPoint(otherTenant, metricName, Instant.parse("2026-02-10T00:00:00Z"),
                        Map.of("region", "east", "product", "erp"), 999.0d)));

        // 仅 metric 来源：按时间范围、分组与过滤条件返回指标聚合证据
        MvcResult metricResult = postJson(KNOWLEDGE_BASE + "/retrieve", tenant, null, Map.of(
                "query", "华东区季度收入",
                "topK", 5,
                "sources", List.of("metric"),
                "metricName", metricName,
                "from", from.toString(),
                "to", to.toString(),
                "groupBy", List.of("region"),
                "filters", Map.of("product", "erp")));
        assertEquals(200, metricResult.getResponse().getStatus());
        JsonNode metricBody = json(metricResult);
        assertEquals(tenant, metricBody.path("tenantId").asText());
        assertEquals(0, metricBody.path("sources").path("vector").asInt());
        assertEquals(0, metricBody.path("sources").path("graph").asInt());
        assertEquals(1, metricBody.path("sources").path("metric").asInt(), "过滤后仅命中 east 分组");
        JsonNode metricEvidence = metricBody.path("evidence").get(0);
        assertEquals("METRIC", metricEvidence.path("type").asText());
        assertTrue(metricEvidence.path("snippet").asText().contains(metricName));
        assertTrue(metricEvidence.path("snippet").asText().contains("region=east"));
        assertTrue(metricEvidence.path("snippet").asText().contains("sum=200"));
        assertTrue(metricEvidence.path("snippet").asText().contains("count=2"));
        assertEquals(2, metricEvidence.path("metadata").path("totalPoints").asInt(), "过滤后命中租户内 2 个指标点，跨租户点不参与聚合");

        // 组合来源：vector/graph/metric 可同时启用并各自返回证据
        MvcResult combinedResult = postJson(KNOWLEDGE_BASE + "/retrieve", tenant, null, Map.of(
                "query", "华东区季度收入",
                "topK", 5,
                "sources", List.of("vector", "graph", "metric"),
                "metricName", metricName,
                "from", from.toString(),
                "to", to.toString(),
                "groupBy", List.of("region")));
        assertEquals(200, combinedResult.getResponse().getStatus());
        JsonNode combinedBody = json(combinedResult);
        assertEquals(2, combinedBody.path("sources").path("metric").asInt(), "未过滤时返回 east/west 两个分组");
        assertEquals(combinedBody.path("count").asInt(), combinedBody.path("evidence").size());

        // 缺指标名称：可读 400 且指出字段
        MvcResult missingMetricName = postJson(KNOWLEDGE_BASE + "/retrieve", tenant, null,
                Map.of("query", "华东区季度收入", "sources", List.of("metric")));
        assertEquals(400, missingMetricName.getResponse().getStatus());
        assertError(missingMetricName, 40001, "VALIDATION_ERROR");
        assertEquals("metricName", json(missingMetricName).path("error").path("details").path("field").asText());

        // 缺起止时间：可读 400 且指出字段
        MvcResult missingFrom = postJson(KNOWLEDGE_BASE + "/retrieve", tenant, null, Map.of(
                "query", "华东区季度收入", "sources", List.of("metric"), "metricName", metricName,
                "to", to.toString()));
        assertEquals(400, missingFrom.getResponse().getStatus());
        assertError(missingFrom, 40001, "VALIDATION_ERROR");
        assertEquals("from", json(missingFrom).path("error").path("details").path("field").asText());

        // 非法时间格式：可读 400 且指出字段
        MvcResult badTime = postJson(KNOWLEDGE_BASE + "/retrieve", tenant, null, Map.of(
                "query", "华东区季度收入", "sources", List.of("metric"), "metricName", metricName,
                "from", "not-a-time", "to", to.toString()));
        assertEquals(400, badTime.getResponse().getStatus());
        assertError(badTime, 40001, "VALIDATION_ERROR");
        assertEquals("from", json(badTime).path("error").path("details").path("field").asText());
    }

    // ------------------------------------------------------------------ 辅助方法

    private MvcResult getCall(String path, String tenantId) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.get(path)
                        .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                        .header(TraceFilter.HEADER_USER_ID, "console-user"))
                .andReturn();
    }

    private MvcResult getParams(String path, String tenantId, Map<String, String> params) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.get(path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-user");
        for (Map.Entry<String, String> entry : params.entrySet()) {
            builder.param(entry.getKey(), entry.getValue());
        }
        return mockMvc.perform(builder).andReturn();
    }

    private MvcResult postJson(String path, String tenantId, String traceId, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.post(path)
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

    private static String uniqueTenant(String prefix) {
        return prefix + "-" + uniqueSuffix();
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
