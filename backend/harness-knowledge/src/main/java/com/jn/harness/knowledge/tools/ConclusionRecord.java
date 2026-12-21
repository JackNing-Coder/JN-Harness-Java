package com.jn.harness.knowledge.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 结论记录：绑定执行标识、租户、Agent、证据标识列表与审核状态，用于证据追溯。 */
public record ConclusionRecord(
        String conclusionId,
        String executionId,
        String tenantId,
        String agentId,
        String content,
        List<String> evidenceIds,
        String approvalStatus,
        String traceId,
        Instant createdAt) {

    public static final String DEFAULT_APPROVAL_STATUS = "PENDING_REVIEW";

    public ConclusionRecord {
        requireText(conclusionId, "conclusionId", "结论缺少标识");
        requireText(executionId, "executionId", "结论缺少执行标识");
        requireText(tenantId, "tenantId", "结论缺少租户标识");
        requireText(agentId, "agentId", "结论缺少 Agent 标识");
        requireText(content, "content", "结论内容不能为空");
        List<String> cleaned = new ArrayList<>();
        if (evidenceIds != null) {
            for (String evidenceId : evidenceIds) {
                if (evidenceId != null && !evidenceId.isBlank()) {
                    cleaned.add(evidenceId.trim());
                }
            }
        }
        if (cleaned.isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "结论必须绑定证据标识列表",
                    Map.<String, Object>of("field", "evidenceIds"));
        }
        evidenceIds = List.copyOf(cleaned);
        approvalStatus = approvalStatus == null || approvalStatus.isBlank()
                ? DEFAULT_APPROVAL_STATUS : approvalStatus.trim();
        createdAt = createdAt == null ? Instant.now() : createdAt;
    }

    private static void requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, message,
                    Map.<String, Object>of("field", field));
        }
    }
}
