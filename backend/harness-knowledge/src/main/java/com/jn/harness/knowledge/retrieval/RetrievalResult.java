package com.jn.harness.knowledge.retrieval;

import com.jn.harness.knowledge.model.Classification;

import java.util.List;

/** 统一检索结果：聚合后的证据引用列表，并按向量、图谱、指标分源保留原始召回顺序。 */
public record RetrievalResult(
        String tenantId,
        String query,
        Classification classification,
        List<EvidenceReference> evidences,
        List<EvidenceReference> vectorEvidences,
        List<EvidenceReference> graphEvidences,
        List<EvidenceReference> metricEvidences) {

    public RetrievalResult {
        evidences = evidences == null ? List.of() : List.copyOf(evidences);
        vectorEvidences = vectorEvidences == null ? List.of() : List.copyOf(vectorEvidences);
        graphEvidences = graphEvidences == null ? List.of() : List.copyOf(graphEvidences);
        metricEvidences = metricEvidences == null ? List.of() : List.copyOf(metricEvidences);
    }

    public boolean hasEvidence() {
        return !evidences.isEmpty();
    }
}
