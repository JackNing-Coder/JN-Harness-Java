package com.jn.harness.knowledge.ingest;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphEdge;
import com.jn.harness.knowledge.model.GraphNode;
import com.jn.harness.knowledge.model.StoredDocument;
import com.jn.harness.knowledge.model.VectorRecord;
import com.jn.harness.knowledge.port.DocumentStorePort;
import com.jn.harness.knowledge.port.GraphStorePort;
import com.jn.harness.knowledge.port.TextEmbedder;
import com.jn.harness.knowledge.port.VectorStorePort;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 知识入库流水线：原文落对象存储 -> 切分 -> 向量化 -> 按需图谱抽取 -> 索引写入 -> 状态记录。
 * 采用“先完成全部下游计算，再清理旧索引并写入”的两阶段策略：任一步骤失败都会清理该文档的
 * 向量与图谱索引（不产生半成品），保留原文并可基于对象存储原文重试；写入记录标识确定且
 * 索引按记录标识幂等覆盖，重复入库/重试不会产生重复索引。
 */
public class DocumentIngestionPipeline {

    private final DocumentStorePort documentStore;
    private final VectorStorePort vectorStore;
    private final GraphStorePort graphStore;
    private final TextEmbedder embedder;
    private final GraphExtractor graphExtractor;
    private final TextChunker chunker;
    private final IngestionJobStore jobStore;
    private final Clock clock;

    public DocumentIngestionPipeline(DocumentStorePort documentStore, VectorStorePort vectorStore,
                                     GraphStorePort graphStore, TextEmbedder embedder) {
        this(documentStore, vectorStore, graphStore, embedder, new PatternGraphExtractor(),
                new TextChunker(), new InMemoryIngestionJobStore(), Clock.systemUTC());
    }

