package com.jn.harness.knowledge.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 向量索引记录：保留来源文档、原始片段、定位信息与密级，供检索结果引用。 */
public record VectorRecord(
        String id,
        String tenantId,
        String documentId,
        String chunkId,
        String source,
        String snippet,
        String locator,
        Classification classification,
        double[] vector,
        Map<String, Object> metadata) {

    public VectorRecord {
        vector = vector == null ? new double[0] : vector.clone();
        classification = classification == null ? Classification.INTERNAL : classification;
        metadata = immutable(metadata);
    }

    @Override
    public double[] vector() {
        return vector.clone();
    }

    private static Map<String, Object> immutable(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((k, v) -> {
            if (k != null && v != null) {
                copy.put(k, v);
            }
        });
        return Collections.unmodifiableMap(copy);
    }
}
