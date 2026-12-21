package com.jn.harness.memory.local;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 记忆文本分词器：中文输出单字（u:）与相邻双字（b:），拉丁字母与数字连续片段小写为词（w:），
 * 嵌入器与 BM25 检索共用同一分词口径，保证语义与关键词两路召回的一致性。
 */
public final class MemoryTextTokenizer {

    private MemoryTextTokenizer() {
    }

    public static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return tokens;
        }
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
