package com.jn.harness.knowledge.model;

/** 图谱路径查询：按起止实体类型/名称、关系类型、最大跳数与密级上限检索关联路径。 */
public record GraphPathQuery(
        String tenantId,
        String fromType,
        String fromName,
        String toType,
        String toName,
        String relationType,
        int maxDepth,
        Classification maxClassification,
        int limit) {

    public static final int DEFAULT_MAX_DEPTH = 3;
    public static final int DEFAULT_LIMIT = 10;

    public GraphPathQuery {
        maxDepth = maxDepth <= 0 ? DEFAULT_MAX_DEPTH : maxDepth;
        maxClassification = maxClassification == null ? Classification.INTERNAL : maxClassification;
        limit = limit <= 0 ? DEFAULT_LIMIT : limit;
    }

    public static GraphPathQuery of(String tenantId, String fromType, String fromName,
                                    String toType, String toName) {
        return new GraphPathQuery(tenantId, fromType, fromName, toType, toName, null,
                DEFAULT_MAX_DEPTH, Classification.INTERNAL, DEFAULT_LIMIT);
    }

    public GraphPathQuery withRelationType(String relationType) {
        return new GraphPathQuery(tenantId, fromType, fromName, toType, toName, relationType,
                maxDepth, maxClassification, limit);
    }

    public GraphPathQuery withMaxDepth(int maxDepth) {
        return new GraphPathQuery(tenantId, fromType, fromName, toType, toName, relationType,
                maxDepth, maxClassification, limit);
    }

    public GraphPathQuery withMaxClassification(Classification maxClassification) {
        return new GraphPathQuery(tenantId, fromType, fromName, toType, toName, relationType,
                maxDepth, maxClassification, limit);
    }

    public GraphPathQuery withLimit(int limit) {
        return new GraphPathQuery(tenantId, fromType, fromName, toType, toName, relationType,
                maxDepth, maxClassification, limit);
    }
}
