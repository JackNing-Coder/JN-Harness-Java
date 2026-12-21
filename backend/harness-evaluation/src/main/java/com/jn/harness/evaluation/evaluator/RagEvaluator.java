package com.jn.harness.evaluation.evaluator;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.evaluation.model.CaseMetricResult;
import com.jn.harness.evaluation.model.DatasetVersion;
import com.jn.harness.evaluation.model.EvalCase;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationMetricNames;
import com.jn.harness.evaluation.model.EvaluationOutcome;
import com.jn.harness.evaluation.model.RetrievedContext;
import com.jn.harness.evaluation.port.RagRetriever;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * RAG 检索层评测执行器：逐用例调用检索端口，计算期望证据召回准确率、上下文相关性，
 * 并输出每条用例的期望依据、实际召回结果、判定依据与失败原因。
 */
public class RagEvaluator implements LayerEvaluator {

    public static final int DEFAULT_TOP_K = 5;

    private final RagRetriever retriever;
    private final int topK;

    public RagEvaluator(RagRetriever retriever) {
        this(retriever, DEFAULT_TOP_K);
    }

    public RagEvaluator(RagRetriever retriever, int topK) {
        if (retriever == null) {
            throw new IllegalArgumentException("retriever 不能为空");
        }
        this.retriever = retriever;
        this.topK = topK <= 0 ? DEFAULT_TOP_K : topK;
    }

    @Override
    public EvaluationLayer layer() {
        return EvaluationLayer.RAG;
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
        List<CaseMetricResult> caseResults = new ArrayList<>();
        double recallSum = 0.0d;
        double relevanceSum = 0.0d;
        int passedCount = 0;
        for (EvalCase evalCase : cases) {
            if (evalCase.expectedEvidenceIds().isEmpty()) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "RAG 评测用例缺少期望依据",
                        Map.<String, Object>of("caseId", evalCase.caseId()));
            }
            List<RetrievedContext> contexts = retriever.retrieve(task.tenantId(), evalCase.input(), topK);
            if (contexts == null) {
                contexts = List.of();
            }
            List<String> actualIds = contexts.stream()
                    .map(RetrievedContext::contextId)
                    .filter(id -> id != null && !id.isBlank())
                    .distinct()
                    .toList();
            Set<String> expectedIds = evalCase.expectedEvidenceIds();
            List<String> matched = expectedIds.stream().filter(actualIds::contains).sorted().toList();
            List<String> missingEvidence = expectedIds.stream().filter(id -> !actualIds.contains(id)).sorted().toList();
            double recall = expectedIds.isEmpty() ? 1.0d : matched.size() / (double) expectedIds.size();

            String joinedSnippets = contexts.stream()
                    .map(RetrievedContext::snippet)
                    .reduce("", (a, b) -> a + " " + b)
                    .toLowerCase(Locale.ROOT);
            int totalKeywords = 0;
            int keywordHits = 0;
            List<String> missingKeywords = new ArrayList<>();
            for (String keyword : evalCase.expectedKeywords()) {
                if (keyword == null || keyword.isBlank()) {
                    continue;
                }
                totalKeywords++;
                if (joinedSnippets.contains(keyword.toLowerCase(Locale.ROOT))) {
                    keywordHits++;
                } else {
                    missingKeywords.add(keyword);
                }
            }
            double relevance = contexts.isEmpty()
                    ? 0.0d
                    : contexts.stream().mapToDouble(context -> clamp(context.score())).average().orElse(0.0d);
            boolean passed = recall + 1e-9d >= 1.0d && missingKeywords.isEmpty();

            List<String> reasons = new ArrayList<>();
            if (!missingEvidence.isEmpty()) {
                reasons.add("未召回期望证据: " + String.join(",", missingEvidence));
            }
            if (!missingKeywords.isEmpty()) {
                reasons.add("未命中期望关键词: " + String.join(",", missingKeywords));
            }
            String failureReason = reasons.isEmpty() ? null : String.join("；", reasons);
            String decisionBasis = String.format(Locale.ROOT,
                    "期望证据 %d 项，召回命中 %d 项（召回准确率 %.4f）；期望关键词 %d 项，命中 %d 项；上下文相关性平均 %.4f",
                    expectedIds.size(), matched.size(), recall, totalKeywords, keywordHits, relevance);

            Map<String, Object> expected = new LinkedHashMap<>();
            expected.put("evidenceIds", expectedIds.stream().sorted().toList());
            expected.put("keywords", evalCase.expectedKeywords());
            Map<String, Object> actual = new LinkedHashMap<>();
            actual.put("evidenceIds", actualIds);
            actual.put("snippets", contexts.stream().map(RetrievedContext::snippet).toList());
            actual.put("scores", contexts.stream().map(context -> clamp(context.score())).toList());
            actual.put("matchedEvidenceIds", matched);

            Map<String, Double> caseMetrics = new LinkedHashMap<>();
            caseMetrics.put(EvaluationMetricNames.CASE_RECALL_ACCURACY, recall);
            caseMetrics.put(EvaluationMetricNames.CASE_CONTEXT_RELEVANCE, relevance);
            caseMetrics.put(EvaluationMetricNames.CASE_PASS_RATE, passed ? 1.0d : 0.0d);

            caseResults.add(new CaseMetricResult(evalCase.caseId(), evalCase.input(), passed,
                    expected, actual, decisionBasis, null, null, List.of(), failureReason, caseMetrics));
            recallSum += recall;
            relevanceSum += relevance;
            if (passed) {
                passedCount++;
            }
        }
        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put(EvaluationMetricNames.CASE_PASS_RATE, passedCount / (double) cases.size());
        metrics.put(EvaluationMetricNames.RAG_RECALL_ACCURACY, recallSum / cases.size());
        metrics.put(EvaluationMetricNames.CONTEXT_RELEVANCE, relevanceSum / cases.size());
        return new EvaluationOutcome(metrics, caseResults);
    }

    public int topK() {
        return topK;
    }

    private static double clamp(double score) {
        if (Double.isNaN(score)) {
            return 0.0d;
        }
        return Math.max(0.0d, Math.min(1.0d, score));
    }
}
