package com.jn.harness.evaluation.model;

/** 影响评测回归的业务变更类型，按变更所属环节映射到对应评测层。 */
public enum ChangeType {
    RAG_CONFIG(EvaluationLayer.RAG),
    PROMPT(EvaluationLayer.AGENT),
    MODEL_ROUTE(EvaluationLayer.AGENT),
    TOOL_DEFINITION(EvaluationLayer.AGENT);

    private final EvaluationLayer layer;

    ChangeType(EvaluationLayer layer) {
        this.layer = layer;
    }

    public EvaluationLayer layer() {
        return layer;
    }
}
