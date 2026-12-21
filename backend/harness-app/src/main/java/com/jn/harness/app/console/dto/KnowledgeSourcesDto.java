package com.jn.harness.app.console.dto;

/** 统一检索各来源命中的证据条数：vector 为向量、graph 为图谱、metric 为指标。 */
public record KnowledgeSourcesDto(int vector, int graph, int metric) {
}
