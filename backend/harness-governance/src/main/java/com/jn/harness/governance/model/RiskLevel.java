package com.jn.harness.governance.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

/** 工具风险等级：L0 只读、L1 可逆写入、L2 难回滚、L3 高危（仅计划输出）。 */
public enum RiskLevel {
    L0(0),
    L1(1),
    L2(2),
    L3(3);

    private final int weight;

    RiskLevel(int weight) {
        this.weight = weight;
    }

    public int weight() {
        return weight;
    }

    /** 动作由风险等级推导，禁止模型声明。 */
    public ToolAction derivedAction() {
        return switch (this) {
            case L0 -> ToolAction.READ;
            case L1 -> ToolAction.REVERSIBLE_WRITE;
            case L2 -> ToolAction.SENSITIVE_WRITE;
            case L3 -> ToolAction.PLAN_ONLY;
        };
    }

    public boolean requiresApproval() {
        return this == L2;
    }

    public boolean executable() {
        return this != L3;
    }

    public static RiskLevel parse(String text) {
        if (text == null || text.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "风险等级不能为空");
        }
        try {
            return RiskLevel.valueOf(text.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "未知的风险等级: " + text);
        }
    }
}
