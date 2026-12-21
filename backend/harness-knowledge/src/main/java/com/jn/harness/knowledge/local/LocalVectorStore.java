package com.jn.harness.knowledge.local;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.model.VectorHit;
import com.jn.harness.knowledge.model.VectorRecord;
import com.jn.harness.knowledge.model.VectorSearchRequest;
import com.jn.harness.knowledge.port.VectorStorePort;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 本地向量索引：按记录标识幂等覆盖，检索时先按租户与密级过滤再计算余弦相似度。 */
public class LocalVectorStore implements VectorStorePort {

    private final Map<String, VectorRecord> records = new ConcurrentHashMap<>();

    @Override
    public void upsert(List<VectorRecord> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        for (VectorRecord record : batch) {
            if (record == null || record.id() == null || record.id().isBlank()) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "向量记录缺少标识",
                        Map.<String, Object>of("field", "id"));
            }
            if (record.tenantId() == null || record.tenantId().isBlank()) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "向量记录缺少租户标识",
                        Map.<String, Object>of("field", "tenantId"));
            }
            records.put(record.id(), record);
        }
    }

    @Override
    public List<VectorHit> search(VectorSearchRequest request) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "向量检索请求不能为空");
        }
        requireTenant(request.tenantId(), "向量检索");
        double[] query = request.queryVector();
        List<VectorHit> hits = new ArrayList<>();
        if (query.length == 0) {
            return List.of();
        }
        for (VectorRecord record : records.values()) {
            if (!request.tenantId().equals(record.tenantId())) {
                continue;
            }
            if (!record.classification().visibleTo(request.maxClassification())) {
                continue;
            }
            double[] vector = record.vector();
            if (vector.length != query.length) {
                continue;
            }
            double similarity = cosine(query, vector);
            if (similarity < request.minSimilarity()) {
                continue;
            }
            hits.add(new VectorHit(record, similarity));
        }
        hits.sort(Comparator.comparingDouble(VectorHit::similarity).reversed()
                .thenComparing(hit -> hit.record().id()));
        if (hits.size() > request.topK()) {
            return List.copyOf(hits.subList(0, request.topK()));
        }
        return List.copyOf(hits);
    }

    @Override
    public boolean deleteByDocument(String tenantId, String documentId) {
        if (tenantId == null || tenantId.isBlank() || documentId == null || documentId.isBlank()) {
            return false;
        }
        boolean removed = false;
        for (Map.Entry<String, VectorRecord> entry : records.entrySet()) {
            VectorRecord record = entry.getValue();
            if (tenantId.equals(record.tenantId()) && documentId.equals(record.documentId())) {
                if (records.remove(entry.getKey(), record)) {
                    removed = true;
                }
            }
        }
        return removed;
    }

    @Override
    public List<VectorRecord> findByDocument(String tenantId, String documentId) {
        if (tenantId == null || tenantId.isBlank() || documentId == null || documentId.isBlank()) {
            return List.of();
        }
        List<VectorRecord> result = new ArrayList<>();
        for (VectorRecord record : records.values()) {
            if (tenantId.equals(record.tenantId()) && documentId.equals(record.documentId())) {
                result.add(record);
            }
        }
        result.sort(Comparator.comparing((VectorRecord r) -> r.chunkId() == null ? "" : r.chunkId())
                .thenComparing(VectorRecord::id));
        return List.copyOf(result);
    }

    /** 当前索引中的记录总数，用于诊断与测试。 */
    public int size() {
        return records.size();
    }

    static double cosine(double[] a, double[] b) {
        double dot = 0d;
        double normA = 0d;
        double normB = 0d;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        if (normA <= 0d || normB <= 0d) {
            return 0d;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    private static void requireTenant(String tenantId, String action) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, action + "缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
    }
}
