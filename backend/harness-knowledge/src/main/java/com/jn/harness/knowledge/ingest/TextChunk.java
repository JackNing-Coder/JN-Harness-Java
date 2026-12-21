package com.jn.harness.knowledge.ingest;

/** 文本切分片段：片段标识、原文片段与字符区间定位。 */
public record TextChunk(String chunkId, String text, String locator) {
}
