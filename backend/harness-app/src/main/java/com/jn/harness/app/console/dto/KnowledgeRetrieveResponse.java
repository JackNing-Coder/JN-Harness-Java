package com.jn.harness.app.console.dto;

import java.util.List;

/** 统一检索响应：租户、查询、密级上限、证据列表与标识，以及按来源统计的命中条数。 */
public record KnowledgeRetrieveResponse(
        String tenantId,
        String query,
        String classification,
        int count,
        List<String> evidenceIds,
        List<KnowledgeEvidenceDto> evidence,
        KnowledgeSourcesDto sources) {

    public KnowledgeRetrieveResponse {
        evidenceIds = evidenceIds == null ? List.of() : List.copyOf(evidenceIds);
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
    }
}
