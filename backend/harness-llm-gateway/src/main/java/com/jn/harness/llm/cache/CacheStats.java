package com.jn.harness.llm.cache;

/** 语义缓存运行统计：命中/未命中/写入次数与节省的上游调用数与 token 数。 */
public record CacheStats(long hits, long misses, long writes, long savedCalls, long savedTokens) {
}
