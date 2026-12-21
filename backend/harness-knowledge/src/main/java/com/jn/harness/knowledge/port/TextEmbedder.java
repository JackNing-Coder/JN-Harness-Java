package com.jn.harness.knowledge.port;

/** 文本向量化端口：local 使用确定性哈希词袋嵌入，prod 可替换为真实嵌入模型。 */
public interface TextEmbedder {

    double[] embed(String text);

    default int dimensions() {
        return 256;
    }
}
