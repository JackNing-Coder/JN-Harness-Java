package com.jn.harness.memory.port;

/**
 * 记忆文本嵌入端口：将查询词或记忆内容映射为定长向量，用于 KNN 语义召回。
 * prod 可适配真实向量模型，local 使用确定性哈希嵌入实现零依赖兜底。
 */
public interface MemoryEmbedder {

    /** 将文本编码为向量；空文本返回全零向量。 */
    double[] embed(String text);

    /** 向量维度。 */
    int dimensions();
}
