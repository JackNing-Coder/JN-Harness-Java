package com.jn.harness.llm.standalone;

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
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 独立网关的 local 兜底装配：注册本地确定性模型桩后端与 report-gen / rag-chat / case-heal 逻辑模型，
 * 默认即具备场景分流、降级后端与语义缓存能力。
 */
@Configuration
public class LlmGatewayStandaloneConfiguration {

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

        // 报告生成：章节摘要走 7B 小模型，报告成稿走 72B 大模型，失败降级到兜底后端
        registry.registerLogicalModel(LogicalModelDefinition.of("report-gen", "stub-large")
                .withScene("chapter-summary", "stub-small")
                .withScene("report-draft", "stub-large")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(true));

        // 知识问答：政策 FAQ 走小模型，开启语义缓存
        registry.registerLogicalModel(LogicalModelDefinition.of("rag-chat", "stub-chat")
                .withScene("faq", "stub-small")
                .withFallbackBackend("stub-fallback")
                .withSemanticCacheEnabled(true));

        // 案例自愈：默认对话后端，关闭语义缓存以保证每次推理结果独立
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
                                               ResilientModelInvoker invoker) {
        return new LlmGatewayService(keys, registry, router, quotas, cache, metering, invoker);
    }
}
