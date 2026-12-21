package com.jn.harness.knowledge.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.knowledge.model.StoredDocument;
import com.jn.harness.knowledge.port.DocumentStorePort;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** 报告生成服务：将结论渲染为 Markdown 或 JSON 报告写入对象存储，返回报告标识与可访问位置。 */
public class ReportGenerationService {

    private final DocumentStorePort documentStore;
    private final Clock clock;

    public ReportGenerationService(DocumentStorePort documentStore) {
        this(documentStore, Clock.systemUTC());
    }

    public ReportGenerationService(DocumentStorePort documentStore, Clock clock) {
        if (documentStore == null) {
            throw new IllegalArgumentException("报告生成服务缺少对象存储端口");
        }
        this.documentStore = documentStore;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public ReportArtifact generate(String tenantId, String title, String content, String format,
                                   String executionId, List<String> evidenceIds) {
        String normalizedTenant = requireText(tenantId, "tenantId", "报告生成缺少租户标识");
        String normalizedTitle = requireText(title, "title", "报告生成缺少标题");
        String normalizedContent = requireText(content, "content", "报告生成缺少报告内容");
        String effectiveFormat = format == null || format.isBlank() ? "markdown" : format.trim().toLowerCase(Locale.ROOT);
        boolean json;
        if ("json".equals(effectiveFormat)) {
            json = true;
        } else if ("markdown".equals(effectiveFormat) || "md".equals(effectiveFormat)) {
            json = false;
        } else {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "不支持的报告格式: " + format,
                    Map.<String, Object>of("field", "format"));
        }
        String normalizedExecution = executionId == null || executionId.isBlank() ? null : executionId.trim();
        List<String> evidence = evidenceIds == null ? List.of() : evidenceIds.stream()
                .filter(id -> id != null && !id.isBlank())
                .map(String::trim)
                .toList();
        Instant now = clock.instant();
        String reportId = "report-" + UUID.randomUUID();
        String objectKey = "reports/" + reportId + (json ? ".json" : ".md");
        String contentType = json ? "application/json;charset=UTF-8" : "text/markdown;charset=UTF-8";
        String body = json
                ? JsonUtils.toJson(jsonPayload(normalizedTitle, normalizedContent, normalizedExecution, evidence, now))
                : markdown(normalizedTitle, normalizedContent, normalizedExecution, evidence);
        StoredDocument stored = documentStore.put(normalizedTenant, objectKey,
                body.getBytes(StandardCharsets.UTF_8), contentType);
        return new ReportArtifact(reportId, normalizedTitle, normalizedTenant, stored.key(), stored.location(),
                stored.contentType(), stored.sizeBytes(), normalizedExecution, now);
    }

    private static Map<String, Object> jsonPayload(String title, String content, String executionId,
                                                   List<String> evidenceIds, Instant generatedAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", title);
        payload.put("content", content);
        if (executionId != null) {
            payload.put("executionId", executionId);
        }
        payload.put("evidenceIds", evidenceIds);
        payload.put("generatedAt", generatedAt.toString());
        return payload;
    }

    private static String markdown(String title, String content, String executionId, List<String> evidenceIds) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(title).append("\n\n");
        if (executionId != null) {
            sb.append("- 执行标识: ").append(executionId).append("\n");
        }
        sb.append("\n").append(content).append("\n");
        if (!evidenceIds.isEmpty()) {
            sb.append("\n## 证据引用\n\n");
            for (String evidenceId : evidenceIds) {
                sb.append("- ").append(evidenceId).append("\n");
            }
        }
        return sb.toString();
    }

    private static String requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, message,
                    Map.<String, Object>of("field", field));
        }
        return value.trim();
    }
}
