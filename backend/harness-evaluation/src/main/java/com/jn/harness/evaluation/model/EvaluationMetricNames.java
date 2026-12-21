package com.jn.harness.evaluation.model;

/** 评测指标名称常量：整体指标与逐用例指标使用统一命名，供报告、基线与趋势查询复用。 */
public final class EvaluationMetricNames {

    public static final String CASE_PASS_RATE = "case_pass_rate";

    public static final String RAG_RECALL_ACCURACY = "rag_recall_accuracy";
    public static final String CONTEXT_RELEVANCE = "context_relevance";

    public static final String AGENT_TASK_COMPLETION_RATE = "agent_task_completion_rate";
    public static final String TOOL_CALL_ACCURACY = "tool_call_accuracy";
    public static final String CONCLUSION_QUALITY = "conclusion_quality";

    public static final String CASE_RECALL_ACCURACY = "case_recall_accuracy";
    public static final String CASE_CONTEXT_RELEVANCE = "case_context_relevance";
    public static final String CASE_TASK_COMPLETED = "case_task_completed";
    public static final String CASE_TOOL_CALL_ACCURACY = "case_tool_call_accuracy";
    public static final String CASE_CONCLUSION_QUALITY = "case_conclusion_quality";

    private EvaluationMetricNames() {
    }
}
