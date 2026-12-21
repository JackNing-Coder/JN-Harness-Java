package com.jn.harness.governance.model;

/** 由风险等级推导出的动作类别。 */
public enum ToolAction {
    READ,
    REVERSIBLE_WRITE,
    SENSITIVE_WRITE,
    PLAN_ONLY
}
