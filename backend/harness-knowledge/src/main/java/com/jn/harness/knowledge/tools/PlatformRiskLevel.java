package com.jn.harness.knowledge.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Locale;
import java.util.Map;

/** 平台工具风险等级：L0 只读、L1 可逆写入、L2 难回滚需人工审批、L3 高危仅计划输出。 */
public enum PlatformRiskLevel {

    L0,
    L1,
    L2,
    L3;

    public boolean requiresApproval() {
        return this == L2;
    }

    public boolean executable() {
        return this != L3;
    }

    public static PlatformRiskLevel parse(Object value) {
        if (value == null || String.valueOf(value).isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "风险等级不能为空",
                    Map.<String, Object>of("field", "riskLevel"));
        }
        try {
            return PlatformRiskLevel.valueOf(String.valueOf(value).trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "未知的风险等级: " + value,
                    Map.<String, Object>of("field", "riskLevel"));
        }
    }
}
