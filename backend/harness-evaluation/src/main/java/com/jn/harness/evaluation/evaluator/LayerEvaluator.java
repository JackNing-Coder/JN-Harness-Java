package com.jn.harness.evaluation.evaluator;

import com.jn.harness.evaluation.model.DatasetVersion;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.EvaluationOutcome;

/** 单层评测执行器：按评测任务与固定数据集版本快照运行逐用例评测并汇总指标。 */
public interface LayerEvaluator {

    EvaluationLayer layer();

    EvaluationOutcome evaluate(EvalTask task, DatasetVersion datasetVersion);
}
