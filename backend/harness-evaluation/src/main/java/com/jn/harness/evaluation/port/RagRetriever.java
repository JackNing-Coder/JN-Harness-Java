package com.jn.harness.evaluation.port;

import com.jn.harness.evaluation.model.RetrievedContext;

import java.util.List;

/** RAG 检索端口：评测执行器通过该端口对指定租户执行检索并获取上下文列表。 */
public interface RagRetriever {

    List<RetrievedContext> retrieve(String tenantId, String query, int topK);
}
