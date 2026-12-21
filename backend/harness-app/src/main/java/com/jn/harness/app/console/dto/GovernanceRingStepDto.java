package com.jn.harness.app.console.dto;

/** 八环判定归一化步骤：环名称与状态（PASSED/SHORT_CIRCUITED/NOT_EXECUTED）。 */
public record GovernanceRingStepDto(String ring, String status) {
}
