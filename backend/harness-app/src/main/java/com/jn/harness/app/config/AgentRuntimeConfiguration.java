package com.jn.harness.app.config;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.execution.ExecutionStore;
import com.jn.harness.agent.loop.AgentLoop;
import com.jn.harness.agent.loop.RetryPolicy;
import com.jn.harness.agent.middleware.MemoryInjectionMiddleware;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.middleware.SkillInjectionMiddleware;
import com.jn.harness.agent.middleware.ToolGovernanceMiddleware;
import com.jn.harness.agent.model.AgentModel;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.app.runtime.GatewayAgentModel;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.llm.LlmGatewayService;
import com.jn.harness.llm.auth.VirtualKeyService;
import com.jn.harness.llm.cache.HashedBagEmbedding;
import com.jn.harness.llm.cache.SemanticCache;
import com.jn.harness.llm.client.DeterministicStubModelClient;
import com.jn.harness.llm.metering.MeteringService;
import com.jn.harness.llm.quota.QuotaService;
import com.jn.harness.llm.resilience.ResiliencePolicy;
import com.jn.harness.llm.resilience.ResilientModelInvoker;
import com.jn.harness.llm.routing.BackendEndpoint;
import com.jn.harness.llm.routing.LogicalModelDefinition;
import com.jn.harness.llm.routing.ModelRegistry;
import com.jn.harness.llm.routing.ModelRouter;
import com.jn.harness.llm.standalone.LlmGatewayController;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.log.StructuredLogCollector;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.observability.trace.Tracer;
import com.jn.harness.protocol.agui.AgUiBridge;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.time.Clock;

/**
 * Agent 运行时与 LLM 网关的装配配置：
 * 治理门面/执行网关/可插拔工具注册表 → 多租户 LLM 网关（本地确定性模型桩兜底）→
 * 垂直 Agent 目录（对演示租户启用六类内置 Agent）→ Middleware 治理钩子链 → Agent Loop 与运行时服务。
 */
@Configuration
@Import(LlmGatewayController.class)
public class AgentRuntimeConfiguration {

    /** local 演示租户：默认启用六类内置垂直 Agent。 */
    public static final String DEMO_TENANT = "demo-tenant";

    @Bean
    public GovernanceFacade governanceFacade() {
        return GovernanceFacade.createDefault(new LocalAtomicStore(), Clock.systemUTC());
    }

    @Bean
    public ExecutionGateway executionGateway(GovernanceFacade governanceFacade, AuditService auditService,
                                             MetricsService metricsService, Tracer tracer) {
        return new ExecutionGateway(governanceFacade, auditService, metricsService, tracer);
    }

    @Bean
    public AgentToolRegistry agentToolRegistry(GovernanceFacade governanceFacade, ExecutionGateway executionGateway) {
        // 阶段 4 仅提供工具注册与治理通道，业务工具（证据检索/指标查询/报告生成等）由后续阶段注册
        return new AgentToolRegistry(governanceFacade, executionGateway);
    }

    @Bean
    public VirtualKeyService virtualKeyService() {
        return new VirtualKeyService();
    }

    @Bean
    public MeteringService meteringService() {
        return new MeteringService();
    }

    @Bean
    public QuotaService quotaService() {
        return new QuotaService();
    }

    @Bean
    public SemanticCache semanticCache() {
        return new SemanticCache(new HashedBagEmbedding(), SemanticCache.DEFAULT_THRESHOLD);
    }

