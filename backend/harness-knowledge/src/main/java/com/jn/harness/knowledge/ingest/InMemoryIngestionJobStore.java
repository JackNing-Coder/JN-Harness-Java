package com.jn.harness.knowledge.ingest;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 入库任务状态的内存实现：按任务标识与“租户|文档”双索引保存状态。 */
public class InMemoryIngestionJobStore implements IngestionJobStore {

    private final Map<String, IngestionJob> jobs = new ConcurrentHashMap<>();
    private final Map<String, String> documentIndex = new ConcurrentHashMap<>();

    @Override
    public IngestionJob save(IngestionJob job) {
        if (job == null || job.jobId() == null || job.jobId().isBlank()) {
            throw new IllegalArgumentException("入库任务不能为空");
        }
        jobs.put(job.jobId(), job);
        documentIndex.put(documentKey(job.tenantId(), job.documentId()), job.jobId());
        return job;
    }

    @Override
    public Optional<IngestionJob> find(String jobId) {
        return jobId == null ? Optional.empty() : Optional.ofNullable(jobs.get(jobId));
    }

    @Override
    public Optional<IngestionJob> findForTenant(String tenantId, String jobId) {
        if (tenantId == null || jobId == null) {
            return Optional.empty();
        }
        IngestionJob job = jobs.get(jobId);
        return job != null && tenantId.equals(job.tenantId()) ? Optional.of(job) : Optional.empty();
    }

    @Override
    public Optional<IngestionJob> findByDocument(String tenantId, String documentId) {
        if (tenantId == null || documentId == null) {
            return Optional.empty();
        }
        String jobId = documentIndex.get(documentKey(tenantId, documentId));
        return jobId == null ? Optional.empty() : Optional.ofNullable(jobs.get(jobId));
    }

    @Override
    public List<IngestionJob> listByTenant(String tenantId) {
        List<IngestionJob> result = new ArrayList<>();
        if (tenantId == null) {
            return List.of();
        }
        for (IngestionJob job : jobs.values()) {
            if (tenantId.equals(job.tenantId())) {
                result.add(job);
            }
        }
        result.sort(Comparator.comparing(IngestionJob::createdAt).thenComparing(IngestionJob::jobId));
        return List.copyOf(result);
    }

    private static String documentKey(String tenantId, String documentId) {
        return tenantId + "|" + documentId;
    }
}
