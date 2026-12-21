package com.jn.harness.knowledge.query;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphNode;
import com.jn.harness.knowledge.model.GraphPath;
import com.jn.harness.knowledge.model.GraphPathQuery;
import com.jn.harness.knowledge.port.GraphStorePort;

import java.util.List;
import java.util.Map;

/** 图谱实体关系路径查询服务：按租户强制隔离，支持起止实体、关系类型、跳数与密级上限约束。 */
public class GraphQueryService {

    private final GraphStorePort graphStore;

    public GraphQueryService(GraphStorePort graphStore) {
        if (graphStore == null) {
            throw new IllegalArgumentException("图谱查询服务依赖端口不能为空");
        }
        this.graphStore = graphStore;
    }

    /** 按查询自带租户执行路径查询（租户缺失由存储端口拒绝）。 */
    public List<GraphPath> findPaths(GraphPathQuery query) {
        if (query == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "图谱路径查询不能为空",
                    Map.<String, Object>of("field", "query"));
        }
        return graphStore.findPaths(query);
    }

    /** 按显式租户执行路径查询：查询条件携带的租户必须与显式租户一致，否则按越权拒绝。 */
    public List<GraphPath> findPaths(String tenantId, GraphPathQuery query) {
        requireTenant(tenantId);
        if (query == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "图谱路径查询不能为空",
                    Map.<String, Object>of("field", "query"));
        }
        String normalizedTenant = tenantId.trim();
        if (query.tenantId() != null && !query.tenantId().isBlank()
                && !normalizedTenant.equals(query.tenantId().trim())) {
            throw new HarnessException(ErrorCode.FORBIDDEN, "跨租户图谱查询被拒绝",
                    Map.<String, Object>of("field", "tenantId", "tenantId", normalizedTenant,
                            "requestTenant", query.tenantId()));
        }
        GraphPathQuery safeQuery = new GraphPathQuery(normalizedTenant, query.fromType(),
                query.fromName(), query.toType(), query.toName(), query.relationType(),
                query.maxDepth(), query.maxClassification(), query.limit());
        return graphStore.findPaths(safeQuery);
    }

    /** 便捷路径查询：使用默认跳数、条数与密级上限（INTERNAL）。 */
    public List<GraphPath> findPaths(String tenantId, String fromType, String fromName,
                                     String toType, String toName) {
        requireTenant(tenantId);
        return findPaths(tenantId, GraphPathQuery.of(tenantId, fromType, fromName, toType, toName));
    }

    /** 按关键字与可选实体类型检索节点，结果受租户与密级上限限制。 */
    public List<GraphNode> searchNodes(String tenantId, String keyword, String type,
                                       Classification maxClassification, int limit) {
        requireTenant(tenantId);
        return graphStore.searchNodes(tenantId.trim(), keyword, type, maxClassification, limit);
    }

    private static void requireTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "图谱查询缺少租户标识",
                    Map.<String, Object>of("field", "tenantId"));
        }
    }
}
