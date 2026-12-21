package com.jn.harness.evaluation.evaluator;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.evaluation.model.AgentExecutionRequest;
import com.jn.harness.evaluation.model.AgentExecutionResult;
import com.jn.harness.evaluation.model.CaseMetricResult;
import com.jn.harness.evaluation.model.DatasetVersion;
import com.jn.harness.evaluation.model.EvalCase;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationMetricNames;
import com.jn.harness.evaluation.model.EvaluationOutcome;
import com.jn.harness.evaluation.port.AgentExecutionPort;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Agent 端到端评测执行器：逐用例调用 Agent 执行端口，计算端到端任务完成率、工具调用正确性与结论质量，
 * 并记录输入、期望判定依据、实际执行轨迹标识与失败原因。
 */
public class AgentEvaluator implements LayerEvaluator {

    private final AgentExecutionPort executionPort;

    public AgentEvaluator(AgentExecutionPort executionPort) {
        if (executionPort == null) {
            throw new IllegalArgumentException("executionPort 不能为空");
        }
        this.executionPort = executionPort;
    }

    @Override
    public EvaluationLayer layer() {
        return EvaluationLayer.AGENT;
    }

    @Override
    public EvaluationOutcome evaluate(EvalTask task, DatasetVersion datasetVersion) {
        if (task == null || datasetVersion == null) {
            throw new IllegalArgumentException("评测任务与数据集版本不能为空");
        }
        List<EvalCase> cases = datasetVersion.enabledCases();
        if (cases.isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测数据集版本没有启用的用例",
                    Map.<String, Object>of("datasetId", datasetVersion.datasetId(),
                            "version", datasetVersion.version()));
        }
        String agentId = task.agentId();
        if (agentId == null || agentId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "Agent 评测任务缺少 Agent 标识",
                    Map.<String, Object>of("field", "agentId"));
        }
        List<CaseMetricResult> caseResults = new ArrayList<>();
        int completedCount = 0;
        int passedCount = 0;
        double toolAccuracySum = 0.0d;
        double conclusionQualitySum = 0.0d;
        for (EvalCase evalCase : cases) {
            String requestedExecutionId = "eval-" + task.taskId() + "-" + evalCase.caseId();
            String requestedTraceId = "trace-" + task.taskId();
            AgentExecutionResult result = executionPort.execute(new AgentExecutionRequest(
                    task.tenantId(), "evaluation-runner", agentId, evalCase.input(),
                    requestedExecutionId, requestedTraceId));
            if (result == null) {
                throw new HarnessException(ErrorCode.INTERNAL_ERROR, "Agent 评测执行端口未返回结果",
                        Map.<String, Object>of("caseId", evalCase.caseId()));
            }
            String executionId = result.executionId() == null ? requestedExecutionId : result.executionId();
            String traceId = result.traceId() == null ? requestedTraceId : result.traceId();
            List<String> toolsInvoked = result.toolsInvoked();

            Set<String> expectedTools = evalCase.expectedTools();
            List<String> matchedTools = expectedTools.stream().filter(toolsInvoked::contains).sorted().toList();
            List<String> missingTools = expectedTools.stream().filter(t -> !toolsInvoked.contains(t)).sorted().toList();
            double toolAccuracy = expectedTools.isEmpty()
                    ? 1.0d
                    : matchedTools.size() / (double) expectedTools.size();

            String conclusion = result.conclusion();
            String lowerConclusion = conclusion.toLowerCase(Locale.ROOT);
            int totalKeywords = 0;
            int keywordHits = 0;
            List<String> missingKeywords = new ArrayList<>();
            for (String keyword : evalCase.expectedKeywords()) {
                if (keyword == null || keyword.isBlank()) {
                    continue;
                }
                totalKeywords++;
                if (lowerConclusion.contains(keyword.toLowerCase(Locale.ROOT))) {
                    keywordHits++;
                } else {
                    missingKeywords.add(keyword);
                }
            }
            double conclusionQuality = totalKeywords == 0
                    ? (result.succeeded() ? 1.0d : 0.0d)
                    : keywordHits / (double) totalKeywords;
            boolean passed = result.succeeded() && toolAccuracy + 1e-9d >= 1.0d
                    && conclusionQuality + 1e-9d >= 1.0d;

            List<String> reasons = new ArrayList<>();
            if (!result.succeeded()) {
                StringBuilder detail = new StringBuilder("执行未成功");
                if (result.errorCode() != null) {
                    detail.append('[').append(result.errorCode()).append(']');
                }
                if (result.errorMessage() != null) {
                    detail.append(": ").append(result.errorMessage());
                }
                reasons.add(detail.toString());
            }
            if (!missingKeywords.isEmpty()) {
                reasons.add("结论未达期望判定依据，缺失关键词: " + String.join(",", missingKeywords));
            }
            if (!missingTools.isEmpty()) {
                reasons.add("未调用期望工具: " + String.join(",", missingTools));
            }
            String failureReason = reasons.isEmpty() ? null : String.join("；", reasons);
            String decisionBasis = String.format(Locale.ROOT,
                    "执行状态=%s；期望关键词 %d 项，命中 %d 项（结论质量 %.4f）；期望工具 %d 项，命中 %d 项（工具调用正确性 %.4f）",
                    result.succeeded() ? "COMPLETED" : "FAILED", totalKeywords, keywordHits, conclusionQuality,
                    expectedTools.size(), matchedTools.size(), toolAccuracy);

            Map<String, Object> expected = new LinkedHashMap<>();
            expected.put("keywords", evalCase.expectedKeywords());
            expected.put("tools", expectedTools.stream().sorted().toList());
            Map<String, Object> actual = new LinkedHashMap<>();
            actual.put("succeeded", result.succeeded());
            actual.put("conclusion", conclusion);
            actual.put("toolsInvoked", toolsInvoked);
            actual.put("executionId", executionId);
            actual.put("traceId", traceId);
            if (result.errorCode() != null) {
                actual.put("errorCode", result.errorCode());
            }
            if (result.errorMessage() != null) {
                actual.put("errorMessage", result.errorMessage());
            }
            Map<String, Double> caseMetrics = new LinkedHashMap<>();
            caseMetrics.put(EvaluationMetricNames.CASE_TASK_COMPLETED, result.succeeded() ? 1.0d : 0.0d);
            caseMetrics.put(EvaluationMetricNames.CASE_TOOL_CALL_ACCURACY, toolAccuracy);
            caseMetrics.put(EvaluationMetricNames.CASE_CONCLUSION_QUALITY, conclusionQuality);
            caseMetrics.put(EvaluationMetricNames.CASE_PASS_RATE, passed ? 1.0d : 0.0d);

            caseResults.add(new CaseMetricResult(evalCase.caseId(), evalCase.input(), passed,
                    expected, actual, decisionBasis, executionId, traceId, toolsInvoked, failureReason, caseMetrics));
            if (result.succeeded()) {
                completedCount++;
            }
            if (passed) {
                passedCount++;
            }
            toolAccuracySum += toolAccuracy;
            conclusionQualitySum += conclusionQuality;
        }
        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put(EvaluationMetricNames.CASE_PASS_RATE, passedCount / (double) cases.size());
        metrics.put(EvaluationMetricNames.AGENT_TASK_COMPLETION_RATE, completedCount / (double) cases.size());
        metrics.put(EvaluationMetricNames.TOOL_CALL_ACCURACY, toolAccuracySum / cases.size());
        metrics.put(EvaluationMetricNames.CONCLUSION_QUALITY, conclusionQualitySum / cases.size());
        return new EvaluationOutcome(metrics, caseResults);
    }
}
