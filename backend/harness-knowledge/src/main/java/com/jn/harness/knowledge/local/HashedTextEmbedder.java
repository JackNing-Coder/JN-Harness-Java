package com.jn.harness.knowledge.local;

import com.jn.harness.knowledge.port.TextEmbedder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 本地确定性文本嵌入：中文单字/双字与拉丁词哈希投影到固定维度并 L2 归一化。 */
public class HashedTextEmbedder implements TextEmbedder {

    public static final int DIMENSIONS = 256;

    @Override
    public double[] embed(String text) {
        double[] vector = new double[DIMENSIONS];
        if (text == null || text.isBlank()) {
            return vector;
        }
        for (String token : tokenize(text)) {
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

    static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        char previousCjk = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isCjk(c)) {
                flushWord(word, tokens);
                tokens.add("u:" + c);
                if (previousCjk != 0) {
                    tokens.add("b:" + previousCjk + c);
                }
                previousCjk = c;
            } else if (Character.isLetterOrDigit(c)) {
                previousCjk = 0;
                word.append(Character.toLowerCase(c));
            } else {
                previousCjk = 0;
                flushWord(word, tokens);
            }
        }
        flushWord(word, tokens);
        return tokens;
    }

    private static void flushWord(StringBuilder word, List<String> tokens) {
        if (word.length() > 0) {
            tokens.add("w:" + word.toString().toLowerCase(Locale.ROOT));
            word.setLength(0);
        }
    }

    private static boolean isCjk(char c) {
        return Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN;
    }
}
