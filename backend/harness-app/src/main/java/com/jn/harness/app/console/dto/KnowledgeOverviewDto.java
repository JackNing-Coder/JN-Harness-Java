package com.jn.harness.app.console.dto;

/**
 * 知识概览：文档数、向量数、图谱节点/关系数、入库统计与记忆摘要计数。
 * 文档数按对象存储中租户文档前缀去重统计，向量/分片/关系计数汇总自入库任务，
 * 图谱节点数取当前租户图谱中的可见节点总数。
 */
public record KnowledgeOverviewDto(
        String tenantId,
        int documentCount,
        int vectorCount,
        int graphNodeCount,
        int graphEdgeCount,
        int chunkCount,
        int ingestionJobCount,
        int completedJobCount,
        int failedJobCount,
        MemoryCountsDto memoryCounts) {
}
