package com.jn.harness.memory.model;

/**
 * 混合检索命中结果：包含命中的记忆记录、BM25 与 KNN 两路原始分数及排名（0 表示该路未命中），
 * 以及经 RRF 融合后的综合得分 hybridScore。
 */
public record MemorySearchHit(
        MemoryRecord memory,
        double hybridScore,
        double bm25Score,
        int bm25Rank,
        double knnScore,
        int knnRank) {

    public MemorySearchHit {
        if (memory == null) {
            throw new IllegalArgumentException("检索命中结果缺少记忆记录");
        }
    }
}
