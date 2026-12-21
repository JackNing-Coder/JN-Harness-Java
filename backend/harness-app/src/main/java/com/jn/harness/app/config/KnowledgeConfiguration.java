package com.jn.harness.app.config;

import com.jn.harness.agent.tools.AgentTool;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.governance.model.Guardrails;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.knowledge.ingest.DocumentIngestionPipeline;
import com.jn.harness.knowledge.local.HashedTextEmbedder;
import com.jn.harness.knowledge.local.LocalDocumentStore;
import com.jn.harness.knowledge.local.LocalGraphStore;
import com.jn.harness.knowledge.local.LocalMetricStore;
import com.jn.harness.knowledge.local.LocalVectorStore;
import com.jn.harness.knowledge.port.DocumentStorePort;
import com.jn.harness.knowledge.port.GraphStorePort;
import com.jn.harness.knowledge.port.MetricStorePort;
import com.jn.harness.knowledge.port.TextEmbedder;
import com.jn.harness.knowledge.port.VectorStorePort;
import com.jn.harness.knowledge.query.GraphQueryService;
import com.jn.harness.knowledge.query.MetricQueryService;
import com.jn.harness.knowledge.retrieval.KnowledgeRetrievalService;
import com.jn.harness.knowledge.tools.ConclusionService;
import com.jn.harness.knowledge.tools.LocalStressTestPort;
import com.jn.harness.knowledge.tools.PlatformToolCall;
import com.jn.harness.knowledge.tools.PlatformToolCatalog;
import com.jn.harness.knowledge.tools.PlatformToolDefinition;
import com.jn.harness.knowledge.tools.ReportGenerationService;
import com.jn.harness.knowledge.tools.StressTestPort;
import com.jn.harness.knowledge.tools.StressTestService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 知识中枢与平台工具的装配配置：
 * 本地存储/向量/图谱/指标端口 → 入库流水线、统一检索与查询服务 → 结论落库、报告生成、压测触发服务 →
 * 平台工具目录映射为治理工具定义并注册到 Agent 工具注册表（经由治理网关执行与审批）。
 */
@Configuration
public class KnowledgeConfiguration {

    @Bean
    public DocumentStorePort documentStorePort(Environment environment) {
        String configured = environment.getProperty("harness.storage.local-dir");
        Path baseDir = configured == null || configured.isBlank()
                ? Path.of(System.getProperty("java.io.tmpdir"), "jn-harness-local")
                : Path.of(configured.trim());
        return new LocalDocumentStore(baseDir.resolve("knowledge"));
    }

    @Bean
    public TextEmbedder textEmbedder() {
        return new HashedTextEmbedder();
    }

    @Bean
    public VectorStorePort vectorStore() {
        return new LocalVectorStore();
    }

    @Bean
    public GraphStorePort graphStore() {
        return new LocalGraphStore();
    }

    @Bean
    public MetricStorePort metricStore() {
        return new LocalMetricStore();
    }

    @Bean
    public DocumentIngestionPipeline documentIngestionPipeline(DocumentStorePort documentStore,
                                                               VectorStorePort vectorStore,
                                                               GraphStorePort graphStore,
                                                               TextEmbedder textEmbedder) {
        return new DocumentIngestionPipeline(documentStore, vectorStore, graphStore, textEmbedder);
    }

    @Bean
    public KnowledgeRetrievalService knowledgeRetrievalService(VectorStorePort vectorStore,
                                                               GraphStorePort graphStore,
                                                               MetricStorePort metricStore,
                                                               TextEmbedder textEmbedder) {
        return new KnowledgeRetrievalService(vectorStore, graphStore, metricStore, textEmbedder);
    }

    @Bean
    public GraphQueryService graphQueryService(GraphStorePort graphStore) {
        return new GraphQueryService(graphStore);
    }

    @Bean
    public MetricQueryService metricQueryService(MetricStorePort metricStore) {
        return new MetricQueryService(metricStore);
    }

    @Bean
    public ConclusionService conclusionService() {
        return new ConclusionService();
    }

    @Bean
    public ReportGenerationService reportGenerationService(DocumentStorePort documentStore) {
        return new ReportGenerationService(documentStore);
    }

    @Bean
    public StressTestPort stressTestPort() {
        return new LocalStressTestPort();
    }

    @Bean
    public StressTestService stressTestService(StressTestPort stressTestPort) {
        return new StressTestService(stressTestPort);
    }

    @Bean
    public PlatformToolCatalog platformToolCatalog(KnowledgeRetrievalService retrievalService,
                                                   GraphQueryService graphQueryService,
                                                   MetricQueryService metricQueryService,
                                                   ConclusionService conclusionService,
                                                   ReportGenerationService reportGenerationService,
                                                   StressTestService stressTestService) {
        return new PlatformToolCatalog(retrievalService, graphQueryService, metricQueryService,
                conclusionService, reportGenerationService, stressTestService);
    }

    /** 将平台工具目录映射为治理工具定义并注册到 Agent 工具注册表，调用经治理网关执行与审批。 */
    @Bean
    public PlatformToolRegistration platformToolRegistration(AgentToolRegistry registry,
                                                             PlatformToolCatalog catalog) {
        List<String> registered = new ArrayList<>();
        for (PlatformToolDefinition platformDefinition : catalog.definitions()) {
            RiskLevel riskLevel = RiskLevel.valueOf(platformDefinition.riskLevel().name());
            ToolDefinition governanceDefinition = new ToolDefinition(
                    platformDefinition.toolId(), platformDefinition.name(), platformDefinition.description(),
                    platformDefinition.inputSchema(), riskLevel, Guardrails.of(platformDefinition.guardrails()),
                    platformDefinition.resourceScope(), true);
            String toolId = platformDefinition.toolId();
            AgentTool handler = (arguments, context) -> catalog.execute(toolId, arguments,
                    new PlatformToolCall(context.tenantId(), context.userId(), context.agentId(),
                            context.executionId(), context.traceId()));
            registry.register(governanceDefinition, handler);
            registered.add(toolId);
        }
        return new PlatformToolRegistration(registered);
    }
}
