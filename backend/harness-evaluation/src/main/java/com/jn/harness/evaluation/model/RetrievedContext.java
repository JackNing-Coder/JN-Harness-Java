package com.jn.harness.evaluation.model;

/** 检索层召回的上下文片段：RAG 评测用于计算召回命中与上下文相关性。 */
public record RetrievedContext(String contextId, String source, String snippet, double score) {

    public RetrievedContext {
        contextId = contextId == null ? "" : contextId;
        source = source == null ? "" : source;
        snippet = snippet == null ? "" : snippet;
    }
}
