package com.jn.harness.knowledge.ingest;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 文档切分器：按固定字符窗口与重叠长度切分原文，并记录字符区间定位。 */
public class TextChunker {

    public static final int DEFAULT_CHUNK_SIZE = 200;
    public static final int DEFAULT_OVERLAP = 40;

    private final int chunkSize;
    private final int overlap;

    public TextChunker() {
        this(DEFAULT_CHUNK_SIZE, DEFAULT_OVERLAP);
    }

    public TextChunker(int chunkSize, int overlap) {
        if (chunkSize <= 0 || overlap < 0 || overlap >= chunkSize) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "切分配置非法: chunkSize=" + chunkSize
                    + ", overlap=" + overlap, Map.<String, Object>of("field", "chunkSize"));
        }
        this.chunkSize = chunkSize;
        this.overlap = overlap;
    }

    public List<TextChunk> split(String content) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        List<TextChunk> chunks = new ArrayList<>();
        int length = content.length();
        int start = 0;
        int index = 0;
        int step = chunkSize - overlap;
        while (start < length) {
            int end = Math.min(length, start + chunkSize);
            String text = content.substring(start, end);
            String chunkId = "chunk-" + index;
            String locator = "chars[" + start + "," + end + ")";
            chunks.add(new TextChunk(chunkId, text, locator));
            index++;
            if (end >= length) {
                break;
            }
            start += step;
        }
        return List.copyOf(chunks);
    }
}
