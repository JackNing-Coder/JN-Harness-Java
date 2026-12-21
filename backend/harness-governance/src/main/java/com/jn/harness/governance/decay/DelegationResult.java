package com.jn.harness.governance.decay;

import com.jn.harness.governance.model.Subject;

import java.util.List;

/** 委派衰减结果：子 Agent 主体、被收窄的工具/权限、预算是否被限制以及越权告警。 */
public record DelegationResult(
        Subject child,
        List<String> strippedTools,
        List<String> strippedPermissions,
        boolean budgetClamped,
        List<String> warnings) {

    public DelegationResult {
        strippedTools = strippedTools == null ? List.of() : List.copyOf(strippedTools);
        strippedPermissions = strippedPermissions == null ? List.of() : List.copyOf(strippedPermissions);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }
}
