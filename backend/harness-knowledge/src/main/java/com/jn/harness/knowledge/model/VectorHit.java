package com.jn.harness.knowledge.model;

/** 向量检索命中：记录与查询向量的余弦相似度。 */
public record VectorHit(VectorRecord record, double similarity) {
}
