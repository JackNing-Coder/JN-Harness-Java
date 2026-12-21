package com.jn.harness.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.llm.auth.VirtualKey;
import com.jn.harness.llm.auth.VirtualKeyService;
import com.jn.harness.llm.cache.CacheStats;
import com.jn.harness.llm.cache.HashedBagEmbedding;
import com.jn.harness.llm.cache.SemanticCache;
import com.jn.harness.llm.client.DeterministicStubModelClient;
import com.jn.harness.llm.client.ModelClient;
import com.jn.harness.llm.client.OpenAiCompatibleConfig;
import com.jn.harness.llm.client.OpenAiCompatibleModelClient;
import com.jn.harness.llm.metering.MeteringRecord;
import com.jn.harness.llm.metering.MeteringService;
import com.jn.harness.llm.metering.MeteringSummary;
import com.jn.harness.llm.model.ChatMessage;
import com.jn.harness.llm.model.LlmRequest;
import com.jn.harness.llm.model.LlmResponse;
import com.jn.harness.llm.model.ModelCallRequest;
import com.jn.harness.llm.model.ModelResponse;
import com.jn.harness.llm.model.ToolCall;
import com.jn.harness.llm.model.ToolSpec;
import com.jn.harness.llm.quota.QuotaPolicy;
import com.jn.harness.llm.quota.QuotaService;
import com.jn.harness.llm.resilience.InvocationOutcome;
import com.jn.harness.llm.resilience.ResiliencePolicy;
import com.jn.harness.llm.resilience.ResilientModelInvoker;
import com.jn.harness.llm.routing.BackendEndpoint;
import com.jn.harness.llm.routing.LogicalModelDefinition;
import com.jn.harness.llm.routing.ModelProvider;
import com.jn.harness.llm.routing.ModelRegistry;
import com.jn.harness.llm.routing.ModelRouter;
import com.jn.harness.llm.routing.RoutingDecision;
import com.jn.harness.observability.metrics.MetricsService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LlmGatewayTest {

    // ---------- 测试替身 ----------

    private static final class MutableClock extends Clock {
        private long millis;

        MutableClock(Instant instant) {
            this.millis = instant.toEpochMilli();
        }

        void advance(Duration duration) {
            millis += duration.toMillis();
        }

        void set(Instant instant) {
            millis = instant.toEpochMilli();
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public long millis() {
            return millis;
        }
    }

    private static final class CountingModelClient implements ModelClient {
        private final ModelClient delegate;
        private final AtomicInteger calls = new AtomicInteger();

        CountingModelClient(ModelClient delegate) {
            this.delegate = delegate;
        }

        @Override
        public ModelResponse chat(ModelCallRequest request) {
            calls.incrementAndGet();
            return delegate.chat(request);
        }

        @Override
        public ModelResponse stream(ModelCallRequest request, Consumer<String> onChunk) {
            calls.incrementAndGet();
            return delegate.stream(request, onChunk);
        }

        int calls() {
            return calls.get();
        }
    }

    private static final class FailingModelClient implements ModelClient {
        private final HarnessException error;
        private final String partialChunk;
        private final AtomicInteger calls = new AtomicInteger();

        FailingModelClient(HarnessException error) {
            this(error, null);
        }

        FailingModelClient(HarnessException error, String partialChunk) {
            this.error = error;
            this.partialChunk = partialChunk;
        }

        @Override
        public ModelResponse chat(ModelCallRequest request) {
            calls.incrementAndGet();
            throw error;
        }

        @Override
        public ModelResponse stream(ModelCallRequest request, Consumer<String> onChunk) {
            calls.incrementAndGet();
            if (partialChunk != null && onChunk != null) {
                onChunk.accept(partialChunk);
            }
            throw error;
        }

        int calls() {
            return calls.get();
        }
    }

    private static final class FlakyModelClient implements ModelClient {
        private final int failTimes;
        private final AtomicInteger calls = new AtomicInteger();
        private final DeterministicStubModelClient delegate = new DeterministicStubModelClient();

        FlakyModelClient(int failTimes) {
            this.failTimes = failTimes;
        }

        @Override
        public ModelResponse chat(ModelCallRequest request) {
            int current = calls.incrementAndGet();
            if (current <= failTimes) {
                throw new HarnessException(ErrorCode.MODEL_UPSTREAM_ERROR, "模拟临时故障");
            }
            return delegate.chat(request);
        }

        int calls() {
            return calls.get();
        }
    }

    private static void registerStubBackend(ModelRegistry registry, ResilientModelInvoker invoker,
                                            String backendId, String actualModel, ModelClient client) {
        registry.registerBackend(BackendEndpoint.stub(backendId, actualModel));
        invoker.registerClient(backendId, client);
    }

    // ---------- 3.1 虚拟 Key 鉴权与逻辑模型授权 ----------

    @Test
    void virtualKeyAuthAndLogicalModelAuthorization() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        VirtualKeyService keys = new VirtualKeyService(clock);
        VirtualKey tenantAKey = keys.issue("tenant-a", Set.of("report-gen"));
        VirtualKey wildcardKey = keys.issue("tenant-b", Set.of("*"));

        assertEquals("tenant-a", keys.authenticate(tenantAKey.apiKey()).tenantId());
        assertTrue(tenantAKey.apiKey().startsWith("sk-harness-tenant-a-"));
        assertTrue(tenantAKey.keyId().startsWith("vk-"));
        assertTrue(tenantAKey.enabled());
        assertTrue(keys.findByApiKey(tenantAKey.apiKey()).isPresent());
        assertTrue(keys.findByKeyId(tenantAKey.keyId()).isPresent());
        assertEquals(1, keys.keysByTenant("tenant-a").size());
        assertTrue(keys.findByApiKey("sk-harness-unknown").isEmpty());

        HarnessException invalid = assertThrows(HarnessException.class, () -> keys.authenticate("sk-harness-unknown"));
        assertEquals(ErrorCode.AUTH_FAILED, invalid.errorCode());
        assertEquals("虚拟 Key 无效或已停用", invalid.getMessage());
        assertFalse(invalid.getMessage().contains("tenant"));
        assertThrows(HarnessException.class, () -> keys.authenticate(" "));
        assertThrows(HarnessException.class, () -> keys.authenticate(null));

        assertTrue(keys.disable(tenantAKey.keyId()));
        HarnessException disabled = assertThrows(HarnessException.class, () -> keys.authenticate(tenantAKey.apiKey()));
        assertEquals(ErrorCode.AUTH_FAILED, disabled.errorCode());
        assertEquals("虚拟 Key 无效或已停用", disabled.getMessage());
        assertFalse(keys.disable("vk-not-exist"));
        assertTrue(keys.enable(tenantAKey.keyId()));
        assertEquals("tenant-a", keys.authenticate(tenantAKey.apiKey()).tenantId());
        assertFalse(keys.enable("vk-not-exist"));

        assertThrows(HarnessException.class, () -> keys.issue(" ", Set.of("report-gen")));
        assertThrows(HarnessException.class, () -> keys.issue("tenant-a", Set.of()));

        ModelRegistry registry = new ModelRegistry();
        CountingModelClient client = new CountingModelClient(new DeterministicStubModelClient());
        ResilientModelInvoker invoker = new ResilientModelInvoker(ResiliencePolicy.defaults());
        registerStubBackend(registry, invoker, "stub-1", "stub-model-1", client);
        registry.registerLogicalModel(LogicalModelDefinition.of("report-gen", "stub-1"));
        registry.registerLogicalModel(LogicalModelDefinition.of("rag-chat", "stub-1"));
        LlmGatewayService gateway = new LlmGatewayService(keys, registry, new ModelRouter(registry),
                new QuotaService(QuotaPolicy.DEFAULT, clock), new SemanticCache(), new MeteringService(clock), invoker);

        // 越权访问未授权的逻辑模型：拒绝且不产生上游调用
        HarnessException forbidden = assertThrows(HarnessException.class,
                () -> gateway.chat(LlmRequest.of(tenantAKey.apiKey(), "rag-chat", "你好")));
        assertEquals(ErrorCode.FORBIDDEN, forbidden.errorCode());
        assertEquals(0, client.calls());

        // 有效 Key + 已授权逻辑模型：识别租户并继续处理
        LlmResponse ok = gateway.chat(LlmRequest.of(tenantAKey.apiKey(), "report-gen", "你好"));
        assertEquals("report-gen", ok.logicalModel());
        assertEquals("stub-model-1", ok.actualModel());
        assertEquals("tenant-a", ok.metadata().get("tenantId"));
        assertEquals(tenantAKey.keyId(), ok.metadata().get("virtualKeyId"));
        assertEquals(1, client.calls());

        // 通配符授权可访问任意逻辑模型
        LlmResponse wildcard = gateway.chat(LlmRequest.of(wildcardKey.apiKey(), "rag-chat", "你好"));
        assertEquals("tenant-b", wildcard.metadata().get("tenantId"));
        assertEquals(2, client.calls());

        // 停用 Key 的请求被拒绝且不产生上游调用
        keys.disable(wildcardKey.keyId());
        HarnessException disabledCall = assertThrows(HarnessException.class,
                () -> gateway.chat(LlmRequest.of(wildcardKey.apiKey(), "rag-chat", "你好")));
        assertEquals(ErrorCode.AUTH_FAILED, disabledCall.errorCode());
        assertEquals(2, client.calls());

        keys.enable(wildcardKey.keyId());
        HarnessException unknownModel = assertThrows(HarnessException.class,
                () -> gateway.chat(LlmRequest.of(wildcardKey.apiKey(), "no-such-model", "你好")));
        assertEquals(ErrorCode.NOT_FOUND, unknownModel.errorCode());
        HarnessException blankModel = assertThrows(HarnessException.class,
                () -> gateway.chat(LlmRequest.of(tenantAKey.apiKey(), " ", "你好")));
        assertEquals(ErrorCode.VALIDATION_ERROR, blankModel.errorCode());
    }

    // ---------- 3.2 沙漏路由、场景分流与运行时热更新 ----------

    @Test
    void routingSceneSplitAndHotBackendSwitch() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        ModelRegistry registry = new ModelRegistry();
        registry.registerBackend(BackendEndpoint.deepseek("ds-backend", "deepseek-chat", "ds-key"));
        registry.registerBackend(BackendEndpoint.qwen("qwen-large", "qwen2.5-72b-instruct", "q-key"));
        registry.registerBackend(BackendEndpoint.qwen("qwen-small", "qwen2.5-7b-instruct", "q-key"));
        registry.registerBackend(BackendEndpoint.sglang("triton-large", "qwen2.5-72b-instruct",
                "http://localhost:8000/v1"));
        registry.registerBackend(BackendEndpoint.stub("stub-fallback", "qwen-max-stub"));

        registry.registerLogicalModel(LogicalModelDefinition.of("report-gen", "qwen-large")
                .withScene("chapter-summary", "qwen-small")
                .withScene("report-draft", "qwen-large")
                .withFallbackBackend("stub-fallback"));
        registry.registerLogicalModel(LogicalModelDefinition.of("rag-chat", "ds-backend")
                .withFallbackBackend("stub-fallback"));

        // 提供方默认端点与价格预设
        assertEquals("https://api.deepseek.com/v1", registry.requireBackend("ds-backend").baseUrl());
        assertEquals(ModelProvider.DEEPSEEK, registry.requireBackend("ds-backend").provider());
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1",
                registry.requireBackend("qwen-large").baseUrl());
        assertEquals(ModelProvider.QWEN, registry.requireBackend("qwen-large").provider());
        assertEquals(ModelProvider.SGLANG_TRITON, registry.requireBackend("triton-large").provider());
        assertThrows(HarnessException.class,
                () -> new BackendEndpoint(" ", ModelProvider.DEEPSEEK, null, "m", "k", 0, 0));

        ModelRouter router = new ModelRouter(registry);

        RoutingDecision chapter = router.route("report-gen", "chapter-summary");
        assertTrue(chapter.sceneMatched());
        assertEquals("qwen-small", chapter.backend().backendId());
        assertEquals("qwen2.5-7b-instruct", chapter.backend().actualModel());
        assertEquals("stub-fallback", chapter.fallbackBackend().backendId());

        RoutingDecision draft = router.route("report-gen", "report-draft");
        assertTrue(draft.sceneMatched());
        assertEquals("qwen-large", draft.backend().backendId());

        RoutingDecision unmatched = router.route("report-gen", "unregistered-scene");
        assertFalse(unmatched.sceneMatched());
        assertEquals("qwen-large", unmatched.backend().backendId());

        RoutingDecision noScene = router.route("report-gen", null);
        assertFalse(noScene.sceneMatched());
        assertEquals("qwen-large", noScene.backend().backendId());

        HarnessException unknownModel = assertThrows(HarnessException.class,
                () -> router.route("missing-model", null));
        assertEquals(ErrorCode.NOT_FOUND, unknownModel.errorCode());

        // 注册校验：引用未注册后端一律拒绝
        assertThrows(HarnessException.class,
                () -> registry.registerLogicalModel(LogicalModelDefinition.of("bad", "nope")));
        assertThrows(HarnessException.class, () -> registry.registerLogicalModel(
                LogicalModelDefinition.of("bad-scene", "ds-backend").withScene("s", "nope")));
        assertThrows(HarnessException.class, () -> registry.registerLogicalModel(
                LogicalModelDefinition.of("bad-fallback", "ds-backend").withFallbackBackend("nope")));
        assertThrows(HarnessException.class, () -> registry.registerBackend(null));
        assertThrows(HarnessException.class, () -> registry.registerLogicalModel(null));

        // 网关经由同一注册表实例调用，热更新后零代码切换
        VirtualKeyService keys = new VirtualKeyService(clock);
        VirtualKey key = keys.issue("tenant-a", Set.of("report-gen", "rag-chat"));
        CountingModelClient dsClient = new CountingModelClient(new DeterministicStubModelClient());
        CountingModelClient qwenLargeClient = new CountingModelClient(new DeterministicStubModelClient());
        CountingModelClient qwenSmallClient = new CountingModelClient(new DeterministicStubModelClient());
        CountingModelClient tritonClient = new CountingModelClient(new DeterministicStubModelClient());
        CountingModelClient fallbackClient = new CountingModelClient(new DeterministicStubModelClient());
        ResilientModelInvoker invoker = new ResilientModelInvoker(ResiliencePolicy.defaults());
        invoker.registerClient("ds-backend", dsClient);
        invoker.registerClient("qwen-large", qwenLargeClient);
        invoker.registerClient("qwen-small", qwenSmallClient);
        invoker.registerClient("triton-large", tritonClient);
        invoker.registerClient("stub-fallback", fallbackClient);
        LlmGatewayService gateway = new LlmGatewayService(keys, registry, new ModelRouter(registry),
                new QuotaService(QuotaPolicy.DEFAULT, clock), new SemanticCache(), new MeteringService(clock), invoker);

        LlmResponse summary = gateway.chat(
                LlmRequest.of(key.apiKey(), "report-gen", "总结第一章").withScene("chapter-summary"));
        assertEquals("qwen-small", summary.backendId());
        assertEquals("qwen2.5-7b-instruct", summary.actualModel());
        assertEquals(Boolean.TRUE, summary.metadata().get("sceneMatched"));
        assertEquals("chapter-summary", summary.metadata().get("scene"));
        assertEquals(1, qwenSmallClient.calls());

        LlmResponse fallbackScene = gateway.chat(
                LlmRequest.of(key.apiKey(), "report-gen", "其他场景").withScene("other"));
        assertEquals("qwen-large", fallbackScene.backendId());
        assertEquals(Boolean.FALSE, fallbackScene.metadata().get("sceneMatched"));
        assertEquals(1, qwenLargeClient.calls());

        // 运维将 rag-chat 默认后端从 DeepSeek 热更新为自托 SGLang+Triton，业务调用方式不变
        LlmResponse before = gateway.chat(LlmRequest.of(key.apiKey(), "rag-chat", "问题一"));
        assertEquals("ds-backend", before.backendId());
        assertEquals("deepseek-chat", before.actualModel());
        assertEquals(1, dsClient.calls());

        registry.updateDefaultBackend("rag-chat", "triton-large");
        LlmResponse after = gateway.chat(LlmRequest.of(key.apiKey(), "rag-chat", "问题二"));
        assertEquals("triton-large", after.backendId());
        assertEquals(1, dsClient.calls());
        assertEquals(1, tritonClient.calls());

        // 热更新场景分流后端
        registry.updateSceneBackend("report-gen", "chapter-summary", "triton-large");
        LlmResponse rerouted = gateway.chat(
                LlmRequest.of(key.apiKey(), "report-gen", "总结第二章").withScene("chapter-summary"));
        assertEquals("triton-large", rerouted.backendId());
        assertEquals(2, tritonClient.calls());

        assertThrows(HarnessException.class, () -> registry.updateDefaultBackend("rag-chat", "not-exist"));
        assertThrows(HarnessException.class, () -> registry.updateDefaultBackend("missing-model", "ds-backend"));
        assertThrows(HarnessException.class, () -> registry.updateSceneBackend("report-gen", "s", "not-exist"));
        assertThrows(HarnessException.class,
                () -> registry.updateDefaultBackend("rag-chat", " "));
    }

    // ---------- 3.3 语义缓存 ----------

    @Test
    void semanticCacheHitsWritesAndScopeIsolation() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        HashedBagEmbedding embedding = new HashedBagEmbedding();
        assertEquals(HashedBagEmbedding.DIMENSIONS, embedding.embed("差旅报销政策").length);
        assertTrue(SemanticCache.cosine(embedding.embed("差旅报销政策是什么"),
                embedding.embed("差旅报销政策是什么？")) >= 0.90d);
        assertTrue(SemanticCache.cosine(embedding.embed("差旅报销政策是什么"),
                embedding.embed("年假申请流程")) < 0.50d);
        assertEquals(0.0d, SemanticCache.cosine(null, embedding.embed("abc")));
        assertEquals(0.0d, SemanticCache.cosine(new double[]{1, 0}, new double[]{1, 0, 0}));
        assertEquals(0.0d, SemanticCache.cosine(new double[]{0, 0}, new double[]{1, 0}));

        SemanticCache cache = new SemanticCache(embedding, SemanticCache.DEFAULT_THRESHOLD);
        assertEquals(SemanticCache.DEFAULT_THRESHOLD, cache.threshold(), 1e-9);

        LlmResponse stored = new LlmResponse("差旅报销需提前在 OA 提交申请", "faq-model", "qwen2.5-7b-instruct",
                "small-7b", "faq", 12, 18, false, false, "stop", Map.of());
        assertTrue(cache.lookup("tenant-a", "rag-chat", "差旅报销政策是什么").isEmpty());
        cache.put("tenant-a", "rag-chat", "差旅报销政策是什么", stored);
        assertEquals(1, cache.scopeSize("tenant-a", "rag-chat"));

        Optional<LlmResponse> hit = cache.lookup("tenant-a", "rag-chat", "差旅报销政策是什么？");
        assertTrue(hit.isPresent());
        assertTrue(hit.get().cacheHit());
        assertEquals(stored.content(), hit.get().content());
        assertEquals(30L, hit.get().totalTokens());
        assertTrue(((Double) hit.get().metadata().get("cacheSimilarity")) >= 0.90d);
        assertEquals(30L, hit.get().metadata().get("cacheSavedTokens"));
        assertFalse(stored.cacheHit());

        // 租户与逻辑模型隔离
        assertTrue(cache.lookup("tenant-b", "rag-chat", "差旅报销政策是什么？").isEmpty());
        assertTrue(cache.lookup("tenant-a", "report-gen", "差旅报销政策是什么？").isEmpty());
        cache.put("tenant-b", "rag-chat", "差旅报销政策是什么", stored);
        assertTrue(cache.lookup("tenant-b", "rag-chat", "差旅报销政策是什么").isPresent());
        assertEquals(1, cache.scopeSize("tenant-a", "rag-chat"));
        assertEquals(1, cache.scopeSize("tenant-b", "rag-chat"));

        // 写入相似查询替换旧条目；空白内容不写入
        cache.put("tenant-a", "rag-chat", "差旅报销政策是什么呢", stored);
        assertEquals(1, cache.scopeSize("tenant-a", "rag-chat"));
        cache.put("tenant-a", "rag-chat", "  ", new LlmResponse("  ", "faq-model", "m", "b", null, 0, 0,
                false, false, "stop", Map.of()));
        assertEquals(1, cache.scopeSize("tenant-a", "rag-chat"));

        CacheStats stats = cache.stats();
        assertEquals(2L, stats.hits());
        assertEquals(3L, stats.misses());
        assertEquals(3L, stats.writes());
        assertEquals(2L, stats.savedCalls());
        assertEquals(60L, stats.savedTokens());

        cache.clearScope("tenant-a", "rag-chat");
        assertEquals(0, cache.scopeSize("tenant-a", "rag-chat"));
        assertEquals(1, cache.scopeSize("tenant-b", "rag-chat"));
        cache.clearAll();
        assertEquals(0, cache.scopeSize("tenant-b", "rag-chat"));

        // 网关集成：命中不调用上游、响应标记 cacheHit，计入成本节省
        ModelRegistry registry = new ModelRegistry();
        ResilientModelInvoker invoker = new ResilientModelInvoker(ResiliencePolicy.defaults());
        CountingModelClient upstream = new CountingModelClient(new DeterministicStubModelClient());
        registerStubBackend(registry, invoker, "stub-small", "qwen2.5-7b-instruct", upstream);
        registry.registerLogicalModel(LogicalModelDefinition.of("rag-chat", "stub-small")
                .withSemanticCacheEnabled(true));
        registry.registerLogicalModel(LogicalModelDefinition.of("case-heal", "stub-small"));
        VirtualKeyService keys = new VirtualKeyService(clock);
        VirtualKey key = keys.issue("tenant-a", Set.of("rag-chat", "case-heal"));
        MeteringService metering = new MeteringService(clock);
        MetricsService metrics = new MetricsService(clock);
        SemanticCache gatewayCache = new SemanticCache(embedding, SemanticCache.DEFAULT_THRESHOLD);
        LlmGatewayService gateway = new LlmGatewayService(keys, registry, new ModelRouter(registry),
                new QuotaService(QuotaPolicy.DEFAULT, clock), gatewayCache, metering, invoker, metrics);

        LlmResponse first = gateway.chat(LlmRequest.of(key.apiKey(), "rag-chat", "差旅报销政策是什么"));
        assertFalse(first.cacheHit());
        assertEquals(1, upstream.calls());
        assertTrue(first.totalTokens() > 0);
        assertTrue(first.content().contains("确定性模型桩"));
        assertEquals(1, gatewayCache.scopeSize("tenant-a", "rag-chat"));

        LlmResponse second = gateway.chat(LlmRequest.of(key.apiKey(), "rag-chat", "差旅报销政策是什么？"));
        assertTrue(second.cacheHit());
        assertEquals(1, upstream.calls());
        assertEquals(first.content(), second.content());
        assertEquals(first.actualModel(), second.actualModel());
        assertEquals((long) first.totalTokens(), ((Number) second.metadata().get("savedTokens")).longValue());
        assertEquals(0.0d, ((Number) second.metadata().get("cost")).doubleValue(), 1e-9);
        assertTrue(second.metadata().containsKey("cacheSimilarity"));
        assertEquals("tenant-a", second.metadata().get("tenantId"));

        List<MeteringRecord> records = metering.query("tenant-a", null, null, "rag-chat");
        assertEquals(2, records.size());
        assertFalse(records.get(0).cacheHit());
        assertTrue(records.get(1).cacheHit());
        assertEquals(0L, records.get(1).totalTokens());
        assertEquals((long) first.totalTokens(), records.get(1).savedTokens());
        assertEquals(0.0d, records.get(1).cost(), 1e-9);
        assertEquals(1L, metrics.aggregate("tenant-a", null, null).cacheHits());
        assertEquals(2L, metrics.aggregate("tenant-a", null, null).modelCalls());

        // 未开启语义缓存的逻辑模型每次都调用上游
        LlmResponse heal1 = gateway.chat(LlmRequest.of(key.apiKey(), "case-heal", "差旅报销政策是什么"));
        LlmResponse heal2 = gateway.chat(LlmRequest.of(key.apiKey(), "case-heal", "差旅报销政策是什么"));
        assertFalse(heal1.cacheHit());
        assertFalse(heal2.cacheHit());
        assertEquals(3, upstream.calls());
        assertEquals(0, gatewayCache.scopeSize("tenant-a", "case-heal"));
    }

    @Test
    void semanticCacheKeyUsesUserInputOnlyAndAvoidsSystemPromptDominance() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        HashedBagEmbedding embedding = new HashedBagEmbedding();
        ModelRegistry registry = new ModelRegistry();
        ResilientModelInvoker invoker = new ResilientModelInvoker(ResiliencePolicy.defaults());
        CountingModelClient upstream = new CountingModelClient(new EchoUserModelClient());
        registerStubBackend(registry, invoker, "stub-small", "qwen2.5-7b-instruct", upstream);
        registry.registerLogicalModel(LogicalModelDefinition.of("rag-chat", "stub-small")
                .withSemanticCacheEnabled(true));
        VirtualKeyService keys = new VirtualKeyService(clock);
        VirtualKey key = keys.issue("tenant-a", Set.of("rag-chat"));
        SemanticCache gatewayCache = new SemanticCache(embedding, SemanticCache.DEFAULT_THRESHOLD);
        LlmGatewayService gateway = new LlmGatewayService(keys, registry, new ModelRouter(registry),
                new QuotaService(QuotaPolicy.DEFAULT, clock), gatewayCache, new MeteringService(clock), invoker);

        String systemPrompt = "你是企业经营分析报告助手，必须严格遵循以下规范：所有结论必须基于知识库证据，不得臆造数据；"
                + "输出结构必须包含经营概览、收入与回款、风险与建议；涉及华东区、华北区、华南区、西南区数据时必须引用知识库证据；"
                + "如缺少证据必须明确说明缺少哪些数据来源，并给出下一步检索建议；涉及财务指标时必须说明统计口径与时间范围；"
                + "不得输出与问题无关的内容，不得编造不存在的客户或合同信息，回答需使用中文并保持客观中立、条理清晰、重点突出。";
        String queryA = "生成季度经营报告并识别华东区回款风险";
        String queryC = "Quartz crystals form under pressure. Granite contains feldspar and mica. "
                + "Basalt cools rapidly from lava.";
        // 回归前提：若缓存键仍拼接 system 提示词，不同问题的词袋余弦会达到阈值而误命中
        double legacySimilarity = SemanticCache.cosine(
                embedding.embed("system:" + systemPrompt + "\nuser:" + queryA + "\n"),
                embedding.embed("system:" + systemPrompt + "\nuser:" + queryC + "\n"));
        assertTrue(legacySimilarity >= SemanticCache.DEFAULT_THRESHOLD,
                "回归前提：含系统提示词的旧缓存键相似度应达到阈值: " + legacySimilarity);

        // 相同冗长系统提示词下的不同问题不应误命中
        LlmResponse first = gateway.chat(withSystem(systemPrompt, "rag-chat", key, queryA));
        assertFalse(first.cacheHit());
        assertEquals(1, upstream.calls());
        assertEquals("答复:" + queryA, first.content());
        assertEquals(1, gatewayCache.scopeSize("tenant-a", "rag-chat"));

        LlmResponse unrelated = gateway.chat(withSystem(systemPrompt, "rag-chat", key, queryC));
        assertFalse(unrelated.cacheHit(), "不同用户问题不应命中既有缓存");
        assertEquals(2, upstream.calls());
        assertEquals("答复:" + queryC, unrelated.content());
        assertEquals(2, gatewayCache.scopeSize("tenant-a", "rag-chat"));

        // 相同用户问题命中缓存，且不受系统提示词影响
        LlmResponse repeat = gateway.chat(withSystem(systemPrompt, "rag-chat", key, queryA));
        assertTrue(repeat.cacheHit());
        assertEquals(2, upstream.calls());
        assertEquals(first.content(), repeat.content());
        assertEquals(0.0d, ((Number) repeat.metadata().get("cost")).doubleValue(), 1e-9);

        // 无系统提示词写入的缓存，带完全不同系统提示词的同义问题仍应命中
        LlmResponse noSystem = gateway.chat(LlmRequest.of(key.apiKey(), "rag-chat", "差旅报销政策是什么"));
        assertFalse(noSystem.cacheHit());
        assertEquals(3, upstream.calls());
        LlmResponse withSystemHit = gateway.chat(withSystem("请以严谨、客观、克制的语气回答用户问题。", "rag-chat",
                key, "差旅报销政策是什么？"));
        assertTrue(withSystemHit.cacheHit());
        assertEquals(3, upstream.calls());
        assertEquals("答复:差旅报销政策是什么", withSystemHit.content());
        assertEquals(3, gatewayCache.scopeSize("tenant-a", "rag-chat"));

        // 带工具声明的请求不读写语义缓存
        LlmRequest toolRequest = withSystem(systemPrompt, "rag-chat", key, "带工具的请求不应写入缓存")
                .withTools(List.of(new ToolSpec("evidence_search", "检索知识库证据",
                        Map.of("type", "object", "properties", Map.of()))));
        LlmResponse toolResponse = gateway.chat(toolRequest);
        assertFalse(toolResponse.cacheHit());
        assertEquals(4, upstream.calls());
        assertEquals(3, gatewayCache.scopeSize("tenant-a", "rag-chat"));
        LlmResponse toolRepeat = gateway.chat(toolRequest);
        assertFalse(toolRepeat.cacheHit());
        assertEquals(5, upstream.calls());
        assertEquals(3, gatewayCache.scopeSize("tenant-a", "rag-chat"));

        // 仅系统消息（无用户输入）不读写语义缓存，避免零向量脏条目
        LlmRequest systemOnly = new LlmRequest(key.apiKey(), "rag-chat", null,
                List.of(ChatMessage.system(systemPrompt)), 0.7, 128, false, null, null, Map.of());
        LlmResponse systemOnlyResponse = gateway.chat(systemOnly);
        assertFalse(systemOnlyResponse.cacheHit());
        assertEquals(6, upstream.calls());
        assertEquals(3, gatewayCache.scopeSize("tenant-a", "rag-chat"));
    }

    private static LlmRequest withSystem(String systemPrompt, String logicalModel, VirtualKey key, String userContent) {
        return new LlmRequest(key.apiKey(), logicalModel, null,
                List.of(ChatMessage.system(systemPrompt), ChatMessage.user(userContent)),
                0.7, 256, false, null, null, Map.of());
    }

    private static final class EchoUserModelClient implements ModelClient {
        @Override
        public ModelResponse chat(ModelCallRequest request) {
            String user = "";
            for (ChatMessage message : request.messages()) {
                if ("user".equals(message.role())) {
                    user = message.content();
                    break;
                }
            }
            return ModelResponse.of("答复:" + user.trim(), request.actualModel(), 12, 8);
        }

        @Override
        public ModelResponse stream(ModelCallRequest request, Consumer<String> onChunk) {
            ModelResponse response = chat(request);
            onChunk.accept(response.content());
            return response;
        }
    }

    // ---------- 3.4 双维配额 ----------

    @Test
    void dualDimensionQuotaEnforcesRpmMonthlyTokensAndWindowRecovery() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        QuotaService quotas = new QuotaService(new QuotaPolicy(2, 100), clock);
        assertEquals(2L, quotas.policy().rpm());
        assertEquals(100L, quotas.policy().monthlyTokens());
        quotas.acquire("tenant-a");
        quotas.acquire("tenant-a");
        HarnessException rpm = assertThrows(HarnessException.class, () -> quotas.acquire("tenant-a"));
        assertEquals(ErrorCode.RATE_LIMITED, rpm.errorCode());
        assertEquals("租户请求频率超过 RPM 配额", rpm.getMessage());
        assertEquals(2L, rpm.details().get("rpmLimit"));
        assertEquals(QuotaService.WINDOW_MILLIS, rpm.details().get("windowMillis"));
        assertTrue(((Number) rpm.details().get("retryAfterMs")).longValue() > 0);

        // 租户隔离
        quotas.acquire("tenant-b");

        // 滑动窗口到期后恢复
        clock.advance(Duration.ofSeconds(61));
        quotas.acquire("tenant-a");
        quotas.acquire("tenant-a");
        HarnessException rpmAgain = assertThrows(HarnessException.class, () -> quotas.acquire("tenant-a"));
        assertEquals(ErrorCode.RATE_LIMITED, rpmAgain.errorCode());

        // 月度 token 配额
        quotas.recordTokens("tenant-a", 60);
        assertEquals(60L, quotas.usedTokens("tenant-a"));
        clock.advance(Duration.ofSeconds(61));
        quotas.acquire("tenant-a");
        quotas.recordTokens("tenant-a", 40);
        assertEquals(100L, quotas.usedTokens("tenant-a"));
        clock.advance(Duration.ofSeconds(61));
        HarnessException monthly = assertThrows(HarnessException.class, () -> quotas.acquire("tenant-a"));
        assertEquals(ErrorCode.QUOTA_EXCEEDED, monthly.errorCode());
        assertEquals("租户月度 token 配额已耗尽", monthly.getMessage());
        assertEquals(100L, monthly.details().get("monthlyLimit"));
        assertEquals(100L, monthly.details().get("usedTokens"));
        assertEquals("2027-01-01T00:00:00Z", monthly.details().get("resetAt"));

        // 跨月后月度额度自动恢复
        clock.set(Instant.parse("2027-01-01T00:00:01Z"));
        assertEquals(0L, quotas.usedTokens("tenant-a"));
        quotas.acquire("tenant-a");
        quotas.recordTokens("tenant-a", 30);
        assertEquals(30L, quotas.usedTokens("tenant-a"));

        // 网关集成：超限拒绝且不产生上游调用
        MutableClock gatewayClock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        ModelRegistry registry = new ModelRegistry();
        ResilientModelInvoker invoker = new ResilientModelInvoker(ResiliencePolicy.defaults());
        CountingModelClient upstream = new CountingModelClient(new DeterministicStubModelClient());
        registerStubBackend(registry, invoker, "stub-1", "stub-model", upstream);
        registry.registerLogicalModel(LogicalModelDefinition.of("report-gen", "stub-1"));
        VirtualKeyService keys = new VirtualKeyService(gatewayClock);
        VirtualKey key = keys.issue("tenant-a", Set.of("report-gen"));
        QuotaService gatewayQuotas = new QuotaService(new QuotaPolicy(1, 1_000), gatewayClock);
        LlmGatewayService gateway = new LlmGatewayService(keys, registry, new ModelRouter(registry), gatewayQuotas,
                new SemanticCache(), new MeteringService(gatewayClock), invoker);

        gateway.chat(LlmRequest.of(key.apiKey(), "report-gen", "第一次"));
        assertEquals(1, upstream.calls());
        HarnessException limited = assertThrows(HarnessException.class,
                () -> gateway.chat(LlmRequest.of(key.apiKey(), "report-gen", "第二次")));
        assertEquals(ErrorCode.RATE_LIMITED, limited.errorCode());
        assertEquals(1, upstream.calls());

        gatewayClock.advance(Duration.ofSeconds(61));
        gateway.chat(LlmRequest.of(key.apiKey(), "report-gen", "第三次"));
        assertEquals(2, upstream.calls());

        gatewayQuotas.recordTokens("tenant-a", 1_000);
        gatewayClock.advance(Duration.ofSeconds(61));
        HarnessException exhausted = assertThrows(HarnessException.class,
                () -> gateway.chat(LlmRequest.of(key.apiKey(), "report-gen", "第四次")));
        assertEquals(ErrorCode.QUOTA_EXCEEDED, exhausted.errorCode());
        assertEquals(2, upstream.calls());
        assertEquals("2027-01-01T00:00:00Z", exhausted.details().get("resetAt"));
    }

    // ---------- 3.5 成本计量 ----------

    @Test
    void meteringRecordsAndSummaryQueries() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        MeteringService metering = new MeteringService(clock);
        MeteringRecord r1 = metering.record("tenant-a", "report-gen", "qwen-72b", "qwen-large",
                100, 50, false, 0, false, 0.5);
        clock.advance(Duration.ofSeconds(10));
        MeteringRecord r2 = metering.record("tenant-a", "report-gen", "qwen-7b", "qwen-small",
                20, 10, true, 30, false, 0.0);
        clock.advance(Duration.ofSeconds(10));
        MeteringRecord r3 = metering.record("tenant-b", "rag-chat", "deepseek-chat", "ds",
                40, 20, false, 0, false, 0.2);

        assertTrue(r1.id().startsWith("meter-"));
        assertEquals(150L, r1.totalTokens());
        assertEquals(Instant.parse("2026-12-18T08:00:00Z"), r1.timestamp());
        assertEquals(Instant.parse("2026-12-18T08:00:20Z"), r3.timestamp());
        assertEquals(3, metering.records().size());

        // 租户隔离
        List<MeteringRecord> tenantA = metering.query("tenant-a", null, null, null);
        assertEquals(2, tenantA.size());
        assertEquals(r1.id(), tenantA.get(0).id());
        assertEquals(r2.id(), tenantA.get(1).id());
        assertTrue(metering.query("tenant-b", null, null, null).stream()
                .allMatch(r -> "tenant-b".equals(r.tenantId())));

        // 时间范围过滤
        List<MeteringRecord> ranged = metering.query("tenant-a", r2.timestamp(), r3.timestamp(), null);
        assertEquals(1, ranged.size());
        assertEquals(r2.id(), ranged.get(0).id());

        // 模型过滤同时匹配逻辑模型与实际模型
        assertEquals(2, metering.query("tenant-a", null, null, "report-gen").size());
        assertEquals(1, metering.query("tenant-a", null, null, "qwen-7b").size());
        assertEquals(0, metering.query("tenant-a", null, null, "unknown-model").size());
        assertThrows(HarnessException.class, () -> metering.query(null, null, null, null));

        // 汇总
        MeteringSummary summary = metering.summarize("tenant-a", null, null);
        assertEquals("tenant-a", summary.tenantId());
        assertEquals(2L, summary.calls());
        assertEquals(1L, summary.cacheHits());
        assertEquals(120L, summary.inputTokens());
        assertEquals(60L, summary.outputTokens());
        assertEquals(180L, summary.totalTokens());
        assertEquals(30L, summary.savedTokens());
        assertEquals(0.5d, summary.totalCost(), 1e-9);
        MeteringSummary.ModelUsage usage = summary.byModel().get("report-gen");
        assertNotNull(usage);
        assertEquals(2L, usage.calls());
        assertEquals(180L, usage.totalTokens());
        assertEquals(1L, usage.cacheHits());
        assertEquals(0.5d, usage.cost(), 1e-9);
        MeteringSummary tenantBSummary = metering.summarize("tenant-b", null, null);
        assertEquals(1L, tenantBSummary.calls());
        assertEquals(0.2d, tenantBSummary.totalCost(), 1e-9);
        assertFalse(tenantBSummary.byModel().containsKey("report-gen"));

        // 网关集成：调用后自动生成计量记录，费用按落地后端单价折算
        ModelRegistry registry = new ModelRegistry();
        ResilientModelInvoker invoker = new ResilientModelInvoker(ResiliencePolicy.defaults());
        registerStubBackend(registry, invoker, "stub-large", "qwen2.5-72b-stub",
                new DeterministicStubModelClient());
        registry.registerLogicalModel(LogicalModelDefinition.of("report-gen", "stub-large"));
        VirtualKeyService keys = new VirtualKeyService(clock);
        VirtualKey key = keys.issue("tenant-a", Set.of("report-gen"));
        MeteringService gatewayMetering = new MeteringService(clock);
        LlmGatewayService gateway = new LlmGatewayService(keys, registry, new ModelRouter(registry),
                new QuotaService(QuotaPolicy.DEFAULT, clock), new SemanticCache(), gatewayMetering, invoker);

        LlmResponse response = gateway.chat(LlmRequest.of(key.apiKey(), "report-gen", "生成报告摘要"));
        List<MeteringRecord> gatewayRecords = gatewayMetering.query("tenant-a", null, null, "report-gen");
        assertEquals(1, gatewayRecords.size());
        MeteringRecord gatewayRecord = gatewayRecords.get(0);
        assertEquals("report-gen", gatewayRecord.logicalModel());
        assertEquals("qwen2.5-72b-stub", gatewayRecord.actualModel());
        assertEquals("stub-large", gatewayRecord.backendId());
        assertEquals(response.inputTokens(), gatewayRecord.inputTokens());
        assertEquals(response.outputTokens(), gatewayRecord.outputTokens());
        assertFalse(gatewayRecord.cacheHit());
        assertFalse(gatewayRecord.degraded());
        double expectedCost = Math.round((response.inputTokens() / 1000.0d * 0.001
                + response.outputTokens() / 1000.0d * 0.002) * 1_000_000d) / 1_000_000d;
        assertTrue(gatewayRecord.cost() > 0.0);
        assertEquals(expectedCost, gatewayRecord.cost(), 1e-9);
        assertEquals(expectedCost, gatewayMetering.summarize("tenant-a", null, null).totalCost(), 1e-9);
    }

    // ---------- 3.6 上游适配、流式透传、重试、熔断与降级 ----------

    @Test
    void openAiCompatibleClientSupportsNonStreamAndSseStream() throws IOException {
        OpenAiCompatibleConfig deepseek = OpenAiCompatibleConfig.deepseek("ds-key", "deepseek-chat");
        assertEquals(ModelProvider.DEEPSEEK, deepseek.provider());
        assertEquals("https://api.deepseek.com/v1/chat/completions", deepseek.chatCompletionsUrl());
        assertEquals(Duration.ofSeconds(30), deepseek.timeout());
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
                OpenAiCompatibleConfig.qwen("q-key", "qwen-max").chatCompletionsUrl());
        OpenAiCompatibleConfig sglang = OpenAiCompatibleConfig.sglangTriton("http://10.0.0.5:8000/v1/",
                "qwen2.5-7b-instruct");
        assertEquals("http://10.0.0.5:8000/v1/chat/completions", sglang.chatCompletionsUrl());
        assertEquals(Duration.ofSeconds(60), sglang.timeout());
        assertEquals(ModelProvider.SGLANG_TRITON, sglang.provider());
        assertThrows(HarnessException.class, () -> new OpenAiCompatibleConfig(ModelProvider.DEEPSEEK, null,
                "k", " ", Duration.ofSeconds(1)));

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r);
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/v1/chat/completions", exchange -> {
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                if (!"Bearer test-key".equals(auth)) {
                    byte[] error = "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(401, error.length);
                    exchange.getResponseBody().write(error);
                    return;
                }
                JsonNode node = JsonUtils.mapper().readTree(body);
                String model = node.path("model").asText("");
                boolean stream = node.path("stream").asBoolean(false);
                if ("slow-model".equals(model)) {
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
                String responseText;
                if (stream) {
                    responseText = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"你\"}}]}\n\n"
                            + "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"好\"}}]}\n\n"
                            + "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],"
                            + "\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":3}}\n\n"
                            + "data: [DONE]\n\n";
                } else {
                    responseText = "{\"id\":\"chatcmpl-upstream\",\"model\":\"" + model + "\","
                            + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\","
                            + "\"content\":\"上游回复：你好\"},\"finish_reason\":\"stop\"}],"
                            + "\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":5,\"total_tokens\":12}}";
                }
                byte[] bytes = responseText.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (IOException ignored) {
                // 客户端提前断开（如超时场景）无需处理
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            OpenAiCompatibleModelClient client = new OpenAiCompatibleModelClient(
                    new OpenAiCompatibleConfig(ModelProvider.DEEPSEEK, baseUrl, "test-key", "deepseek-chat",
                            Duration.ofSeconds(3)));
            ModelCallRequest request = new ModelCallRequest("ds-backend", "deepseek-chat",
                    List.of(ChatMessage.system("你是助手"), ChatMessage.user("你好")), 0.3, 128, "faq", "trace-1");

            ModelResponse response = client.chat(request);
            assertEquals("上游回复：你好", response.content());
            assertEquals("deepseek-chat", response.actualModel());
            assertEquals(7, response.inputTokens());
            assertEquals(5, response.outputTokens());
            assertEquals("stop", response.finishReason());
            assertEquals("DEEPSEEK", response.metadata().get("provider"));

            List<String> chunks = new ArrayList<>();
            ModelResponse streamed = client.stream(request, chunks::add);
            assertEquals(List.of("你", "好"), chunks);
            assertEquals("你好", streamed.content());
            assertEquals(7, streamed.inputTokens());
            assertEquals(3, streamed.outputTokens());
            assertEquals("stop", streamed.finishReason());
            assertEquals(Boolean.TRUE, streamed.metadata().get("stream"));

            OpenAiCompatibleModelClient wrongKey = new OpenAiCompatibleModelClient(
                    new OpenAiCompatibleConfig(ModelProvider.DEEPSEEK, baseUrl, "bad-key", "deepseek-chat",
                            Duration.ofSeconds(3)));
            HarnessException unauthorized = assertThrows(HarnessException.class, () -> wrongKey.chat(request));
            assertEquals(ErrorCode.MODEL_UPSTREAM_ERROR, unauthorized.errorCode());
            assertEquals(401, unauthorized.details().get("status"));

            OpenAiCompatibleModelClient slowClient = new OpenAiCompatibleModelClient(
                    new OpenAiCompatibleConfig(ModelProvider.SGLANG_TRITON, baseUrl, "test-key", "slow-model",
                            Duration.ofMillis(150)));
            ModelCallRequest slowRequest = new ModelCallRequest("ds-backend", "slow-model",
                    List.of(ChatMessage.user("慢请求")), 0.3, 128, "faq", "trace-slow");
            HarnessException timeout = assertThrows(HarnessException.class, () -> slowClient.chat(slowRequest));
            assertEquals(ErrorCode.TIMEOUT, timeout.errorCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void deterministicStubStreamsChunksAndGatewayRecordsMetering() {
        DeterministicStubModelClient stub = new DeterministicStubModelClient();
        ModelCallRequest request = new ModelCallRequest("stub-small", "qwen2.5-7b-stub",
                List.of(ChatMessage.user("请生成一段足够长的章节摘要用于验证流式分段透传效果")), 0.7, 256,
                "chapter-summary", "trace-stream");
        ModelResponse plain = stub.chat(request);
        assertTrue(plain.content().startsWith("[确定性模型桩|qwen2.5-7b-stub] "));
        assertTrue(plain.inputTokens() > 0 && plain.outputTokens() > 0);
        assertEquals(Boolean.TRUE, plain.metadata().get("stub"));

        List<String> chunks = new ArrayList<>();
        ModelResponse streamed = stub.stream(request, chunks::add);
        assertTrue(chunks.size() > 1);
        assertEquals(streamed.content(), String.join("", chunks));
        assertEquals(Boolean.TRUE, streamed.metadata().get("stream"));

        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        ModelRegistry registry = new ModelRegistry();
        ResilientModelInvoker invoker = new ResilientModelInvoker(ResiliencePolicy.defaults());
        registerStubBackend(registry, invoker, "stub-small", "qwen2.5-7b-stub", stub);
        registry.registerLogicalModel(LogicalModelDefinition.of("report-gen", "stub-small"));
        VirtualKeyService keys = new VirtualKeyService(clock);
        VirtualKey key = keys.issue("tenant-a", Set.of("report-gen"));
        MeteringService metering = new MeteringService(clock);
        LlmGatewayService gateway = new LlmGatewayService(keys, registry, new ModelRouter(registry),
                new QuotaService(QuotaPolicy.DEFAULT, clock), new SemanticCache(), metering, invoker);

        List<String> gatewayChunks = new ArrayList<>();
        LlmResponse response = gateway.stream(
                LlmRequest.of(key.apiKey(), "report-gen", "请生成一段足够长的章节摘要用于验证流式分段透传效果")
                        .withScene("chapter-summary"), gatewayChunks::add);
        assertTrue(gatewayChunks.size() > 1);
        assertEquals(response.content(), String.join("", gatewayChunks));
        assertEquals("chapter-summary", response.metadata().get("scene"));
        assertEquals(1, metering.records().size());
        assertEquals(response.totalTokens(), metering.records().get(0).totalTokens());

        // 流式已输出片段后上游失败：不重试也不降级，避免重复输出
        BackendEndpoint primary = BackendEndpoint.stub("p-stream", "p-model");
        BackendEndpoint fallback = BackendEndpoint.stub("fb-stream", "fb-model");
        RoutingDecision route = new RoutingDecision("report-gen", null, false, primary, fallback);
        FailingModelClient partialFailure = new FailingModelClient(
                new HarnessException(ErrorCode.TIMEOUT, "流中途超时"), "部分输出");
        CountingModelClient fallbackClient = new CountingModelClient(new DeterministicStubModelClient());
        ResilientModelInvoker streamInvoker = new ResilientModelInvoker(
                new ResiliencePolicy(3, Duration.ZERO, 3, Duration.ofSeconds(10)), clock);
        streamInvoker.registerClient("p-stream", partialFailure);
        streamInvoker.registerClient("fb-stream", fallbackClient);
        List<String> partialChunks = new ArrayList<>();
        HarnessException error = assertThrows(HarnessException.class, () -> streamInvoker.stream(route,
                new ModelCallRequest("p-stream", "p-model", List.of(ChatMessage.user("流测试")), 0.5, 64,
                        null, "trace-s"), partialChunks::add));
        assertEquals(ErrorCode.TIMEOUT, error.errorCode());
        assertEquals(List.of("部分输出"), partialChunks);
        assertEquals(1, partialFailure.calls());
        assertEquals(0, fallbackClient.calls());
    }

    @Test
    void interruptedUpstreamCallIsCancelledWithoutRetryCircuitOrFallback() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r);
            thread.setDaemon(true);
            return thread;
        }));
        AtomicInteger upstreamHits = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            upstreamHits.incrementAndGet();
            try {
                exchange.getRequestBody().readAllBytes();
                Thread.sleep(1500);
                byte[] payload = ("{\"model\":\"slow-model\",\"choices\":[{\"index\":0,"
                        + "\"message\":{\"role\":\"assistant\",\"content\":\"迟到的回复\"},"
                        + "\"finish_reason\":\"stop\"}]}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            } catch (IOException | InterruptedException ignored) {
                // 客户端被取消断开无需处理
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            OpenAiCompatibleModelClient remoteClient = new OpenAiCompatibleModelClient(
                    new OpenAiCompatibleConfig(ModelProvider.QWEN, baseUrl, "test-key", "slow-model",
                            Duration.ofSeconds(10)));
            BackendEndpoint primary = BackendEndpoint.stub("platform-remote", "slow-model");
            BackendEndpoint fallback = BackendEndpoint.stub("fallback", "fallback-model");
            RoutingDecision route = new RoutingDecision("report-gen", null, false, primary, fallback);
            CountingModelClient fallbackClient = new CountingModelClient(new DeterministicStubModelClient());
            // 熔断阈值设为 1：若取消被误计为后端故障，熔断会立刻打开
            ResiliencePolicy policy = new ResiliencePolicy(3, Duration.ZERO, 1, Duration.ofSeconds(10));
            ResilientModelInvoker invoker = new ResilientModelInvoker(policy, clock);
            invoker.registerClient("platform-remote", remoteClient);
            invoker.registerClient("fallback", fallbackClient);
            ModelCallRequest request = new ModelCallRequest("platform-remote", "slow-model",
                    List.of(ChatMessage.user("超时取消测试")), 0.3, 128, "report-draft", "trace-cancel");

            Thread caller = Thread.currentThread();
            Thread interrupter = new Thread(() -> {
                long deadline = System.currentTimeMillis() + 3000;
                while (upstreamHits.get() == 0 && System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException ignored) {
                    return;
                }
                caller.interrupt();
            });
            interrupter.setDaemon(true);
            interrupter.start();
            HarnessException cancelled = assertThrows(HarnessException.class, () -> invoker.invoke(route, request));
            boolean interrupted = Thread.interrupted();
            interrupter.join(1000);
            assertEquals(ErrorCode.CANCELLED, cancelled.errorCode());
            assertEquals("platform-remote", cancelled.details().get("backendId"));
            assertTrue(interrupted, "被中断调用应保留线程中断标志");
            assertEquals(1, upstreamHits.get(), "取消后不应重试");
            assertEquals(0, fallbackClient.calls(), "取消后不应降级到备用后端");
            assertFalse(invoker.isCircuitOpen("platform-remote"), "取消不应计作熔断失败");

            // 取消后同一后端可继续正常调用（中断标志已清除、熔断未打开）
            CountingModelClient recovered = new CountingModelClient(new DeterministicStubModelClient());
            invoker.registerClient("platform-remote", recovered);
            InvocationOutcome ok = invoker.invoke(route, request);
            assertFalse(ok.degraded());
            assertEquals("platform-remote", ok.backend().backendId());
            assertEquals(1, ok.attempts());
            assertEquals(1, recovered.calls());
            assertFalse(invoker.isCircuitOpen("platform-remote"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void resilientInvokerRetriesTemporaryFailuresAndStopsOnNonRetryable() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        BackendEndpoint primary = BackendEndpoint.stub("primary", "stub-model");
        RoutingDecision route = new RoutingDecision("report-gen", null, false, primary, null);
        ModelCallRequest request = new ModelCallRequest("primary", "stub-model",
                List.of(ChatMessage.user("重试测试")), 0.5, 64, null, "trace-1");

        // 临时故障重试后成功
        FlakyModelClient flaky = new FlakyModelClient(1);
        ResilientModelInvoker invoker = new ResilientModelInvoker(ResiliencePolicy.defaults(), clock);
        invoker.registerClient("primary", flaky);
        InvocationOutcome outcome = invoker.invoke(route, request);
        assertEquals(2, outcome.attempts());
        assertEquals(2, flaky.calls());
        assertFalse(outcome.degraded());
        assertFalse(invoker.isCircuitOpen("primary"));
        assertTrue(outcome.response().content().contains("重试测试"));
        assertEquals("primary", outcome.backend().backendId());
        assertEquals("stub-model", outcome.response().actualModel());

        // 非可重试错误：立即失败，不重试
        FailingModelClient badRequest = new FailingModelClient(
                new HarnessException(ErrorCode.VALIDATION_ERROR, "不可重试错误"));
        ResilientModelInvoker strict = new ResilientModelInvoker(ResiliencePolicy.defaults(), clock);
        strict.registerClient("primary", badRequest);
        HarnessException nonRetryable = assertThrows(HarnessException.class, () -> strict.invoke(route, request));
        assertEquals(ErrorCode.VALIDATION_ERROR, nonRetryable.errorCode());
        assertEquals(1, badRequest.calls());
        assertFalse(strict.isCircuitOpen("primary"));

        // 未配置客户端：明确的校验错误
        HarnessException missingClient = assertThrows(HarnessException.class,
                () -> new ResilientModelInvoker(ResiliencePolicy.defaults(), clock).invoke(route, request));
        assertEquals(ErrorCode.VALIDATION_ERROR, missingClient.errorCode());
        assertThrows(HarnessException.class, () -> strict.registerClient(" ", flaky));
        assertThrows(HarnessException.class, () -> strict.registerClient("primary", null));
    }

    @Test
    void resilientInvokerOpensCircuitFallsBackAndRecoversHalfOpen() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        BackendEndpoint primary = BackendEndpoint.stub("primary", "primary-model");
        BackendEndpoint fallback = BackendEndpoint.stub("fallback", "fallback-model");
        RoutingDecision route = new RoutingDecision("report-gen", null, false, primary, fallback);
        RoutingDecision noFallbackRoute = new RoutingDecision("rag-chat", null, false, primary, null);
        ModelCallRequest request = new ModelCallRequest("primary", "primary-model",
                List.of(ChatMessage.user("降级测试")), 0.5, 64, null, "trace-2");
        ResiliencePolicy policy = new ResiliencePolicy(2, Duration.ZERO, 2, Duration.ofSeconds(10));

        FailingModelClient failingPrimary = new FailingModelClient(new HarnessException(ErrorCode.TIMEOUT, "模拟超时"));
        CountingModelClient fallbackClient = new CountingModelClient(new DeterministicStubModelClient());
        ResilientModelInvoker invoker = new ResilientModelInvoker(policy, clock);
        invoker.registerClient("primary", failingPrimary);
        invoker.registerClient("fallback", fallbackClient);

        // 主后端连续失败达到阈值触发熔断并切换降级后端
        InvocationOutcome first = invoker.invoke(route, request);
        assertTrue(first.degraded());
        assertEquals("fallback", first.backend().backendId());
        assertEquals("fallback-model", first.response().actualModel());
        assertEquals("primary", first.fallbackFromBackendId());
        assertEquals(3, first.attempts());
        assertEquals(2, failingPrimary.calls());
        assertEquals(1, fallbackClient.calls());
        assertTrue(invoker.isCircuitOpen("primary"));

        // 熔断开启期间直接走降级后端，不再调用主后端
        InvocationOutcome second = invoker.invoke(route, request);
        assertTrue(second.degraded());
        assertEquals(1, second.attempts());
        assertEquals(2, failingPrimary.calls());
        assertEquals(2, fallbackClient.calls());

        // 熔断时长结束后半开探测：失败一次即重新打开熔断
        clock.advance(Duration.ofSeconds(11));
        InvocationOutcome probe = invoker.invoke(route, request);
        assertTrue(probe.degraded());
        assertEquals(3, failingPrimary.calls());
        assertEquals(3, fallbackClient.calls());
        assertTrue(invoker.isCircuitOpen("primary"));

        // 无降级后端：首次返回 TIMEOUT，熔断期间返回 MODEL_CIRCUIT_OPEN
        FailingModelClient failingNoFallback = new FailingModelClient(new HarnessException(ErrorCode.TIMEOUT, "模拟超时"));
        ResilientModelInvoker bareInvoker = new ResilientModelInvoker(policy, clock);
        bareInvoker.registerClient("primary", failingNoFallback);
        HarnessException timeout = assertThrows(HarnessException.class, () -> bareInvoker.invoke(noFallbackRoute, request));
        assertEquals(ErrorCode.TIMEOUT, timeout.errorCode());
        assertEquals(2, failingNoFallback.calls());
        assertTrue(bareInvoker.isCircuitOpen("primary"));
        HarnessException circuitOpen = assertThrows(HarnessException.class,
                () -> bareInvoker.invoke(noFallbackRoute, request));
        assertEquals(ErrorCode.MODEL_CIRCUIT_OPEN, circuitOpen.errorCode());
        assertEquals(2, failingNoFallback.calls());

        // 半开探测成功则恢复主后端
        FlakyModelClient recovering = new FlakyModelClient(2);
        ResilientModelInvoker recoveringInvoker = new ResilientModelInvoker(policy, clock);
        recoveringInvoker.registerClient("primary", recovering);
        HarnessException exhausted = assertThrows(HarnessException.class,
                () -> recoveringInvoker.invoke(noFallbackRoute, request));
        assertEquals(ErrorCode.MODEL_UPSTREAM_ERROR, exhausted.errorCode());
        assertTrue(recoveringInvoker.isCircuitOpen("primary"));
        clock.advance(Duration.ofSeconds(11));
        InvocationOutcome recovered = recoveringInvoker.invoke(noFallbackRoute, request);
        assertFalse(recovered.degraded());
        assertEquals(1, recovered.attempts());
        assertEquals("primary", recovered.backend().backendId());
        assertFalse(recoveringInvoker.isCircuitOpen("primary"));
        assertEquals(3, recovering.calls());

        // 主后端与降级后端均失败时返回降级后端的错误码并附带主后端信息
        FailingModelClient failingFallback = new FailingModelClient(
                new HarnessException(ErrorCode.MODEL_UPSTREAM_ERROR, "降级后端也挂了"));
        ResilientModelInvoker doubleFailInvoker = new ResilientModelInvoker(policy, clock);
        doubleFailInvoker.registerClient("primary", new FailingModelClient(new HarnessException(ErrorCode.TIMEOUT, "超时")));
        doubleFailInvoker.registerClient("fallback", failingFallback);
        HarnessException bothFailed = assertThrows(HarnessException.class, () -> doubleFailInvoker.invoke(route, request));
        assertEquals(ErrorCode.MODEL_UPSTREAM_ERROR, bothFailed.errorCode());
        assertEquals("primary", bothFailed.details().get("primaryBackendId"));
        assertEquals("fallback", bothFailed.details().get("fallbackBackendId"));
    }

    @Test
    void gatewayMarksDegradedAndReturnsRecognizableErrorCodes() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        ModelRegistry registry = new ModelRegistry();
        registry.registerBackend(BackendEndpoint.stub("primary", "primary-model"));
        registry.registerBackend(BackendEndpoint.stub("fallback", "fallback-model"));
        registry.registerBackend(BackendEndpoint.stub("primary2", "primary-model-2"));
        registry.registerLogicalModel(LogicalModelDefinition.of("resilient-chat", "primary")
                .withFallbackBackend("fallback"));
        registry.registerLogicalModel(LogicalModelDefinition.of("strict-chat", "primary2"));

        VirtualKeyService keys = new VirtualKeyService(clock);
        VirtualKey key = keys.issue("tenant-a", Set.of("*"));
        FailingModelClient failingPrimary = new FailingModelClient(new HarnessException(ErrorCode.TIMEOUT, "模拟超时"));
        FailingModelClient failingPrimary2 = new FailingModelClient(new HarnessException(ErrorCode.TIMEOUT, "模拟超时"));
        CountingModelClient fallbackClient = new CountingModelClient(new DeterministicStubModelClient());
        ResilientModelInvoker invoker = new ResilientModelInvoker(
                new ResiliencePolicy(2, Duration.ZERO, 2, Duration.ofSeconds(10)), clock);
        invoker.registerClient("primary", failingPrimary);
        invoker.registerClient("primary2", failingPrimary2);
        invoker.registerClient("fallback", fallbackClient);
        MeteringService metering = new MeteringService(clock);
        MetricsService metrics = new MetricsService(clock);
        LlmGatewayService gateway = new LlmGatewayService(keys, registry, new ModelRouter(registry),
                new QuotaService(QuotaPolicy.DEFAULT, clock), new SemanticCache(), metering, invoker, metrics);

        LlmResponse degraded = gateway.chat(LlmRequest.of(key.apiKey(), "resilient-chat", "降级后的回答")
                .withAgentId("report-agent").withTraceId("trace-9"));
        assertTrue(degraded.degraded());
        assertEquals("fallback", degraded.backendId());
        assertEquals("fallback-model", degraded.actualModel());
        assertEquals("primary", degraded.metadata().get("degradedFrom"));
        assertEquals("trace-9", degraded.metadata().get("traceId"));
        assertEquals("tenant-a", degraded.metadata().get("tenantId"));
        assertEquals(2, failingPrimary.calls());
        assertEquals(1, fallbackClient.calls());
        MeteringRecord degradedRecord = metering.records().get(0);
        assertTrue(degradedRecord.degraded());
        assertEquals("fallback", degradedRecord.backendId());
        assertEquals("tenant-a", degradedRecord.tenantId());
        assertEquals(1L, metrics.aggregate("tenant-a", null, null).degradedCalls());
        assertEquals("report-agent", metrics.aggregate("tenant-a", null, null).byAgent().keySet().iterator().next());

        // 主后端熔断开启后直接降级
        LlmResponse secondDegraded = gateway.chat(LlmRequest.of(key.apiKey(), "resilient-chat", "第二次降级")
                .withAgentId("report-agent"));
        assertTrue(secondDegraded.degraded());
        assertEquals(2, failingPrimary.calls());
        assertEquals(2, fallbackClient.calls());

        // 无降级逻辑模型：首次 TIMEOUT，熔断开启后 MODEL_CIRCUIT_OPEN，均计入错误指标
        HarnessException timeout = assertThrows(HarnessException.class,
                () -> gateway.chat(LlmRequest.of(key.apiKey(), "strict-chat", "超时测试")));
        assertEquals(ErrorCode.TIMEOUT, timeout.errorCode());
        assertEquals(2, failingPrimary2.calls());
        HarnessException circuitOpen = assertThrows(HarnessException.class,
                () -> gateway.chat(LlmRequest.of(key.apiKey(), "strict-chat", "熔断测试")));
        assertEquals(ErrorCode.MODEL_CIRCUIT_OPEN, circuitOpen.errorCode());
        assertEquals(2, failingPrimary2.calls());
        assertEquals(2L, metrics.aggregate("tenant-a", null, null).modelErrors());
        assertEquals(4L, metrics.aggregate("tenant-a", null, null).modelCalls());
    }

    // ---------- 2.2 只读监控计数（缓存条目总数与 RPM 窗口已用/剩余） ----------

    @Test
    void readOnlyCacheAndQuotaCountersDoNotConsumeQuotaOrMutateWindow() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        SemanticCache cache = new SemanticCache(new HashedBagEmbedding());
        assertEquals(0, cache.totalEntries(), "空缓存应返回 0 条目");

        LlmResponse resp = new LlmResponse("内容", "faq-model", "qwen2.5-7b-instruct", "small-7b", "faq",
                10, 20, false, false, "stop", Map.of());
        cache.put("tenant-a", "rag-chat", "差旅报销政策是什么", resp);
        cache.put("tenant-a", "report-gen", "生成周报摘要", resp);
        cache.put("tenant-b", "rag-chat", "差旅报销政策是什么", resp);
        assertEquals(3, cache.totalEntries(), "totalEntries 应跨租户与逻辑模型 scope 汇总");

        // 相似查询替换旧条目后总数不增长；清理单个 scope / 全部后汇总同步下降
        cache.put("tenant-a", "rag-chat", "差旅报销政策是什么呢", resp);
        assertEquals(1, cache.scopeSize("tenant-a", "rag-chat"));
        assertEquals(3, cache.totalEntries());
        cache.clearScope("tenant-a", "rag-chat");
        assertEquals(2, cache.totalEntries());
        cache.clearAll();
        assertEquals(0, cache.totalEntries());

        QuotaService quotas = new QuotaService(new QuotaPolicy(3, 1_000), clock);
        // 空租户：已用 0、剩余为上限，且读取不创建租户状态
        assertEquals(0L, quotas.rpmUsed("tenant-empty"));
        assertEquals(3L, quotas.rpmRemaining("tenant-empty"));
        assertEquals(0L, quotas.usedTokens("tenant-empty"));

        quotas.acquire("tenant-a");
        assertEquals(1L, quotas.rpmUsed("tenant-a"));
        assertEquals(2L, quotas.rpmRemaining("tenant-a"));
        quotas.acquire("tenant-a");
        assertEquals(2L, quotas.rpmUsed("tenant-a"));

        // 重复只读读取不登记新请求：后续 acquire 仍可完成第 3 次，第 4 次才限流
        for (int i = 0; i < 5; i++) {
            assertEquals(2L, quotas.rpmUsed("tenant-a"));
            assertEquals(1L, quotas.rpmRemaining("tenant-a"));
        }
        quotas.acquire("tenant-a");
        assertEquals(3L, quotas.rpmUsed("tenant-a"));
        assertEquals(0L, quotas.rpmRemaining("tenant-a"));
        HarnessException limited = assertThrows(HarnessException.class, () -> quotas.acquire("tenant-a"));
        assertEquals(ErrorCode.RATE_LIMITED, limited.errorCode());
        assertEquals(3L, quotas.rpmUsed("tenant-a"), "被拒绝的 acquire 不计入窗口");

        // 超出 60 秒窗口的时间戳不计入读取，但读取本身不清理旧时间戳；后续 acquire 仍按滑动窗口判定
        clock.advance(Duration.ofMillis(QuotaService.WINDOW_MILLIS + 1));
        assertEquals(0L, quotas.rpmUsed("tenant-a"));
        assertEquals(3L, quotas.rpmRemaining("tenant-a"));
        quotas.acquire("tenant-a");
        assertEquals(1L, quotas.rpmUsed("tenant-a"));
        assertEquals(2L, quotas.rpmRemaining("tenant-a"));
        assertEquals(0L, quotas.rpmUsed("tenant-empty"));

        // 取消 RPM 限制时剩余数返回 0
        quotas.setPolicy(new QuotaPolicy(0, 1_000));
        assertEquals(0L, quotas.rpmRemaining("tenant-a"));
    }

    // ---------- 25.1 运行时注销与 custom: 租户归属校验 ----------

    @Test
    void unregisterOnlyAllowsConsoleUserAndPlatformRemoteEntriesAndClearsCircuit() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        ModelRegistry registry = new ModelRegistry();
        ResilientModelInvoker invoker = new ResilientModelInvoker(
                new ResiliencePolicy(2, Duration.ZERO, 2, Duration.ofSeconds(10)), clock);
        registerStubBackend(registry, invoker, "stub-small", "qwen2.5-7b-stub",
                new DeterministicStubModelClient());
        registry.registerLogicalModel(LogicalModelDefinition.of("report-gen", "stub-small"));

        // 内置后端与逻辑模型不可注销
        assertFalse(registry.unregisterBackend("stub-small"));
        assertFalse(registry.unregisterBackend("platform-remote-other"));
        assertFalse(registry.unregisterBackend(" "));
        assertFalse(registry.unregisterBackend(null));
        assertTrue(registry.backend("stub-small").isPresent());
        assertFalse(registry.unregisterLogicalModel("report-gen"));
        assertFalse(registry.unregisterLogicalModel(" "));
        assertFalse(registry.unregisterLogicalModel(null));
        assertTrue(registry.logicalModel("report-gen").isPresent());
        assertFalse(invoker.unregisterClient("stub-small"));
        // 内置后端仍可正常调用
        RoutingDecision route = new RoutingDecision("report-gen", null, false,
                registry.requireBackend("stub-small"), null);
        ModelCallRequest call = new ModelCallRequest("stub-small", "qwen2.5-7b-stub",
                List.of(ChatMessage.user("内置后端仍可调用")), 0.5, 64, null, "trace-u-1");
        assertEquals("stub-small", invoker.invoke(route, call).backend().backendId());

        // 自定义后端、逻辑模型与客户端可注销
        registry.registerBackend(new BackendEndpoint("console-user-c1", ModelProvider.DEEPSEEK, null,
                "deepseek-chat", "sk-secret-1", 0, 0));
        registry.registerLogicalModel(LogicalModelDefinition.of("custom:tenant-a:c1", "console-user-c1"));
        invoker.registerClient("console-user-c1", new DeterministicStubModelClient());
        assertTrue(registry.unregisterLogicalModel("custom:tenant-a:c1"));
        assertFalse(registry.logicalModel("custom:tenant-a:c1").isPresent());
        assertTrue(registry.unregisterBackend("console-user-c1"));
        assertFalse(registry.backend("console-user-c1").isPresent());
        assertTrue(invoker.unregisterClient("console-user-c1"));
        // 重复注销返回 false
        assertFalse(registry.unregisterBackend("console-user-c1"));
        assertFalse(registry.unregisterLogicalModel("custom:tenant-a:c1"));
        assertFalse(invoker.unregisterClient("console-user-c1"));

        // platform-remote：注销成功并清理熔断器状态
        BackendEndpoint remote = new BackendEndpoint(ModelRegistry.PLATFORM_REMOTE_BACKEND,
                ModelProvider.DEEPSEEK, "https://api.deepseek.com/v1", "deepseek-chat", "sk-secret-2", 0, 0);
        registry.registerBackend(remote);
        invoker.registerClient(ModelRegistry.PLATFORM_REMOTE_BACKEND,
                new FailingModelClient(new HarnessException(ErrorCode.TIMEOUT, "模拟超时")));
        RoutingDecision remoteRoute = new RoutingDecision("report-gen", null, false, remote, null);
        ModelCallRequest remoteCall = new ModelCallRequest(ModelRegistry.PLATFORM_REMOTE_BACKEND,
                "deepseek-chat", List.of(ChatMessage.user("熔断")), 0.5, 64, null, "trace-u-2");
        assertThrows(HarnessException.class, () -> invoker.invoke(remoteRoute, remoteCall));
        assertTrue(invoker.isCircuitOpen(ModelRegistry.PLATFORM_REMOTE_BACKEND));
        assertTrue(invoker.unregisterClient(ModelRegistry.PLATFORM_REMOTE_BACKEND));
        assertFalse(invoker.isCircuitOpen(ModelRegistry.PLATFORM_REMOTE_BACKEND), "注销客户端应同步清理熔断器状态");
        assertTrue(registry.unregisterBackend(ModelRegistry.PLATFORM_REMOTE_BACKEND));
        assertFalse(registry.backend(ModelRegistry.PLATFORM_REMOTE_BACKEND).isPresent());
    }

    @Test
    void customLogicalModelRejectsCrossTenantCallsEvenWithWildcardKey() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
        ModelRegistry registry = new ModelRegistry();
        ResilientModelInvoker invoker = new ResilientModelInvoker(ResiliencePolicy.defaults(), clock);
        CountingModelClient customClient = new CountingModelClient(new DeterministicStubModelClient());
        registry.registerBackend(new BackendEndpoint("console-user-c1", ModelProvider.DEEPSEEK, null,
                "deepseek-chat", "sk-secret", 0, 0));
        invoker.registerClient("console-user-c1", customClient);
        registry.registerLogicalModel(LogicalModelDefinition.of("custom:tenant-a:c1", "console-user-c1"));

        VirtualKeyService keys = new VirtualKeyService(clock);
        VirtualKey tenantAKey = keys.issue("tenant-a", Set.of("*"));
        VirtualKey tenantBKey = keys.issue("tenant-b", Set.of("*"));
        LlmGatewayService gateway = new LlmGatewayService(keys, registry, new ModelRouter(registry),
                new QuotaService(QuotaPolicy.DEFAULT, clock), new SemanticCache(), new MeteringService(clock), invoker);

        // 同租户可访问自定义逻辑模型
        LlmResponse own = gateway.chat(LlmRequest.of(tenantAKey.apiKey(), "custom:tenant-a:c1", "你好"));
        assertEquals("console-user-c1", own.backendId());
        assertEquals(1, customClient.calls());

        // 跨租户（即便持有通配符 Key）被拒且不产生上游调用
        HarnessException crossTenant = assertThrows(HarnessException.class,
                () -> gateway.chat(LlmRequest.of(tenantBKey.apiKey(), "custom:tenant-a:c1", "窃取")));
        assertEquals(ErrorCode.FORBIDDEN, crossTenant.errorCode());
        assertEquals(1, customClient.calls());

        // 其他租户自己的自定义模型仍可访问
        registry.registerBackend(new BackendEndpoint("console-user-c2", ModelProvider.DEEPSEEK, null,
                "deepseek-chat", "sk-secret", 0, 0));
        invoker.registerClient("console-user-c2", customClient);
        registry.registerLogicalModel(LogicalModelDefinition.of("custom:tenant-b:c2", "console-user-c2"));
        LlmResponse tenantBOwn = gateway.chat(LlmRequest.of(tenantBKey.apiKey(), "custom:tenant-b:c2", "你好"));
        assertEquals("console-user-c2", tenantBOwn.backendId());
        assertEquals(2, customClient.calls());
    }

    @Test
    void openAiCompatibleClientAdaptsRestrictedTemperatureAndSanitizesUpstreamError() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r);
            thread.setDaemon(true);
            return thread;
        }));
        java.util.concurrent.atomic.AtomicReference<String> lastBody = new java.util.concurrent.atomic.AtomicReference<>();
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode node = JsonUtils.mapper().readTree(body);
                lastBody.set(body);
                requests.incrementAndGet();
                String model = node.path("model").asText("");
                boolean restrictedTemperature = node.has("temperature")
                        && node.path("temperature").asDouble() != 0.0d
                        && node.path("temperature").asDouble() != 1.0d;
                if ("bad-model".equals(model) || ("kimi-k3.1-pro".equals(model) && restrictedTemperature)) {
                    byte[] error = ("{\"error\":{\"message\":\"Parameter 'temperature' is not supported for kimi-k3 model, token sk-test-secret-123456\",\"type\":\"invalid_request_error\"}}")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(400, error.length);
                    exchange.getResponseBody().write(error);
                    return;
                }
                String text = "{\"id\":\"chatcmpl-temp\",\"model\":\"" + model + "\","
                        + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":1,\"total_tokens\":4}}";
                byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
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
            OpenAiCompatibleModelClient kimi = new OpenAiCompatibleModelClient(
                    new OpenAiCompatibleConfig(ModelProvider.DEEPSEEK, baseUrl, "kimi-key", "kimi-k3.1-pro",
                            Duration.ofSeconds(3)));
            ModelCallRequest defaultTemp = new ModelCallRequest("console-user-kimi", "kimi-k3.1-pro",
                    List.of(ChatMessage.user("name one planet")), 0.7, 128, "faq", "trace-kimi-1");
            assertEquals("ok", kimi.chat(defaultTemp).content());
            assertFalse(JsonUtils.mapper().readTree(lastBody.get()).has("temperature"),
                    "kimi-k3 不支持的默认温度应被省略");
            assertEquals(1, requests.get());

            ModelCallRequest zeroTemp = new ModelCallRequest("console-user-kimi", "kimi-k3.1-pro",
                    List.of(ChatMessage.user("name one planet")), 0.0, 128, "faq", "trace-kimi-2");
            assertEquals("ok", kimi.chat(zeroTemp).content());
            assertEquals(0.0, JsonUtils.mapper().readTree(lastBody.get()).path("temperature").asDouble(), 0.0001d);

            OpenAiCompatibleModelClient qwen = new OpenAiCompatibleModelClient(
                    new OpenAiCompatibleConfig(ModelProvider.DEEPSEEK, baseUrl, "qwen-key", "qwen4-max",
                            Duration.ofSeconds(3)));
            ModelCallRequest qwenRequest = new ModelCallRequest("console-user-qwen", "qwen4-max",
                    List.of(ChatMessage.user("你好")), 0.3, 128, "faq", "trace-qwen");
            assertEquals("ok", qwen.chat(qwenRequest).content());
            assertEquals(0.3, JsonUtils.mapper().readTree(lastBody.get()).path("temperature").asDouble(), 0.0001d);

            // 上游 4xx 错误体脱敏透出，且客户端错误不重试、不计熔断
            OpenAiCompatibleModelClient bad = new OpenAiCompatibleModelClient(
                    new OpenAiCompatibleConfig(ModelProvider.DEEPSEEK, baseUrl, "kimi-key", "bad-model",
                            Duration.ofSeconds(3)));
            ModelCallRequest badRequest = new ModelCallRequest("console-user-bad", "bad-model",
                    List.of(ChatMessage.user("你好")), 0.7, 128, "faq", "trace-bad");
            HarnessException error = assertThrows(HarnessException.class, () -> bad.chat(badRequest));
            assertEquals(ErrorCode.MODEL_UPSTREAM_ERROR, error.errorCode());
            assertEquals(400, error.details().get("status"));
            assertTrue(error.getMessage().contains("is not supported"));
            assertFalse(error.getMessage().contains("sk-test-secret"));
            String upstreamMessage = String.valueOf(error.details().get("upstreamMessage"));
            assertTrue(upstreamMessage.contains("sk-***"));
            assertFalse(upstreamMessage.contains("sk-test-secret"));

            MutableClock clock = new MutableClock(Instant.parse("2026-12-18T08:00:00Z"));
            ResilientModelInvoker invoker = new ResilientModelInvoker(
                    new ResiliencePolicy(2, Duration.ZERO, 1, Duration.ofSeconds(10)), clock);
            invoker.registerClient("console-user-bad", bad);
            BackendEndpoint badBackend = new BackendEndpoint("console-user-bad", ModelProvider.DEEPSEEK, baseUrl,
                    "bad-model", "kimi-key", 0.0d, 0.0d);
            RoutingDecision route = new RoutingDecision("custom:t:c", null, false, badBackend, null);
            int before = requests.get();
            HarnessException first = assertThrows(HarnessException.class, () -> invoker.invoke(route, badRequest));
            assertEquals(ErrorCode.MODEL_UPSTREAM_ERROR, first.errorCode());
            assertEquals(1, requests.get() - before, "上游 4xx 请求级错误不应重试");
            assertFalse(invoker.isCircuitOpen("console-user-bad"), "上游 4xx 错误不应计入熔断失败");
            HarnessException second = assertThrows(HarnessException.class, () -> invoker.invoke(route, badRequest));
            assertEquals(ErrorCode.MODEL_UPSTREAM_ERROR, second.errorCode(), "熔断未开启时再次调用应仍返回上游错误");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void openAiCompatibleClientSerializesToolProtocolAndParsesToolCallResponse() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r);
            thread.setDaemon(true);
            return thread;
        }));
        List<String> requestBodies = java.util.Collections.synchronizedList(new ArrayList<>());
        server.createContext("/v1/chat/completions", exchange -> {
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                JsonNode node = JsonUtils.mapper().readTree(body);
                requestBodies.add(body);
                String model = node.path("model").asText("");
                Map<String, Object> response = new java.util.LinkedHashMap<>();
                response.put("id", "chatcmpl-f07");
                response.put("model", model);
                Map<String, Object> message = new java.util.LinkedHashMap<>();
                message.put("role", "assistant");
                String finishReason;
                if ("length-model".equals(model)) {
                    message.put("content", "");
                    finishReason = "length";
                } else if ("malformed-tool-model".equals(model)) {
                    message.put("content", null);
                    message.put("tool_calls", List.of(
                            toolCallNode("bad-1", "evidence_search", "not-json"),
                            toolCallNode("bad-2", "", "{}")));
                    finishReason = "tool_calls";
                } else {
                    boolean hasToolMessage = false;
                    for (JsonNode item : node.path("messages")) {
                        if ("tool".equals(item.path("role").asText())) {
                            hasToolMessage = true;
                        }
                    }
                    if (hasToolMessage) {
                        message.put("content", "基于证据的结论");
                        finishReason = "stop";
                    } else {
                        message.put("content", null);
                        message.put("reasoning_content", "先检索知识库中的证据");
                        message.put("tool_calls", List.of(toolCallNode("call-upstream-1", "evidence_search",
                                "{\"query\":\"华东区回款风险\"}")));
                        finishReason = "tool_calls";
                    }
                }
                Map<String, Object> choice = new java.util.LinkedHashMap<>();
                choice.put("index", 0);
                choice.put("message", message);
                choice.put("finish_reason", finishReason);
                response.put("choices", List.of(choice));
                response.put("usage", Map.of("prompt_tokens", 21, "completion_tokens", 9, "total_tokens", 30));
                byte[] bytes = JsonUtils.toJson(response).getBytes(StandardCharsets.UTF_8);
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
            OpenAiCompatibleModelClient client = new OpenAiCompatibleModelClient(
                    new OpenAiCompatibleConfig(ModelProvider.DEEPSEEK, baseUrl, "tool-key", "qwen4-max",
                            Duration.ofSeconds(3)));
            ToolSpec evidenceTool = new ToolSpec("evidence_search", "检索知识库证据",
                    Map.of("type", "object", "properties", Map.of("query", Map.of("type", "string")),
                            "required", List.of("query")));

            // 第一回合：下发 tools 声明，上游返回 tool_calls 与 reasoning_content（content 为 null）
            ModelCallRequest first = new ModelCallRequest("console-user-f07", "qwen4-max",
                    List.of(ChatMessage.system("你是报告助手"), ChatMessage.user("生成季度经营报告")),
                    0.3, 256, "report", "trace-f07-1", List.of(evidenceTool));
            ModelResponse firstResponse = client.chat(first);

            JsonNode firstPayload = JsonUtils.mapper().readTree(requestBodies.get(0));
            JsonNode toolsNode = firstPayload.path("tools");
            assertEquals(1, toolsNode.size(), "请求应下发工具声明");
            assertEquals("function", toolsNode.get(0).path("type").asText());
            assertEquals("evidence_search", toolsNode.get(0).path("function").path("name").asText());
            assertEquals("检索知识库证据", toolsNode.get(0).path("function").path("description").asText());
            assertEquals("object", toolsNode.get(0).path("function").path("parameters").path("type").asText());
            assertEquals("query",
                    toolsNode.get(0).path("function").path("parameters").path("required").get(0).asText());

            assertEquals("", firstResponse.content(), "content 为 null 时应归一化为空字符串");
            assertEquals("tool_calls", firstResponse.finishReason());
            assertEquals(1, firstResponse.toolCalls().size());
            assertEquals("call-upstream-1", firstResponse.toolCalls().get(0).id());
            assertEquals("evidence_search", firstResponse.toolCalls().get(0).name());
            assertEquals("华东区回款风险", firstResponse.toolCalls().get(0).arguments().get("query"));
            assertEquals(21, firstResponse.inputTokens());
            assertEquals(9, firstResponse.outputTokens());
            assertEquals(true, firstResponse.metadata().get("reasoningContentPresent"));
            assertEquals("先检索知识库中的证据".length(), firstResponse.metadata().get("reasoningContentLength"));

            // 第二回合：assistant.tool_calls 与 tool 消息应序列化为 OpenAI 协议字段
            ToolCall parsed = firstResponse.toolCalls().get(0);
            ModelCallRequest second = new ModelCallRequest("console-user-f07", "qwen4-max",
                    List.of(ChatMessage.system("你是报告助手"), ChatMessage.user("生成季度经营报告"),
                            ChatMessage.assistantToolCalls("", List.of(parsed)),
                            ChatMessage.tool(parsed.id(), "[evidence_search] 命中 2 条证据")),
                    0.3, 256, "report", "trace-f07-2");
            ModelResponse secondResponse = client.chat(second);

            JsonNode secondPayload = JsonUtils.mapper().readTree(requestBodies.get(1));
            JsonNode secondMessages = secondPayload.path("messages");
            JsonNode assistantMessage = secondMessages.get(2);
            assertEquals("assistant", assistantMessage.path("role").asText());
            assertEquals("call-upstream-1", assistantMessage.path("tool_calls").get(0).path("id").asText());
            assertEquals("function", assistantMessage.path("tool_calls").get(0).path("type").asText());
            assertEquals("evidence_search",
                    assistantMessage.path("tool_calls").get(0).path("function").path("name").asText());
            JsonNode argumentsNode = JsonUtils.mapper().readTree(
                    assistantMessage.path("tool_calls").get(0).path("function").path("arguments").asText());
            assertEquals("华东区回款风险", argumentsNode.path("query").asText());
            JsonNode toolMessage = secondMessages.get(3);
            assertEquals("tool", toolMessage.path("role").asText());
            assertEquals("call-upstream-1", toolMessage.path("tool_call_id").asText());
            assertEquals("[evidence_search] 命中 2 条证据", toolMessage.path("content").asText());
            assertEquals("基于证据的结论", secondResponse.content());
            assertFalse(secondResponse.hasToolCalls());
            assertEquals("stop", secondResponse.finishReason());

            // finish_reason=length 且 content 为空时应如实透出给上层判定
            ModelCallRequest truncated = new ModelCallRequest("console-user-f07", "length-model",
                    List.of(ChatMessage.user("请输出完整报告")), 0.3, 256, "report", "trace-f07-3");
            ModelResponse truncatedResponse = client.chat(truncated);
            assertEquals("", truncatedResponse.content());
            assertEquals("length", truncatedResponse.finishReason());
            assertFalse(truncatedResponse.hasToolCalls());

            // 非 JSON 参数按空参数处理，函数名为空的调用被忽略
            ModelCallRequest malformed = new ModelCallRequest("console-user-f07", "malformed-tool-model",
                    List.of(ChatMessage.user("异常响应")), 0.3, 256, "report", "trace-f07-4");
            ModelResponse malformedResponse = client.chat(malformed);
            assertEquals(1, malformedResponse.toolCalls().size());
            assertEquals("evidence_search", malformedResponse.toolCalls().get(0).name());
            assertTrue(malformedResponse.toolCalls().get(0).arguments().isEmpty());
        } finally {
            server.stop(0);
        }
    }

    private static Map<String, Object> toolCallNode(String id, String name, String arguments) {
        Map<String, Object> function = new java.util.LinkedHashMap<>();
        function.put("name", name);
        function.put("arguments", arguments);
        Map<String, Object> toolCall = new java.util.LinkedHashMap<>();
        toolCall.put("id", id);
        toolCall.put("type", "function");
        toolCall.put("function", function);
        return toolCall;
    }
}
