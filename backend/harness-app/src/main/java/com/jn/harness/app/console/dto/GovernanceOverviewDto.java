package com.jn.harness.app.console.dto;

import java.util.List;

/** 治理概览：工具数量、策略版本与告警、待审批数、判定/凭据日志计数与八环名称。 */
public record GovernanceOverviewDto(
        long policyVersion,
        int policyAlertCount,
        int executableToolCount,
        int planOnlyToolCount,
        int toolCount,
        int approvalCount,
        int pendingApprovalCount,
        int decisionCount,
        int credentialCount,
        List<String> rings) {

    public GovernanceOverviewDto {
        rings = rings == null ? List.of() : List.copyOf(rings);
    }
}
