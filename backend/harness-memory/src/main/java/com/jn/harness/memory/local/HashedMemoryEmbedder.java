package com.jn.harness.memory.local;

import com.jn.harness.memory.port.MemoryEmbedder;

/**
 * 本地确定性记忆嵌入器：中文单字/双字与拉丁词哈希投影到固定维度并 L2 归一化，
 * 相同文本始终得到相同向量，用于无外部向量模型环境下的记忆检索兜底。
 */
public class HashedMemoryEmbedder implements MemoryEmbedder {

    public static final int DIMENSIONS = 256;

    @Override
    public double[] embed(String text) {
        double[] vector = new double[DIMENSIONS];
        if (text == null || text.isBlank()) {
            return vector;
        }
        for (String token : MemoryTextTokenizer.tokenize(text)) {
            int h = token.hashCode();
            int index = Math.floorMod(h, DIMENSIONS);
            double sign = ((h >>> 8) & 1) == 0 ? 1.0 : -1.0;
            vector[index] += sign;
        }
        double norm = 0d;
        for (double v : vector) {
            norm += v * v;
        }
        if (norm > 0d) {
            double inv = 1.0 / Math.sqrt(norm);
            for (int i = 0; i < vector.length; i++) {
                vector[i] *= inv;
            }
        }
        return vector;
    }

    @Override
    public int dimensions() {
        return DIMENSIONS;
    }
}
