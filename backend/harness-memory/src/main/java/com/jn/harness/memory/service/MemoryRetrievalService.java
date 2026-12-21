package com.jn.harness.memory.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.memory.local.HashedMemoryEmbedder;
import com.jn.harness.memory.local.MemoryTextTokenizer;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.model.MemorySearchHit;
import com.jn.harness.memory.model.MemorySearchRequest;
import com.jn.harness.memory.port.MemoryEmbedder;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 记忆混合检索服务：对候选记忆同时执行 BM25 关键词召回与 KNN 向量召回，
 * 以倒数排名融合（RRF）合并两路结果；候选集强制按租户精确隔离、层级/类型/业务域过滤、
 * ACTIVE 状态与密级上限可见性过滤，并在检索前剔除已过期记录。
 */
public class MemoryRetrievalService {

    public static final double BM25_K1 = 1.2d;
    public static final double BM25_B = 0.75d;
    public static final int RRF_K = 60;

    private final MemoryService memoryService;
    private final MemoryEmbedder embedder;

    public MemoryRetrievalService(MemoryService memoryService) {
        this(memoryService, new HashedMemoryEmbedder());
    }

    public MemoryRetrievalService(MemoryService memoryService, MemoryEmbedder embedder) {
        if (memoryService == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆检索服务缺少记忆服务");
        }
        if (embedder == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆检索服务缺少文本嵌入器");
        }
        this.memoryService = memoryService;
        this.embedder = embedder;
    }

    public MemoryService memoryService() {
        return memoryService;
    }

    public MemoryEmbedder embedder() {
        return embedder;
    }

    /**
     * 执行混合检索：先按租户、层、类型、业务域、密级上限与 ACTIVE 状态筛选候选，
     * 再计算 BM25 与 KNN 候选排名并按 RRF 融合，返回按 hybridScore 降序、memoryId 升序截断的结果。
     */
    public List<MemorySearchHit> search(MemorySearchRequest request) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆检索请求不能为空");
        }
        List<MemoryRecord> candidates = candidates(request);
        if (candidates.isEmpty()) {
            return List.of();
        }

        List<String> queryTokens = MemoryTextTokenizer.tokenize(request.query());
        Map<String, List<String>> documentTokens = new LinkedHashMap<>();
        for (MemoryRecord record : candidates) {
            documentTokens.put(record.memoryId(), MemoryTextTokenizer.tokenize(record.content()));
        }
        Map<String, Double> bm25Scores = bm25Scores(queryTokens, documentTokens);
        Map<String, Integer> bm25Ranks = ranks(candidates, bm25Scores);

        double[] queryVector = embedder.embed(request.query());
        Map<String, Double> knnScores = new LinkedHashMap<>();
        for (MemoryRecord record : candidates) {
            knnScores.put(record.memoryId(), cosine(queryVector, embedder.embed(record.content())));
        }
        Map<String, Integer> knnRanks = ranks(candidates, knnScores);

        List<MemorySearchHit> hits = new ArrayList<>();
        for (MemoryRecord record : candidates) {
            String memoryId = record.memoryId();
            Integer bm25Rank = bm25Ranks.get(memoryId);
            Integer knnRank = knnRanks.get(memoryId);
            if (bm25Rank == null && knnRank == null) {
                continue;
            }
            double rrf = (bm25Rank == null ? 0d : 1.0d / (RRF_K + bm25Rank))
                    + (knnRank == null ? 0d : 1.0d / (RRF_K + knnRank));
            hits.add(new MemorySearchHit(record, rrf,
                    bm25Scores.getOrDefault(memoryId, 0d), bm25Rank == null ? 0 : bm25Rank,
                    knnScores.getOrDefault(memoryId, 0d), knnRank == null ? 0 : knnRank));
        }
        hits.sort(Comparator.comparingDouble(MemorySearchHit::hybridScore).reversed()
                .thenComparing(hit -> hit.memory().memoryId()));
        if (hits.size() > request.topK()) {
            return List.copyOf(hits.subList(0, request.topK()));
        }
        return List.copyOf(hits);
    }

    private List<MemoryRecord> candidates(MemorySearchRequest request) {
        Instant now = memoryService.clock().instant();
        MemoryQuery query = MemoryQuery.builder()
                .tenantId(request.tenantId())
                .layer(request.layer())
                .type(request.type())
                .domain(request.domain())
                .maxClassification(request.maxClassification())
                .includeInactive(false)
                .build();
        List<MemoryRecord> candidates = new ArrayList<>();
        for (MemoryRecord record : memoryService.query(query)) {
            if (!request.tenantId().equals(record.tenantId())) {
                continue;
            }
            if (record.layer() != request.layer() || record.type().layer() != request.layer()) {
                continue;
            }
            if (!record.active() || record.expiredAt(now)) {
                continue;
            }
            if (!record.classification().visibleTo(request.maxClassification())) {
                continue;
            }
            candidates.add(record);
        }
        return candidates;
    }

    private static Map<String, Double> bm25Scores(List<String> queryTokens, Map<String, List<String>> documentTokens) {
        Map<String, Double> scores = new LinkedHashMap<>();
        int documentCount = documentTokens.size();
        double averageLength = documentTokens.values().stream()
                .mapToInt(List::size).average().orElse(0d);
        Map<String, Integer> documentFrequency = new HashMap<>();
        for (List<String> tokens : documentTokens.values()) {
            for (String token : new HashSet<>(tokens)) {
                documentFrequency.merge(token, 1, Integer::sum);
            }
        }
        for (Map.Entry<String, List<String>> entry : documentTokens.entrySet()) {
            List<String> tokens = entry.getValue();
            double score = 0d;
            if (!queryTokens.isEmpty() && !tokens.isEmpty() && averageLength > 0d) {
                Map<String, Integer> termFrequency = new HashMap<>();
                for (String token : tokens) {
                    termFrequency.merge(token, 1, Integer::sum);
                }
                for (String queryToken : new HashSet<>(queryTokens)) {
                    int tf = termFrequency.getOrDefault(queryToken, 0);
                    if (tf == 0) {
                        continue;
                    }
                    int df = documentFrequency.getOrDefault(queryToken, 0);
                    double idf = Math.log(1.0d + (documentCount - df + 0.5d) / (df + 0.5d));
                    double dl = tokens.size();
                    double denominator = tf + BM25_K1 * (1.0d - BM25_B + BM25_B * dl / averageLength);
                    score += idf * (tf * (BM25_K1 + 1.0d)) / denominator;
                }
            }
            scores.put(entry.getKey(), score);
        }
        return scores;
    }

    /** 仅对得分大于 0 的候选排名，返回 memoryId 到 1 起始名次的映射。 */
    private static Map<String, Integer> ranks(List<MemoryRecord> candidates, Map<String, Double> scores) {
        List<MemoryRecord> ranked = candidates.stream()
                .filter(record -> scores.getOrDefault(record.memoryId(), 0d) > 0d)
                .sorted(Comparator.comparingDouble((MemoryRecord record) -> scores.getOrDefault(record.memoryId(), 0d))
                        .reversed().thenComparing(MemoryRecord::memoryId))
                .toList();
        Map<String, Integer> result = new HashMap<>();
        for (int i = 0; i < ranked.size(); i++) {
            result.put(ranked.get(i).memoryId(), i + 1);
        }
        return result;
    }

    private static double cosine(double[] a, double[] b) {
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
        if (normA <= 0d || normB <= 0d) {
            return 0d;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }
}
