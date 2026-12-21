package com.jn.harness.app.console.dto;

import com.jn.harness.llm.cache.CacheStats;

/** 语义缓存统计：命中/未命中/写入次数、命中率、当前条目总数与相似度阈值。 */
public record LlmCacheStatsDto(
        long hits,
        long misses,
        long writes,
        long savedCalls,
        long savedTokens,
        double hitRate,
        int totalEntries,
        double threshold) {

    public static LlmCacheStatsDto from(CacheStats stats, int totalEntries, double threshold) {
        CacheStats safe = stats == null ? new CacheStats(0L, 0L, 0L, 0L, 0L) : stats;
        long lookups = safe.hits() + safe.misses();
        double hitRate = lookups <= 0L ? 0.0d : round6((double) safe.hits() / lookups);
        return new LlmCacheStatsDto(safe.hits(), safe.misses(), safe.writes(), safe.savedCalls(),
                safe.savedTokens(), hitRate, totalEntries, threshold);
    }

    private static double round6(double value) {
        return Math.round(value * 1_000_000d) / 1_000_000d;
    }
}