    public DocumentIngestionPipeline(DocumentStorePort documentStore, VectorStorePort vectorStore,
                                     GraphStorePort graphStore, TextEmbedder embedder,
                                     GraphExtractor graphExtractor, TextChunker chunker,
                                     IngestionJobStore jobStore, Clock clock) {
        if (documentStore == null || vectorStore == null || graphStore == null || embedder == null) {
            throw new IllegalArgumentException("入库流水线依赖端口不能为空");
        }
        this.documentStore = documentStore;
        this.vectorStore = vectorStore;
        this.graphStore = graphStore;
        this.embedder = embedder;
        this.graphExtractor = graphExtractor == null ? new PatternGraphExtractor() : graphExtractor;
        this.chunker = chunker == null ? new TextChunker() : chunker;
        this.jobStore = jobStore == null ? new InMemoryIngestionJobStore() : jobStore;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** 执行一次入库：成功后返回 COMPLETED 结果；下游失败时清理半成品、记录 FAILED 并抛出可重试异常。 */
    public synchronized IngestionResult ingest(DocumentIngestionRequest request) {
        validateRequest(request);
        String tenantId = request.tenantId().trim();
        String documentId = request.documentId() == null || request.documentId().isBlank()
                ? "doc-" + UUID.randomUUID().toString().substring(0, 8)
                : request.documentId().trim();
        String source = request.source().trim();
        String contentType = request.contentType() == null || request.contentType().isBlank()
                ? "text/plain;charset=UTF-8" : request.contentType().trim();
        Classification classification = request.classification();

        Instant now = clock.instant();
        Optional<IngestionJob> existing = jobStore.findByDocument(tenantId, documentId);
        String jobId = existing.map(IngestionJob::jobId).orElseGet(() -> "ing-" + UUID.randomUUID());
        int attempt = existing.map(job -> job.attempts() + 1).orElse(1);
        Instant createdAt = existing.map(IngestionJob::createdAt).orElse(now);
        String objectKey = objectKey(documentId, source);

        IngestionJob job = new IngestionJob(jobId, tenantId, documentId, source, contentType, classification,
                request.extractGraph(), objectKey, null, IngestionStatus.PENDING, null, attempt,
                0, 0, 0, 0, request.metadata(), createdAt, now);
        job = jobStore.save(job.withRunning(null, attempt, now));

        String location = null;
        try {
            StoredDocument stored = documentStore.put(tenantId, objectKey,
                    request.content().getBytes(StandardCharsets.UTF_8), contentType);
            location = stored.location();
            job = jobStore.save(job.withRunning(location, attempt, clock.instant()));

            List<TextChunk> chunks = chunker.split(request.content());
            List<VectorRecord> vectors = new ArrayList<>(chunks.size());
            for (TextChunk chunk : chunks) {
                double[] vector = embedder.embed(chunk.text());
                vectors.add(new VectorRecord(vectorId(tenantId, documentId, chunk.chunkId()), tenantId,
                        documentId, chunk.chunkId(), source, chunk.text(), chunk.locator(),
                        classification, vector, vectorMetadata(request.metadata(), documentId, source, chunk)));
            }
            ExtractedGraph graph = request.extractGraph()
                    ? graphExtractor.extract(tenantId, documentId, request.content(), classification)
                    : ExtractedGraph.empty();

            // 两阶段写入：下游全部成功后再替换旧索引，避免半成品或重复索引。
            vectorStore.deleteByDocument(tenantId, documentId);
            graphStore.deleteByDocument(tenantId, documentId);
            vectorStore.upsert(vectors);
            List<GraphNode> nodes = graph.nodes();
            List<GraphEdge> edges = graph.edges();
            if (!nodes.isEmpty()) {
                graphStore.upsertNodes(nodes);
            }
            if (!edges.isEmpty()) {
                graphStore.upsertEdges(edges);
            }

            job = jobStore.save(job.withCompleted(location, attempt, chunks.size(), vectors.size(),
                    nodes.size(), edges.size(), clock.instant()));
            return IngestionResult.from(job);
        } catch (RuntimeException ex) {
            cleanupPartialIndex(tenantId, documentId);
            String reason = failureReason(ex);
            jobStore.save(job.withFailed(location, attempt, reason, clock.instant()));
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("jobId", jobId);
            details.put("tenantId", tenantId);
            details.put("documentId", documentId);
            details.put("failureReason", reason);
            throw new HarnessException(ErrorCode.INGESTION_FAILED,
                    "知识入库失败: " + reason, details);
        }
    }

    /** 重试入库：从对象存储读取原文，复用原任务标识与元信息重新执行流水线。 */
    public synchronized IngestionResult retry(String tenantId, String documentId) {
        requireText(tenantId, "tenantId");
        requireText(documentId, "documentId");
        String normalizedTenant = tenantId.trim();
        String normalizedDocument = documentId.trim();
        IngestionJob job = jobStore.findByDocument(normalizedTenant, normalizedDocument)
                .orElseThrow(() -> new HarnessException(ErrorCode.NOT_FOUND,
                        "未找到入库任务: documentId=" + normalizedDocument,
                        Map.<String, Object>of("tenantId", normalizedTenant, "documentId", normalizedDocument)));
        Optional<byte[]> stored = documentStore.get(normalizedTenant, job.objectKey());
        if (stored.isEmpty() || stored.get().length == 0) {
            throw new HarnessException(ErrorCode.INGESTION_FAILED,
                    "重试失败：对象存储中缺少原文: " + job.objectKey(),
                    Map.<String, Object>of("jobId", job.jobId(), "tenantId", normalizedTenant,
                            "documentId", normalizedDocument, "failureReason", "原文缺失"));
        }
        String content = new String(stored.get(), StandardCharsets.UTF_8);
        DocumentIngestionRequest request = new DocumentIngestionRequest(normalizedTenant, normalizedDocument,
                job.source(), job.contentType(), job.classification(), content, job.metadata(),
                job.extractGraph());
        return ingest(request);
    }

    public Optional<IngestionJob> findJob(String tenantId, String jobId) {
        return jobStore.findForTenant(tenantId, jobId);
    }

    public Optional<IngestionJob> findByDocument(String tenantId, String documentId) {
        return jobStore.findByDocument(tenantId, documentId);
    }

    public List<IngestionJob> listJobs(String tenantId) {
        return jobStore.listByTenant(tenantId);
    }

    public IngestionJobStore jobStore() {
        return jobStore;
    }

    private void cleanupPartialIndex(String tenantId, String documentId) {
        try {
            vectorStore.deleteByDocument(tenantId, documentId);
        } catch (RuntimeException ignored) {
            // 清理失败不掩盖原始入库异常
        }
        try {
            graphStore.deleteByDocument(tenantId, documentId);
        } catch (RuntimeException ignored) {
            // 清理失败不掩盖原始入库异常
        }
    }

    private static void validateRequest(DocumentIngestionRequest request) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "入库请求不能为空");
        }
        requireText(request.tenantId(), "tenantId");
        requireText(request.source(), "source");
        requireText(request.content(), "content");
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "入库请求缺少必填字段: " + field,
                    Map.<String, Object>of("field", field));
        }
    }

    private static String failureReason(RuntimeException ex) {
        String message = ex.getMessage();
        return message == null || message.isBlank() ? ex.getClass().getSimpleName() : message;
    }

    private static String objectKey(String documentId, String source) {
        String safeDocument = sanitizeSegment(documentId, "document");
        String safeSource = sanitizeSegment(source, "content.txt");
        return "documents/" + safeDocument + "/" + safeSource;
    }

    private static String sanitizeSegment(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String safe = raw.trim().replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
        while (safe.contains("..")) {
            safe = safe.replace("..", "_");
        }
        while (safe.startsWith("/")) {
            safe = safe.substring(1);
        }
        if (safe.isBlank()) {
            return fallback;
        }
        return safe.length() > 80 ? safe.substring(0, 80) : safe;
    }

    private static String vectorId(String tenantId, String documentId, String chunkId) {
        return tenantId + ":" + documentId + ":" + chunkId;
    }

    private static Map<String, Object> vectorMetadata(Map<String, Object> base, String documentId,
                                                      String source, TextChunk chunk) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (base != null) {
            metadata.putAll(base);
        }
        metadata.put("documentId", documentId);
        metadata.put("chunkId", chunk.chunkId());
        metadata.put("source", source);
        return metadata;
    }
}
