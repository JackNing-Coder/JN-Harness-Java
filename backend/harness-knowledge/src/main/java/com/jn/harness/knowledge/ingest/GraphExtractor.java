package com.jn.harness.knowledge.ingest;

import com.jn.harness.knowledge.model.Classification;

/** 图谱抽取端口：从文档原文中抽取必要实体与关系，local 默认按行结构化格式解析。 */
public interface GraphExtractor {

    ExtractedGraph extract(String tenantId, String documentId, String content, Classification classification);
}