    @Bean
    public ModelRegistry modelRegistry() {
        ModelRegistry registry = new ModelRegistry();
        // 本地确定性模型桩后端（7B / 72B / 对话 / 降级）
        registry.registerBackend(BackendEndpoint.stub("stub-small", "qwen2.5-7b-stub"));
        registry.registerBackend(BackendEndpoint.stub("stub-large", "qwen2.5-72b-stub"));
        registry.registerBackend(BackendEndpoint.stub("stub-chat", "deepseek-chat-stub"));
        registry.registerBackend(BackendEndpoint.stub("stub-fallback", "qwen-max-stub"));

        // 报告生成：默认 72B 大模型，章节摘要走 7B 小模型，失败降级
        registry.registerLogicalModel(LogicalModelDefinition.of("report-gen", "stub-large")
                .withScene("chapter-summary", "stub-small")
                .withScene("report-draft", "stub-large")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(true));

        // 知识问答：默认对话后端，政策 FAQ 走小模型，开启语义缓存
        registry.registerLogicalModel(LogicalModelDefinition.of("rag-chat", "stub-chat")
                .withScene("faq", "stub-small")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(true));

        // 客户跟进：默认对话后端
        registry.registerLogicalModel(LogicalModelDefinition.of("customer-followup", "stub-chat")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(false));

        // 压测编排：默认 72B 大模型
        registry.registerLogicalModel(LogicalModelDefinition.of("stress-orchestration", "stub-large")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(false));

        // 缺陷归因：默认 72B 大模型
        registry.registerLogicalModel(LogicalModelDefinition.of("defect-triage", "stub-large")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(false));

        // 用例自愈：默认对话后端，关闭语义缓存以保证每次推理结果独立
        registry.registerLogicalModel(LogicalModelDefinition.of("case-heal", "stub-chat")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(false));
        return registry;
    }

    @Bean
    public ModelRouter modelRouter(ModelRegistry modelRegistry) {
        return new ModelRouter(modelRegistry);
    }

    @Bean
    public ResilientModelInvoker resilientModelInvoker(ModelRegistry modelRegistry) {
        ResilientModelInvoker invoker = new ResilientModelInvoker(ResiliencePolicy.defaults());
        DeterministicStubModelClient stubClient = new DeterministicStubModelClient();
        modelRegistry.backends().forEach(backend -> invoker.registerClient(backend.backendId(), stubClient));
        return invoker;
    }

    @Bean
    public LlmGatewayService llmGatewayService(VirtualKeyService keys, ModelRegistry registry, ModelRouter router,
                                               QuotaService quotas, SemanticCache cache, MeteringService metering,
                                               ResilientModelInvoker invoker, MetricsService metricsService,
                                               AuditService auditService) {
        return new LlmGatewayService(keys, registry, router, quotas, cache, metering, invoker,
                metricsService, auditService);
    }

    @Bean
    public AgentModel agentModel(LlmGatewayService llmGatewayService, VirtualKeyService virtualKeyService,
                                 @Value("${harness.llm.agent.max-tokens:4096}") int agentMaxTokens,
                                 @Value("${harness.llm.agent.temperature:0.7}") double agentTemperature) {
        return new GatewayAgentModel(llmGatewayService, virtualKeyService, agentMaxTokens, agentTemperature);
    }

    @Bean
    public AgentCatalog agentCatalog() {
        AgentCatalog catalog = new AgentCatalog();
        for (AgentDefinition definition : catalog.list()) {
            catalog.enableForTenant(DEMO_TENANT, definition.agentId());
        }
        return catalog;
    }

    @Bean
    public ExecutionEventStream executionEventStream() {
        return new ExecutionEventStream();
    }

    @Bean
    public ExecutionStore executionStore() {
        return new ExecutionStore();
    }

    @Bean
    public MiddlewareChain middlewareChain(AgentToolRegistry agentToolRegistry,
                                           MemoryInjectionMiddleware memoryInjectionMiddleware,
                                           SkillInjectionMiddleware skillInjectionMiddleware,
                                           AgUiBridge agUiBridge, Tracer tracer) {
        return new MiddlewareChain()
                .add(memoryInjectionMiddleware)
                .add(skillInjectionMiddleware)
                .add(new ToolGovernanceMiddleware(agentToolRegistry, RetryPolicy.defaults(), agUiBridge, tracer));
    }

    @Bean
    public AgentLoop agentLoop(AgentCatalog agentCatalog, AgentModel agentModel,
                               AgentToolRegistry agentToolRegistry, MiddlewareChain middlewareChain,
                               ExecutionEventStream executionEventStream, Tracer tracer,
                               AuditService auditService, StructuredLogCollector logCollector) {
        return new AgentLoop(agentCatalog, agentModel, agentToolRegistry, middlewareChain,
                executionEventStream, RetryPolicy.defaults(), tracer, auditService, logCollector);
    }

    @Bean
    public AgentRuntimeService agentRuntimeService(AgentLoop agentLoop, ExecutionStore executionStore) {
        return new AgentRuntimeService(agentLoop, executionStore);
    }
}
