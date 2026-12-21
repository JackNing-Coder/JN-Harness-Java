package com.jn.harness.knowledge.port;

import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphEdge;
import com.jn.harness.knowledge.model.GraphNode;
import com.jn.harness.knowledge.model.GraphPath;
import com.jn.harness.knowledge.model.GraphPathQuery;

import java.util.List;

/** 图谱存储端口（prod: Neo4j，local: 内存图）。 */
public interface GraphStorePort {

    void upsertNodes(List<GraphNode> nodes);

    void upsertEdges(List<GraphEdge> edges);

    /** 删除指定租户指定文档抽取出的节点与关系边。 */
    boolean deleteByDocument(String tenantId, String documentId);

    /** 按关键字与可选实体类型检索节点，受租户与密级限制。 */
    List<GraphNode> searchNodes(String tenantId, String keyword, String type,
                                Classification maxClassification, int limit);

    /** 查询满足起止实体与关系类型约束的关联路径。 */
    List<GraphPath> findPaths(GraphPathQuery query);
}
