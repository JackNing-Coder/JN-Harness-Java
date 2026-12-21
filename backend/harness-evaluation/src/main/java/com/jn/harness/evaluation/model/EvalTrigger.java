package com.jn.harness.evaluation.model;

/** 评测任务触发来源：手动触发、变更回归触发、历史任务重跑。 */
public enum EvalTrigger {
    MANUAL,
    CHANGE_REGRESSION,
    RERUN
}
