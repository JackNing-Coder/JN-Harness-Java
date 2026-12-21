package com.jn.harness.knowledge;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.knowledge.local.HashedTextEmbedder;
import com.jn.harness.knowledge.local.LocalDocumentStore;
import com.jn.harness.knowledge.local.LocalGraphStore;
import com.jn.harness.knowledge.local.LocalMetricStore;
import com.jn.harness.knowledge.local.LocalVectorStore;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphEdge;
import com.jn.harness.knowledge.model.GraphNode;
import com.jn.harness.knowledge.model.MetricPoint;
import com.jn.harness.knowledge.model.VectorRecord;
import com.jn.harness.knowledge.port.TextEmbedder;
import com.jn.harness.knowledge.query.GraphQueryService;
import com.jn.harness.knowledge.query.MetricQueryService;
import com.jn.harness.knowledge.retrieval.KnowledgeRetrievalService;
import com.jn.harness.knowledge.tools.ConclusionService;
import com.jn.harness.knowledge.tools.LocalStressTestPort;
import com.jn.harness.knowledge.tools.PlatformRiskLevel;
import com.jn.harness.knowledge.tools.PlatformToolCall;
import com.jn.harness.knowledge.tools.PlatformToolCatalog;
import com.jn.harness.knowledge.tools.PlatformToolDefinition;
import com.jn.harness.knowledge.tools.ReportGenerationService;
import com.jn.harness.knowledge.tools.StressTestJob;
import com.jn.harness.knowledge.tools.StressTestService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 平台工具目录测试：工具元数据、证据检索、图谱查询、结论落库、报告生成与压测触发。 */
class PlatformToolCatalogTest {

