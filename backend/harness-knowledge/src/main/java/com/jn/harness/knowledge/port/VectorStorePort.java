package com.jn.harness.knowledge.port;

import com.jn.harness.knowledge.model.VectorHit;
import com.jn.harness.knowledge.model.VectorRecord;
import com.jn.harness.knowledge.model.VectorSearchRequest;

import java.util.List;

/** 向量索引端口（prod: Milvus，local: 本地向量索引）。 */
public interface VectorStorePort {

    /** 按记录标识写入或覆盖（幂等，重复写入不产生重复索引）。 */
    void upsert(List<VectorRecord> records);

    /** 按租户、相似度与密级上限检索，结果按相似度降序返回。 */
    List<VectorHit> search(VectorSearchRequest request);

    /** 删除指定租户指定文档的全部片段索引，返回是否存在删除项。 */
    boolean deleteByDocument(String tenantId, String documentId);

    /** 查询指定租户指定文档当前的全部片段索引（按片段标识排序）。 */
    List<VectorRecord> findByDocument(String tenantId, String documentId);
}
