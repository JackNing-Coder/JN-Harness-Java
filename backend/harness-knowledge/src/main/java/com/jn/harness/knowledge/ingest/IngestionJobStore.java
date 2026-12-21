package com.jn.harness.knowledge.ingest;

import java.util.List;
import java.util.Optional;

/** 入库任务状态存储端口：按任务标识、租户与文档标识记录处理状态与失败原因。 */
public interface IngestionJobStore {

    IngestionJob save(IngestionJob job);

    Optional<IngestionJob> find(String jobId);

    Optional<IngestionJob> findForTenant(String tenantId, String jobId);

    Optional<IngestionJob> findByDocument(String tenantId, String documentId);

    List<IngestionJob> listByTenant(String tenantId);
}
