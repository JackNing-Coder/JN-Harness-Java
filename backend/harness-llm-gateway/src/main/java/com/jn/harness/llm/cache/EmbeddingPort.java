package com.jn.harness.llm.cache;

/** 文本嵌入端口：可将查询文本映射为向量用于语义相似度计算。 */
@FunctionalInterface
public interface EmbeddingPort {

    double[] embed(String text);
}
