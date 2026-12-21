package com.jn.harness.knowledge.tools;

import java.time.Instant;

/** 报告产物：包含报告标识、标题、对象键、可访问位置、内容类型与大小。 */
public record ReportArtifact(
        String reportId,
        String title,
        String tenantId,
        String objectKey,
        String location,
        String contentType,
        long sizeBytes,
        String executionId,
        Instant createdAt) {
}
