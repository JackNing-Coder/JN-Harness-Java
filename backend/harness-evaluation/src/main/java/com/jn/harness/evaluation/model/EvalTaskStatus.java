package com.jn.harness.evaluation.model;

/** 评测任务状态：等待执行、执行中、已完成、执行失败。 */
public enum EvalTaskStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED;

    public boolean terminal() {
        return this == COMPLETED || this == FAILED;
    }
}
