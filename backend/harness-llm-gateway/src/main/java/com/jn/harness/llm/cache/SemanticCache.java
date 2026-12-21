package com.jn.harness.llm.cache;

import com.jn.harness.llm.model.LlmResponse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** 语义缓存：按租户与逻辑模型隔离，向量余弦相似度达到阈值即命中；命中直接返回并计入节省统计。 */
public class SemanticCache {

    public static final double DEFAULT_THRESHOLD = 0.90;

    private static final class CacheEntry {
        private final String query;
        private final double[] vector;
        private final LlmResponse response;

        private CacheEntry(String query, double[] vector, LlmResponse response) {
            this.query = query;
            this.vector = vector;
            this.response = response;
        }
    }

    private final EmbeddingPort embeddingPort;
    private final double threshold;
    private final Map<String, List<CacheEntry>> scopes = new ConcurrentHashMap<>();
    private final AtomicLong hitCount = new AtomicLong();
    private final AtomicLong missCount = new AtomicLong();
    private final AtomicLong writeCount = new AtomicLong();
    private final AtomicLong savedCallCount = new AtomicLong();
    private final AtomicLong savedTokenCount = new AtomicLong();

    public SemanticCache() {
        this(new HashedBagEmbedding());
    }

    public SemanticCache(EmbeddingPort embeddingPort) {
        this(embeddingPort, DEFAULT_THRESHOLD);
    }

    public SemanticCache(EmbeddingPort embeddingPort, double threshold) {
        this.embeddingPort = embeddingPort == null ? new HashedBagEmbedding() : embeddingPort;
        this.threshold = threshold <= 0d || threshold > 1d ? DEFAULT_THRESHOLD : threshold;
    }

    public double threshold() {
        return threshold;
    }

    /** 查询语义缓存；命中时返回带 cacheHit 标记与相似度元数据的响应。 */
    public Optional<LlmResponse> lookup(String tenantId, String logicalModel, String queryText) {
        String scope = scopeKey(tenantId, logicalModel);
        List<CacheEntry> entries = scopes.get(scope);
        if (entries == null) {
            missCount.incrementAndGet();
            return Optional.empty();
        }
        double[] vector = embeddingPort.embed(queryText == null ? "" : queryText);
        synchronized (entries) {
            CacheEntry best = null;
            double bestSimilarity = -1d;
            for (CacheEntry entry : entries) {
                double similarity = cosine(vector, entry.vector);
                if (similarity > bestSimilarity) {
                    bestSimilarity = similarity;
                    best = entry;
                }
            }
            if (best != null && bestSimilarity >= threshold) {
                hitCount.incrementAndGet();
                savedCallCount.incrementAndGet();
                long savedTokens = best.response.totalTokens();
                savedTokenCount.addAndGet(savedTokens);
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("cacheSimilarity", Math.round(bestSimilarity * 10000d) / 10000d);
                extra.put("cacheSavedTokens", savedTokens);
                return Optional.of(best.response.withCacheHit(true).mergeMetadata(extra));
            }
        }
        missCount.incrementAndGet();
        return Optional.empty();
    }

    /** 写入语义缓存；相似度达到阈值的旧条目会被替换，空内容不写入。 */
    public void put(String tenantId, String logicalModel, String queryText, LlmResponse response) {
        if (response == null || response.content() == null || response.content().isBlank()) {
            return;
        }
        String scope = scopeKey(tenantId, logicalModel);
        double[] vector = embeddingPort.embed(queryText == null ? "" : queryText);
        List<CacheEntry> entries = scopes.computeIfAbsent(scope, k -> new ArrayList<>());
        synchronized (entries) {
            entries.removeIf(entry -> cosine(vector, entry.vector) >= threshold);
            entries.add(new CacheEntry(queryText, vector, response.withCacheHit(false)));
            writeCount.incrementAndGet();
        }
    }

    public CacheStats stats() {
        return new CacheStats(hitCount.get(), missCount.get(), writeCount.get(), savedCallCount.get(),
                savedTokenCount.get());
    }

    public int scopeSize(String tenantId, String logicalModel) {
        List<CacheEntry> entries = scopes.get(scopeKey(tenantId, logicalModel));
        if (entries == null) {
            return 0;
        }
        synchronized (entries) {
            return entries.size();
        }
    }

    /** 跨所有租户与逻辑模型 scope 的缓存条目总数（只读）。 */
    public int totalEntries() {
        int total = 0;
        for (List<CacheEntry> entries : scopes.values()) {
            synchronized (entries) {
                total += entries.size();
            }
        }
        return total;
    }

    public void clearScope(String tenantId, String logicalModel) {
        scopes.remove(scopeKey(tenantId, logicalModel));
    }

    public void clearAll() {
        scopes.clear();
    }

    private static String scopeKey(String tenantId, String logicalModel) {
        return (tenantId == null ? "" : tenantId) + "|" + (logicalModel == null ? "" : logicalModel);
    }

    /** 计算两个向量的余弦相似度；维度不一致或零向量返回 0。 */
    public static double cosine(double[] a, double[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) {
            return 0d;
        }
        double dot = 0d;
        double normA = 0d;
        double normB = 0d;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        if (normA == 0d || normB == 0d) {
            return 0d;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }
}