    private static final Instant FIXED_TIME = Instant.parse("2026-03-01T00:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_TIME, ZoneOffset.UTC);
    private static final PlatformToolCall CALL =
            new PlatformToolCall("tenant-a", "u-1", "report-gen", "exec-1", "trace-1");

    @Test
    void definitionsDeclareRiskLevelSchemaResourceScopeAndGuardrails() {
        Fixture fixture = new Fixture();

        List<PlatformToolDefinition> definitions = fixture.catalog.definitions();
        assertThat(definitions).hasSize(5);
        assertThat(definitions).extracting(PlatformToolDefinition::toolId).containsExactlyInAnyOrder(
                PlatformToolCatalog.TOOL_EVIDENCE_SEARCH, PlatformToolCatalog.TOOL_GRAPH_QUERY,
                PlatformToolCatalog.TOOL_CONCLUSION_PERSIST, PlatformToolCatalog.TOOL_REPORT_GENERATE,
                PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER);
        assertThat(fixture.catalog.find(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH)).isPresent();
        assertThat(fixture.catalog.find("missing_tool")).isEmpty();
        assertThat(fixture.catalog.find("  ")).isEmpty();

        assertThat(riskOf(fixture, PlatformToolCatalog.TOOL_EVIDENCE_SEARCH)).isEqualTo(PlatformRiskLevel.L0);
        assertThat(riskOf(fixture, PlatformToolCatalog.TOOL_GRAPH_QUERY)).isEqualTo(PlatformRiskLevel.L0);
        assertThat(riskOf(fixture, PlatformToolCatalog.TOOL_CONCLUSION_PERSIST)).isEqualTo(PlatformRiskLevel.L1);
        assertThat(riskOf(fixture, PlatformToolCatalog.TOOL_REPORT_GENERATE)).isEqualTo(PlatformRiskLevel.L1);
        assertThat(riskOf(fixture, PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER)).isEqualTo(PlatformRiskLevel.L2);
        assertThat(PlatformRiskLevel.L2.requiresApproval()).isTrue();
        assertThat(PlatformRiskLevel.L1.requiresApproval()).isFalse();
        assertThat(PlatformRiskLevel.L3.executable()).isFalse();
        assertThat(PlatformRiskLevel.parse("l2")).isEqualTo(PlatformRiskLevel.L2);
        assertThatThrownBy(() -> PlatformRiskLevel.parse(null))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "riskLevel"));
        assertThatThrownBy(() -> PlatformRiskLevel.parse("UNKNOWN"))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "riskLevel"));

        Set<String> guardrailKeys = Set.of("side_effect", "reversibility", "blast_radius", "data_class",
                "requires_ticket", "approval_mode", "audit_level", "idempotent", "network_access");
        for (PlatformToolDefinition definition : definitions) {
            assertThat(definition.name()).isNotBlank();
            assertThat(definition.description()).isNotBlank();
            assertThat(definition.resourceScope()).isEqualTo("tenant");
            assertThat(definition.inputSchema()).containsEntry("type", "object");
            Map<String, Object> properties = map(definition.inputSchema().get("properties"));
            assertThat(properties).isNotEmpty();
            assertThat(properties).doesNotContainKeys("limit", "unsafe_command", "force_delete");
            List<?> required = (List<?>) definition.inputSchema().get("required");
            assertThat(required).isNotNull();
            for (Object parameter : required) {
                assertThat(properties).containsKey(String.valueOf(parameter));
            }
            assertThat(definition.guardrails()).hasSize(9);
            assertThat(definition.guardrails().keySet()).containsExactlyInAnyOrderElementsOf(guardrailKeys);
            for (String field : PlatformToolDefinition.REQUIRED_GUARDRAILS) {
                assertThat(definition.guardrails().get(field)).isNotBlank();
            }
        }

        // 定义校验：护栏缺项、必填参数未声明与缺失处理实现均被拒绝
        Map<String, Object> validSchema = Map.of(
                "type", "object",
                "properties", Map.of("name", Map.of("type", "string")),
                "required", List.of("name"));
        Map<String, String> validGuardrails = Map.of(
                "side_effect", "none", "reversibility", "read_only", "blast_radius", "tenant",
                "data_class", "internal", "requires_ticket", "false");
        assertThatThrownBy(() -> new PlatformToolDefinition("t", "n", "d", validSchema, PlatformRiskLevel.L0,
                "tenant", Map.of("side_effect", "none"), (args, call) -> null))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "guardrails.reversibility"));
        assertThatThrownBy(() -> new PlatformToolDefinition("t", "n", "d",
                Map.of("type", "object", "properties", Map.of(), "required", List.of("name")),
                PlatformRiskLevel.L0, "tenant", validGuardrails, (args, call) -> null))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "inputSchema.required"));
        assertThatThrownBy(() -> new PlatformToolDefinition("t", "n", "d", validSchema, PlatformRiskLevel.L0,
                "tenant", validGuardrails, null))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "handler"));
        assertThatThrownBy(() -> new PlatformToolCall(" ", "u-1", "a", "e", "t"))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "tenantId"));

        // 执行未知工具与缺失调用上下文
        assertThatThrownBy(() -> fixture.catalog.execute("unknown_tool", Map.of(), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.TOOL_NOT_REGISTERED);
                    assertThat(ex.detail("toolId")).contains("unknown_tool");
                });
        assertThatThrownBy(() -> fixture.catalog.execute(" ", Map.of(), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "toolId"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_GRAPH_QUERY, Map.of(), null))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "call"));
    }

    @Test
    void evidenceSearchTool_returnsTraceableEvidenceAndSupportsClassificationAndMetricSources() {
        Fixture fixture = new Fixture();

        Map<String, Object> combined = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                args("query", "登录认证 安全基线", "classification", "INTERNAL", "topK", 5,
                        "fromType", "测评项", "fromName", "登录认证", "toType", "政策条款", "toName", "安全基线",
                        "metricName", "login_success_rate",
                        "from", "2026-01-01T00:00:00Z", "to", "2026-02-01T00:00:00Z",
                        "groupBy", List.of("module")),
                CALL));

        assertThat(combined).containsEntry("tenantId", "tenant-a")
                .containsEntry("query", "登录认证 安全基线")
                .containsEntry("classification", "INTERNAL");
        Map<String, Object> sources = map(combined.get("sources"));
        assertThat((Integer) sources.get("vector")).isPositive();
        assertThat(sources).containsEntry("graph", 1).containsEntry("metric", 2);
        int expectedCount = (Integer) sources.get("vector") + 1 + 2;
        assertThat(combined.get("count")).isEqualTo(expectedCount);

        List<Map<String, Object>> evidence = listOfMaps(combined.get("evidence"));
        assertThat(evidence).hasSize(expectedCount);
        List<Object> evidenceIds = (List<Object>) combined.get("evidenceIds");
        assertThat(evidenceIds).hasSize(expectedCount);
        for (int i = 0; i < evidence.size(); i++) {
            Map<String, Object> item = evidence.get(i);
            assertThat(item.get("evidenceId")).isEqualTo(evidenceIds.get(i));
            assertThat((String) item.get("evidenceId")).isNotBlank();
            assertThat(item.get("type")).isNotNull();
            assertThat(item).containsKeys("metadata");
        }
        assertThat(evidence).extracting(item -> item.get("type"))
                .contains("VECTOR", "GRAPH", "METRIC");
        assertThat(evidence).allSatisfy(item -> {
            Map<String, Object> metadata = map(item.get("metadata"));
            assertThat(metadata.get("documentId")).isNotEqualTo("doc-secret");
            assertThat(metadata.get("documentId")).isNotEqualTo("doc-cb");
            assertThat(metadata.get("tenantId")).isNotEqualTo("tenant-b");
        });
        Map<String, Object> graphEvidence = evidence.stream()
                .filter(item -> "GRAPH".equals(item.get("type")))
                .findFirst().orElseThrow();
        assertThat((String) graphEvidence.get("snippet"))
                .contains("测评项[登录认证]").contains("政策条款[安全基线]");
        assertThat(graphEvidence.get("confidence")).isEqualTo(0.9d);
        Map<String, Object> payMetric = evidence.stream()
                .filter(item -> "METRIC".equals(item.get("type")))
                .filter(item -> String.valueOf(item.get("snippet")).contains("module=pay"))
                .findFirst().orElseThrow();
        assertThat(map(payMetric.get("metadata")))
                .containsEntry("sum", 190.0d)
                .containsEntry("avg", 95.0d)
                .containsEntry("count", 2L);

        // PUBLIC 请求只返回 PUBLIC 文档，INTERNAL 图谱节点不可见
        Map<String, Object> publicResult = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                args("query", "登录认证", "classification", "PUBLIC"), CALL));
        assertThat(publicResult.get("classification")).isEqualTo("PUBLIC");
        Map<String, Object> publicSources = map(publicResult.get("sources"));
        assertThat((Integer) publicSources.get("vector")).isPositive();
        assertThat(publicSources).containsEntry("graph", 0).containsEntry("metric", 0);
        assertThat(listOfMaps(publicResult.get("evidence"))).allSatisfy(item -> {
            assertThat(item.get("type")).isEqualTo("VECTOR");
            assertThat(map(item.get("metadata"))).containsEntry("classification", "PUBLIC")
                    .containsEntry("documentId", "doc-public");
        });

        // 关闭向量与图谱来源时只返回指标证据
        Map<String, Object> metricOnly = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                args("query", "指标", "includeVector", false, "includeGraph", false,
                        "metricName", "login_success_rate",
                        "from", "2026-01-01T00:00:00Z", "to", "2026-02-01T00:00:00Z",
                        "groupBy", List.of("module")),
                CALL));
        assertThat(map(metricOnly.get("sources"))).containsEntry("vector", 0)
                .containsEntry("graph", 0).containsEntry("metric", 2);
        assertThat(listOfMaps(metricOnly.get("evidence")))
                .allSatisfy(item -> assertThat(item.get("type")).isEqualTo("METRIC"));

        // 参数校验错误
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                args("topK", 5), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "query"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                args("query", "登录", "topK", 100), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "topK"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                args("query", "登录", "fromName", "登录认证"), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "toName"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                args("query", "登录", "includeMetric", true), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "metricName"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_EVIDENCE_SEARCH,
                args("query", "登录", "metricName", "login_success_rate",
                        "from", "not-a-time", "to", "2026-02-01T00:00:00Z"), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "from"));
    }

    @Test
    void graphQueryTool_returnsPathsAndNodesWithinTenantAndClassification() {
        Fixture fixture = new Fixture();

        // 路径模式：起止实体关联路径与置信度、节点属性、关系边属性
        Map<String, Object> pathResult = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_GRAPH_QUERY,
                args("fromType", "测评项", "fromName", "登录认证", "toType", "政策条款", "toName", "安全基线"),
                CALL));
        assertThat(pathResult).containsEntry("tenantId", "tenant-a")
                .containsEntry("mode", "path")
                .containsEntry("classification", "INTERNAL")
                .containsEntry("count", 1);
        List<Map<String, Object>> paths = listOfMaps(pathResult.get("paths"));
        assertThat(paths).hasSize(1);
        Map<String, Object> path = paths.get(0);
        assertThat((String) path.get("summary"))
                .contains("测评项[登录认证]").contains("依据").contains("政策条款[安全基线]");
        assertThat(path.get("confidence")).isEqualTo(0.9d);
        List<Map<String, Object>> nodes = listOfMaps(path.get("nodes"));
        assertThat(nodes).hasSize(2);
        assertThat(map(nodes.get(0).get("properties"))).containsEntry("owner", "security-team");
        List<Map<String, Object>> edges = listOfMaps(path.get("edges"));
        assertThat(edges).hasSize(1);
        assertThat(edges.get(0)).containsEntry("type", "依据");
        assertThat(map(edges.get(0).get("properties"))).containsEntry("weight", 0.9d);

        // 节点模式：按关键字检索实体节点
        Map<String, Object> nodeResult = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_GRAPH_QUERY,
                args("keyword", "登录"), CALL));
        assertThat(nodeResult).containsEntry("mode", "node").containsEntry("keyword", "登录");
        assertThat(nodeResult.get("count")).isEqualTo(2);
        Map<String, Object> loginNode = listOfMaps(nodeResult.get("nodes")).stream()
                .filter(node -> "登录认证".equals(node.get("name")))
                .findFirst().orElseThrow();
        assertThat(loginNode).containsEntry("type", "测评项")
                .containsEntry("documentId", "doc-a")
                .containsEntry("classification", "INTERNAL");
        assertThat(map(loginNode.get("properties"))).containsEntry("owner", "security-team");

        // 密级过滤与租户隔离
        Map<String, Object> publicNodes = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_GRAPH_QUERY,
                args("keyword", "登录", "classification", "PUBLIC"), CALL));
        assertThat(publicNodes.get("count")).isEqualTo(0);
        PlatformToolCall tenantBCall =
                new PlatformToolCall("tenant-b", "u-2", "rag-chat", "exec-b", "trace-b");
        Map<String, Object> tenantBPaths = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_GRAPH_QUERY,
                args("fromType", "测评项", "fromName", "登录认证", "toType", "政策条款", "toName", "安全基线"),
                tenantBCall));
        assertThat(tenantBPaths.get("count")).isEqualTo(0);
        Map<String, Object> tenantBNode = listOfMaps(map(fixture.catalog.execute(
                PlatformToolCatalog.TOOL_GRAPH_QUERY, args("keyword", "登录认证"), tenantBCall)).get("nodes"))
                .stream().filter(node -> "登录认证".equals(node.get("name"))).findFirst().orElseThrow();
        assertThat(tenantBNode).containsEntry("documentId", "doc-cb");
        assertThat(map(tenantBNode.get("properties"))).containsEntry("owner", "tenant-b-team");

        // 参数校验错误
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_GRAPH_QUERY, Map.of(), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "keyword"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_GRAPH_QUERY,
                args("fromType", "测评项"), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "toName"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_GRAPH_QUERY,
                args("keyword", "登录", "topK", 0), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "topK"));
    }

    @Test
    void conclusionPersistTool_bindsExecutionEvidenceAndApprovalStatusAndTracesEvidence() {
        Fixture fixture = new Fixture();

        Map<String, Object> first = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_CONCLUSION_PERSIST,
                args("content", "登录认证需启用多因素校验", "evidenceIds", List.of("ev-1", "ev-2"),
                        "approvalStatus", "APPROVED"),
                CALL));
        assertThat((String) first.get("conclusionId")).startsWith("concl-");
        assertThat(first).containsEntry("executionId", "exec-1")
                .containsEntry("tenantId", "tenant-a")
                .containsEntry("agentId", "report-gen")
                .containsEntry("content", "登录认证需启用多因素校验")
                .containsEntry("evidenceIds", List.of("ev-1", "ev-2"))
                .containsEntry("approvalStatus", "APPROVED")
                .containsEntry("traceId", "trace-1")
                .containsEntry("createdAt", FIXED_TIME);

        // 第二次落库：执行标识与 Agent 取自调用上下文，审核状态默认待审核
        Map<String, Object> second = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_CONCLUSION_PERSIST,
                args("content", "补充证据与结论", "evidenceIds", List.of("ev-2", "ev-3")), CALL));
        assertThat(second).containsEntry("executionId", "exec-1")
                .containsEntry("agentId", "report-gen")
                .containsEntry("approvalStatus", "PENDING_REVIEW");
        assertThat((String) second.get("conclusionId")).isNotEqualTo(first.get("conclusionId"));

        ConclusionService conclusionService = fixture.catalog.conclusionService();
        assertThat(conclusionService.findByExecution("tenant-a", "exec-1")).hasSize(2);
        assertThat(conclusionService.evidenceIdsForExecution("tenant-a", "exec-1"))
                .containsExactly("ev-1", "ev-2", "ev-3");
        assertThat(conclusionService.listByTenant("tenant-a")).hasSize(2);
        assertThat(conclusionService.findByExecution("tenant-b", "exec-1")).isEmpty();
        assertThat(conclusionService.evidenceIdsForExecution("tenant-b", "exec-1")).isEmpty();
        assertThat(conclusionService.listByTenant("tenant-b")).isEmpty();

        // 参数中的执行标识优先于调用上下文
        Map<String, Object> override = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_CONCLUSION_PERSIST,
                args("executionId", "exec-override", "agentId", "rag-chat", "content", "独立结论",
                        "evidenceIds", List.of("ev-9")),
                CALL));
        assertThat(override).containsEntry("executionId", "exec-override")
                .containsEntry("agentId", "rag-chat");
        assertThat(conclusionService.findByExecution("tenant-a", "exec-override")).hasSize(1);
        assertThat(conclusionService.evidenceIdsForExecution("tenant-a", "exec-override"))
                .containsExactly("ev-9");

        // 参数校验错误
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_CONCLUSION_PERSIST,
                args("evidenceIds", List.of("ev-1")), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "content"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_CONCLUSION_PERSIST,
                args("content", "缺少证据", "evidenceIds", List.of()), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "evidenceIds"));
        PlatformToolCall noExecution = new PlatformToolCall("tenant-a", "u-1", "report-gen", "  ", "trace-1");
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_CONCLUSION_PERSIST,
                args("content", "缺少执行", "evidenceIds", List.of("ev-1")), noExecution))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "executionId"));
        PlatformToolCall noAgent = new PlatformToolCall("tenant-a", "u-1", null, "exec-1", "trace-1");
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_CONCLUSION_PERSIST,
                args("content", "缺少 Agent", "evidenceIds", List.of("ev-1")), noAgent))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "agentId"));
    }

    @Test
    void reportGenerateTool_writesReportArtifactAndReturnsLocation() {
        Fixture fixture = new Fixture();

        // Markdown 报告：文件写入对象存储，返回报告标识与可访问位置
        Map<String, Object> markdown = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_REPORT_GENERATE,
                args("title", "登录认证安全评估报告", "content", "评估结论正文",
                        "evidenceIds", List.of("ev-1", "ev-2")),
                CALL));
        String markdownReportId = (String) markdown.get("reportId");
        String markdownObjectKey = (String) markdown.get("objectKey");
        assertThat(markdownReportId).startsWith("report-");
        assertThat(markdownObjectKey).startsWith("reports/").endsWith(".md");
        assertThat(markdown).containsEntry("title", "登录认证安全评估报告")
                .containsEntry("tenantId", "tenant-a")
                .containsEntry("contentType", "text/markdown;charset=UTF-8")
                .containsEntry("executionId", "exec-1")
                .containsEntry("createdAt", FIXED_TIME)
                .containsEntry("location", "harness-knowledge/tenant-a/" + markdownObjectKey);
        assertThat(((Number) markdown.get("sizeBytes")).longValue()).isPositive();

        Optional<byte[]> stored = fixture.documentStore.get("tenant-a", markdownObjectKey);
        assertThat(stored).isPresent();
        String markdownBody = new String(stored.orElseThrow(), StandardCharsets.UTF_8);
        assertThat(markdownBody).contains("# 登录认证安全评估报告")
                .contains("执行标识: exec-1")
                .contains("评估结论正文")
                .contains("- ev-1")
                .contains("- ev-2");
        assertThat(fixture.documentStore.get("tenant-b", markdownObjectKey)).isEmpty();

        // JSON 报告：结构化载荷写入，格式与扩展名对应
        Map<String, Object> json = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_REPORT_GENERATE,
                args("title", "JSON 报告", "content", "结构化正文", "format", "json",
                        "executionId", "exec-json", "evidenceIds", List.of("ev-9")),
                CALL));
        String jsonObjectKey = (String) json.get("objectKey");
        assertThat(jsonObjectKey).startsWith("reports/").endsWith(".json");
        assertThat(json).containsEntry("contentType", "application/json;charset=UTF-8")
                .containsEntry("executionId", "exec-json")
                .containsEntry("location", "harness-knowledge/tenant-a/" + jsonObjectKey);
        Optional<byte[]> jsonStored = fixture.documentStore.get("tenant-a", jsonObjectKey);
        assertThat(jsonStored).isPresent();
        Map<String, Object> payload = JsonUtils.toMap(
                new String(jsonStored.orElseThrow(), StandardCharsets.UTF_8));
        assertThat(payload).containsEntry("title", "JSON 报告")
                .containsEntry("content", "结构化正文")
                .containsEntry("executionId", "exec-json")
                .containsEntry("evidenceIds", List.of("ev-9"))
                .containsEntry("generatedAt", FIXED_TIME.toString());

        // 参数校验错误
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_REPORT_GENERATE,
                args("content", "缺少标题"), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "title"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_REPORT_GENERATE,
                args("title", "缺少正文"), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "content"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_REPORT_GENERATE,
                args("title", "非法格式", "content", "正文", "format", "pdf"), CALL))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "format"));
    }

    @Test
    void stressTriggerTool_submitsJobWithIdentifierAndStatusAndCanBeQueried() {
        Fixture fixture = new Fixture();
        PlatformToolCall call =
                new PlatformToolCall("tenant-a", "u-1", "stress-orchestration", "exec-1", "trace-1");

        Map<String, Object> response = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER,
                args("target", "https://staging.example.test/api", "threads", 20,
                        "durationSeconds", 120, "rampUpSeconds", 10),
                call));
        String jobId = (String) response.get("jobId");
        assertThat(jobId).startsWith("stress-");
        assertThat(response).containsEntry("status", StressTestJob.STATUS_SUBMITTED)
                .containsEntry("tenantId", "tenant-a")
                .containsEntry("target", "https://staging.example.test/api")
                .containsEntry("threads", 20)
                .containsEntry("durationSeconds", 120)
                .containsEntry("rampUpSeconds", 10)
                .containsEntry("executionId", "exec-1")
                .containsEntry("agentId", "stress-orchestration")
                .containsEntry("createdAt", FIXED_TIME);

        // 任务可按任务标识查询并按租户隔离
        StressTestService stressTestService = fixture.catalog.stressTestService();
        Optional<StressTestJob> found = stressTestService.find("tenant-a", jobId);
        assertThat(found).isPresent();
        StressTestJob job = found.orElseThrow();
        assertThat(job.jobId()).isEqualTo(jobId);
        assertThat(job.status()).isEqualTo("SUBMITTED");
        assertThat(job.traceId()).isEqualTo("trace-1");
        assertThat(job.threads()).isEqualTo(20);
        assertThat(stressTestService.find("tenant-b", jobId)).isEmpty();
        assertThat(stressTestService.list("tenant-a"))
                .extracting(StressTestJob::jobId).contains(jobId);
        assertThat(stressTestService.list("tenant-b")).isEmpty();

        // 仅提供目标时采用默认并发、时长与爬坡参数
        Map<String, Object> defaults = map(fixture.catalog.execute(PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER,
                args("target", "https://staging.example.test/default"), call));
        assertThat(defaults).containsEntry("threads", 10)
                .containsEntry("durationSeconds", 60)
                .containsEntry("rampUpSeconds", 5)
                .containsEntry("executionId", "exec-1");

        // 参数校验错误
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER,
                Map.of(), call))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "target"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER,
                args("target", "https://staging.example.test/api", "threads", 0), call))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "threads"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER,
                args("target", "https://staging.example.test/api", "threads", 501), call))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "threads"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER,
                args("target", "https://staging.example.test/api", "durationSeconds", 0), call))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "durationSeconds"));
        assertThatThrownBy(() -> fixture.catalog.execute(PlatformToolCatalog.TOOL_JMETER_STRESS_TRIGGER,
                args("target", "https://staging.example.test/api", "rampUpSeconds", -1), call))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "rampUpSeconds"));

        // 查询参数校验错误
        assertThatThrownBy(() -> stressTestService.find(" ", jobId))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "tenantId"));
        assertThatThrownBy(() -> stressTestService.find("tenant-a", " "))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "jobId"));
        assertThatThrownBy(() -> stressTestService.list(" "))
                .isInstanceOfSatisfying(HarnessException.class, ex -> assertValidation(ex, "tenantId"));
    }

    // ------------------------------------------------------------------ 测试辅助

    private static PlatformRiskLevel riskOf(Fixture fixture, String toolId) {
        return fixture.catalog.find(toolId).orElseThrow().riskLevel();
    }

    private static void assertValidation(HarnessException ex, String field) {
        assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
        assertThat(ex.detail("field")).contains(field);
    }

    private static Map<String, Object> args(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOfMaps(Object value) {
        return (List<Map<String, Object>>) value;
    }

    /** 公共测试夹具：预置两租户的向量、图谱、指标数据，并装配平台工具目录。 */
    private static final class Fixture {

        private final LocalDocumentStore documentStore;
        private final PlatformToolCatalog catalog;

        private Fixture() {
            this(createTempDir(), FIXED_CLOCK);
        }

        private static Path createTempDir() {
            try {
                return java.nio.file.Files.createTempDirectory("jn-harness-platform-tools-test");
            } catch (java.io.IOException ex) {
                throw new IllegalStateException("无法创建测试临时目录", ex);
            }
        }

        private Fixture(Path baseDir, Clock clock) {
            LocalVectorStore vectorStore = new LocalVectorStore();
            LocalGraphStore graphStore = new LocalGraphStore();
            LocalMetricStore metricStore = new LocalMetricStore();
            TextEmbedder embedder = new HashedTextEmbedder();
            documentStore = new LocalDocumentStore(baseDir.resolve("knowledge-objects"));

            vectorStore.upsert(List.of(
                    new VectorRecord("tenant-a:doc-a:chunk-0", "tenant-a", "doc-a", "chunk-0", "security.md",
                            "安全基线要求所有登录认证启用多因素校验", "chars[0,120)",
                            Classification.INTERNAL, embedder.embed("安全基线 登录认证 多因素校验"),
                            Map.of("author", "sec-team")),
                    new VectorRecord("tenant-a:doc-b:chunk-0", "tenant-a", "doc-b", "chunk-0", "faq.md",
                            "登录认证常见问题说明", "chars[0,80)", Classification.INTERNAL,
                            embedder.embed("登录认证 常见问题"), Map.of()),
                    new VectorRecord("tenant-a:doc-secret:chunk-0", "tenant-a", "doc-secret", "chunk-0",
                            "secret.md", "机密登录认证绕过分析", "chars[0,60)", Classification.CONFIDENTIAL,
                            embedder.embed("安全基线 登录认证 多因素校验"), Map.of()),
                    new VectorRecord("tenant-a:doc-public:chunk-0", "tenant-a", "doc-public", "chunk-0",
                            "public.md", "公开登录认证使用指南", "chars[0,50)", Classification.PUBLIC,
                            embedder.embed("登录认证 使用指南 公开"), Map.of()),
                    new VectorRecord("tenant-b:doc-cb:chunk-0", "tenant-b", "doc-cb", "chunk-0", "b.md",
                            "租户B安全基线登录认证", "chars[0,60)", Classification.INTERNAL,
                            embedder.embed("安全基线 登录认证 多因素校验"), Map.of())));

            GraphNode login = GraphNode.of("tenant-a", "doc-a", "测评项", "登录认证", Classification.INTERNAL,
                    Map.of("owner", "security-team"));
            GraphNode baseline = GraphNode.of("tenant-a", "doc-a", "政策条款", "安全基线", Classification.INTERNAL,
                    Map.of("clause", "4.2"));
            GraphNode unifiedLogin = GraphNode.of("tenant-a", "doc-b", "业务对象", "统一登录",
                    Classification.INTERNAL, Map.of());
            GraphNode secret = GraphNode.of("tenant-a", "doc-secret", "政策条款", "机密条款",
                    Classification.CONFIDENTIAL, Map.of("clause", "9.9"));
            GraphNode tenantBLogin = GraphNode.of("tenant-b", "doc-cb", "测评项", "登录认证",
                    Classification.INTERNAL, Map.of("owner", "tenant-b-team"));
            graphStore.upsertNodes(List.of(login, baseline, unifiedLogin, secret, tenantBLogin));
            graphStore.upsertEdges(List.of(
                    GraphEdge.of("tenant-a", "doc-a", login, "依据", baseline, Classification.INTERNAL,
                            Map.of("weight", 0.9d)),
                    GraphEdge.of("tenant-a", "doc-b", unifiedLogin, "遵循", baseline, Classification.INTERNAL,
                            Map.of("weight", 0.8d)),
                    GraphEdge.of("tenant-a", "doc-secret", login, "参考", secret, Classification.CONFIDENTIAL,
                            Map.of("weight", 0.8d))));

            Instant jan10 = Instant.parse("2026-01-10T00:00:00Z");
            Instant jan11 = Instant.parse("2026-01-11T00:00:00Z");
            Instant jan12 = Instant.parse("2026-01-12T00:00:00Z");
            metricStore.write(List.of(
                    new MetricPoint("tenant-a", "login_success_rate", jan10, Map.of("module", "pay"), 100d),
                    new MetricPoint("tenant-a", "login_success_rate", jan11, Map.of("module", "pay"), 90d),
                    new MetricPoint("tenant-a", "login_success_rate", jan12, Map.of("module", "order"), 80d),
                    new MetricPoint("tenant-b", "login_success_rate", jan10, Map.of("module", "pay"), 999d)));

            KnowledgeRetrievalService retrievalService =
                    new KnowledgeRetrievalService(vectorStore, graphStore, metricStore, embedder);
            ConclusionService conclusionService = new ConclusionService(clock);
            ReportGenerationService reportGenerationService = new ReportGenerationService(documentStore, clock);
            StressTestService stressTestService = new StressTestService(new LocalStressTestPort(clock));
            catalog = new PlatformToolCatalog(retrievalService,
                    new GraphQueryService(graphStore), new MetricQueryService(metricStore),
                    conclusionService, reportGenerationService, stressTestService);
        }
    }
}
