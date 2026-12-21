package com.jn.harness.knowledge;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.knowledge.ingest.DocumentIngestionPipeline;
import com.jn.harness.knowledge.ingest.DocumentIngestionRequest;
import com.jn.harness.knowledge.ingest.IngestionJob;
import com.jn.harness.knowledge.ingest.IngestionResult;
import com.jn.harness.knowledge.ingest.IngestionStatus;
import com.jn.harness.knowledge.ingest.InMemoryIngestionJobStore;
import com.jn.harness.knowledge.ingest.PatternGraphExtractor;
import com.jn.harness.knowledge.ingest.TextChunker;
import com.jn.harness.knowledge.local.HashedTextEmbedder;
import com.jn.harness.knowledge.local.LocalDocumentStore;
import com.jn.harness.knowledge.local.LocalGraphStore;
import com.jn.harness.knowledge.local.LocalVectorStore;
import com.jn.harness.knowledge.model.Classification;
import com.jn.harness.knowledge.model.GraphPath;
import com.jn.harness.knowledge.model.GraphPathQuery;
import com.jn.harness.knowledge.model.VectorHit;
import com.jn.harness.knowledge.model.VectorRecord;
import com.jn.harness.knowledge.model.VectorSearchRequest;
import com.jn.harness.knowledge.port.TextEmbedder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 知识入库流水线测试：入库完成状态、下游失败可重试、无半成品残留与重复索引。 */
class DocumentIngestionPipelineTest {

    private static final String GRAPH_LINES =
            "测评项:登录认证 | 依据 | 政策条款:安全基线\n"
                    + "业务对象:统一登录 | 遵循 | 政策条款:安全基线\n";

    @Test
    void ingestionCompleted_recordsStatusStoresRawDocumentAndIndexes(@TempDir Path baseDir) {
        LocalDocumentStore documentStore = new LocalDocumentStore(baseDir);
        LocalVectorStore vectorStore = new LocalVectorStore();
        LocalGraphStore graphStore = new LocalGraphStore();
        HashedTextEmbedder embedder = new HashedTextEmbedder();
        Clock clock = Clock.fixed(Instant.parse("2026-03-01T00:00:00Z"), ZoneOffset.UTC);
        DocumentIngestionPipeline pipeline = new DocumentIngestionPipeline(documentStore, vectorStore,
                graphStore, embedder, new PatternGraphExtractor(), new TextChunker(120, 20),
                new InMemoryIngestionJobStore(), clock);

        String content = GRAPH_LINES
                + "安全基线要求所有登录认证启用多因素校验，并对敏感操作进行审计。".repeat(4) + "\n";
        DocumentIngestionRequest request = DocumentIngestionRequest.of("tenant-a", "security-policy.md", content)
                .withDocumentId("doc-policy")
                .withContentType("text/markdown")
                .withClassification(Classification.INTERNAL)
                .withMetadata(Map.of("author", "sec-team"))
                .withExtractGraph(true);

        IngestionResult result = pipeline.ingest(request);

        assertThat(result.status()).isEqualTo(IngestionStatus.COMPLETED);
        assertThat(result.failureReason()).isNull();
        assertThat(result.tenantId()).isEqualTo("tenant-a");
        assertThat(result.documentId()).isEqualTo("doc-policy");
        assertThat(result.searchableId()).isEqualTo("doc-policy");
        assertThat(result.attempts()).isEqualTo(1);
        assertThat(result.chunkCount()).isGreaterThanOrEqualTo(2);
        assertThat(result.vectorCount()).isEqualTo(result.chunkCount());
        assertThat(result.graphNodeCount()).isEqualTo(3);
        assertThat(result.graphEdgeCount()).isEqualTo(2);
        assertThat(result.jobId()).startsWith("ing-");
        assertThat(result.objectKey()).isEqualTo("documents/doc-policy/security-policy.md");
        assertThat(result.objectLocation()).startsWith("harness-knowledge/tenant-a/");

        // 原文已保存到对象存储
        byte[] raw = documentStore.get("tenant-a", result.objectKey()).orElseThrow();
        assertThat(new String(raw, StandardCharsets.UTF_8)).isEqualTo(content);

        // 切分片段已向量化并保留来源、片段、定位与密级
        List<VectorRecord> vectors = vectorStore.findByDocument("tenant-a", "doc-policy");
        assertThat(vectors).hasSize(result.chunkCount());
        assertThat(vectors.get(0).chunkId()).isEqualTo("chunk-0");
        assertThat(vectors.get(0).id()).isEqualTo("tenant-a:doc-policy:chunk-0");
        assertThat(vectors.get(0).source()).isEqualTo("security-policy.md");
        assertThat(vectors.get(0).locator()).startsWith("chars[0,");
        assertThat(vectors.get(0).classification()).isEqualTo(Classification.INTERNAL);
        assertThat(vectors.get(0).metadata())
                .containsEntry("documentId", "doc-policy")
                .containsEntry("author", "sec-team")
                .containsEntry("source", "security-policy.md");
        assertThat(vectors).allSatisfy(record -> {
            assertThat(record.tenantId()).isEqualTo("tenant-a");
            assertThat(record.snippet()).isNotBlank();
            assertThat(record.vector()).hasSize(HashedTextEmbedder.DIMENSIONS);
        });

        List<VectorHit> hits = vectorStore.search(new VectorSearchRequest("tenant-a",
                embedder.embed("登录认证 安全基线"), 3, 0.0d, Classification.INTERNAL));
        assertThat(hits).isNotEmpty();
        assertThat(hits).anyMatch(hit -> hit.record().documentId().equals("doc-policy"));

        // 图谱节点与关系已抽取并可按路径查询
        List<GraphPath> paths = graphStore.findPaths(GraphPathQuery
                .of("tenant-a", "测评项", "登录认证", "政策条款", "安全基线")
                .withMaxClassification(Classification.INTERNAL)
                .withLimit(5));
        assertThat(paths).hasSize(1);
        assertThat(paths.get(0).confidence()).isCloseTo(1.0d, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(paths.get(0).edges()).hasSize(1);
        assertThat(paths.get(0).edges().get(0).type()).isEqualTo("依据");
        assertThat(paths.get(0).describe()).contains("登录认证");
        assertThat(graphStore.searchNodes("tenant-a", "登录", null, Classification.INTERNAL, 10)).hasSize(2);

        // 任务状态可查询
        IngestionJob job = pipeline.findJob("tenant-a", result.jobId()).orElseThrow();
        assertThat(job.status()).isEqualTo(IngestionStatus.COMPLETED);
        assertThat(job.chunkCount()).isEqualTo(result.chunkCount());
        assertThat(job.createdAt()).isEqualTo(Instant.parse("2026-03-01T00:00:00Z"));
        assertThat(pipeline.findByDocument("tenant-a", "doc-policy")).isPresent();
        assertThat(pipeline.findByDocument("tenant-b", "doc-policy")).isEmpty();
        assertThat(pipeline.listJobs("tenant-a")).hasSize(1);
    }

    @Test
    void downstreamFailure_isRetryableWithoutPartialOrDuplicateIndexes(@TempDir Path baseDir) {
        LocalDocumentStore documentStore = new LocalDocumentStore(baseDir);
        LocalVectorStore vectorStore = new LocalVectorStore();
        LocalGraphStore graphStore = new LocalGraphStore();
        FlakyEmbedder embedder = new FlakyEmbedder();
        embedder.failAtCall(2);
        DocumentIngestionPipeline pipeline = new DocumentIngestionPipeline(documentStore, vectorStore,
                graphStore, embedder, new PatternGraphExtractor(), new TextChunker(80, 10),
                new InMemoryIngestionJobStore(), Clock.systemUTC());

        String content = GRAPH_LINES + "登录认证需要多因子校验以保障账号安全。".repeat(3);
        DocumentIngestionRequest request = DocumentIngestionRequest.of("tenant-a", "faq.md", content)
                .withDocumentId("doc-flaky")
                .withExtractGraph(true);

        assertThatThrownBy(() -> pipeline.ingest(request))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.INGESTION_FAILED);
                    assertThat(ex.details())
                            .containsEntry("tenantId", "tenant-a")
                            .containsEntry("documentId", "doc-flaky")
                            .containsEntry("failureReason", "embedding service unavailable")
                            .containsKey("jobId");
                });

        // 失败后无半成品索引残留，任务记录 FAILED 且保留原文
        assertThat(vectorStore.findByDocument("tenant-a", "doc-flaky")).isEmpty();
        assertThat(vectorStore.size()).isZero();
        assertThat(graphStore.searchNodes("tenant-a", "登录", null, Classification.INTERNAL, 10)).isEmpty();
        assertThat(graphStore.findPaths(GraphPathQuery
                .of("tenant-a", "测评项", "登录认证", "政策条款", "安全基线"))).isEmpty();

        IngestionJob failedJob = pipeline.findByDocument("tenant-a", "doc-flaky").orElseThrow();
        assertThat(failedJob.status()).isEqualTo(IngestionStatus.FAILED);
        assertThat(failedJob.failureReason()).isEqualTo("embedding service unavailable");
        assertThat(failedJob.attempts()).isEqualTo(1);
        assertThat(failedJob.vectorCount()).isZero();
        assertThat(failedJob.graphNodeCount()).isZero();
        assertThat(failedJob.graphEdgeCount()).isZero();
        assertThat(failedJob.objectKey()).isEqualTo("documents/doc-flaky/faq.md");
        byte[] retained = documentStore.get("tenant-a", failedJob.objectKey()).orElseThrow();
        assertThat(new String(retained, StandardCharsets.UTF_8)).isEqualTo(content);
        assertThat(pipeline.listJobs("tenant-a")).hasSize(1);

        // 下游恢复后重试成功：复用任务标识、次数递增、索引精确无重复
        embedder.disableFailure();
        IngestionResult retried = pipeline.retry("tenant-a", "doc-flaky");
        assertThat(retried.status()).isEqualTo(IngestionStatus.COMPLETED);
        assertThat(retried.jobId()).isEqualTo(failedJob.jobId());
        assertThat(retried.attempts()).isEqualTo(2);
        assertThat(retried.chunkCount()).isGreaterThanOrEqualTo(2);
        assertThat(retried.vectorCount()).isEqualTo(retried.chunkCount());
        assertThat(retried.graphNodeCount()).isEqualTo(3);
        assertThat(retried.graphEdgeCount()).isEqualTo(2);
        assertThat(retried.searchableId()).isEqualTo("doc-flaky");

        assertThat(vectorStore.findByDocument("tenant-a", "doc-flaky")).hasSize(retried.chunkCount());
        assertThat(vectorStore.size()).isEqualTo(retried.chunkCount());
        assertThat(graphStore.findPaths(GraphPathQuery
                .of("tenant-a", "测评项", "登录认证", "政策条款", "安全基线"))).hasSize(1);
        assertThat(graphStore.searchNodes("tenant-a", "登录", null, Classification.INTERNAL, 10)).hasSize(2);

        // 再次重试仍不产生重复索引
        IngestionResult retriedAgain = pipeline.retry("tenant-a", "doc-flaky");
        assertThat(retriedAgain.status()).isEqualTo(IngestionStatus.COMPLETED);
        assertThat(retriedAgain.jobId()).isEqualTo(failedJob.jobId());
        assertThat(retriedAgain.attempts()).isEqualTo(3);
        assertThat(vectorStore.findByDocument("tenant-a", "doc-flaky")).hasSize(retriedAgain.vectorCount());
        assertThat(vectorStore.size()).isEqualTo(retriedAgain.vectorCount());
        assertThat(graphStore.findPaths(GraphPathQuery
                .of("tenant-a", "测评项", "登录认证", "政策条款", "安全基线"))).hasSize(1);
        assertThat(graphStore.searchNodes("tenant-a", "登录", null, Classification.INTERNAL, 10)).hasSize(2);
    }

    @Test
    void invalidRequestsAndUnknownRetry_areRejectedWithoutSideEffects(@TempDir Path baseDir) {
        LocalDocumentStore documentStore = new LocalDocumentStore(baseDir);
        LocalVectorStore vectorStore = new LocalVectorStore();
        LocalGraphStore graphStore = new LocalGraphStore();
        DocumentIngestionPipeline pipeline = new DocumentIngestionPipeline(documentStore, vectorStore,
                graphStore, new HashedTextEmbedder(), new PatternGraphExtractor(), new TextChunker(120, 20),
                new InMemoryIngestionJobStore(), Clock.systemUTC());

        assertThatThrownBy(() -> pipeline.ingest(null))
                .isInstanceOfSatisfying(HarnessException.class, ex ->
                        assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR));
        assertThatThrownBy(() -> pipeline.ingest(DocumentIngestionRequest.of(" ", "s.md", "内容")))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains("tenantId");
                });
        assertThatThrownBy(() -> pipeline.ingest(DocumentIngestionRequest.of("tenant-a", " ", "内容")))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains("source");
                });
        assertThatThrownBy(() -> pipeline.ingest(DocumentIngestionRequest.of("tenant-a", "s.md", " ")))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_ERROR);
                    assertThat(ex.detail("field")).contains("content");
                });
        assertThat(pipeline.listJobs("tenant-a")).isEmpty();
        assertThat(vectorStore.size()).isZero();

        assertThatThrownBy(() -> pipeline.retry("tenant-a", "missing-doc"))
                .isInstanceOfSatisfying(HarnessException.class, ex -> {
                    assertThat(ex.errorCode()).isEqualTo(ErrorCode.NOT_FOUND);
                    assertThat(ex.details()).containsEntry("documentId", "missing-doc");
                });

        // 省略文档标识时自动生成并返回可检索标识
        IngestionResult generated = pipeline.ingest(DocumentIngestionRequest.of("tenant-a", "plain.txt",
                "纯文本知识内容，用于校验自动生成文档标识。"));
        assertThat(generated.status()).isEqualTo(IngestionStatus.COMPLETED);
        assertThat(generated.documentId()).startsWith("doc-");
        assertThat(generated.searchableId()).isEqualTo(generated.documentId());
        assertThat(generated.chunkCount()).isEqualTo(1);
        assertThat(generated.vectorCount()).isEqualTo(1);
        assertThat(generated.graphNodeCount()).isZero();
        assertThat(generated.graphEdgeCount()).isZero();
        assertThat(vectorStore.findByDocument("tenant-a", generated.documentId())).hasSize(1);
    }

    /** 可在指定调用次数抛出故障的嵌入器，用于模拟下游向量化失败。 */
    private static final class FlakyEmbedder implements TextEmbedder {

        private final HashedTextEmbedder delegate = new HashedTextEmbedder();
        private int calls;
        private int failAt = -1;

        @Override
        public synchronized double[] embed(String text) {
            calls++;
            if (failAt > 0 && calls == failAt) {
                throw new IllegalStateException("embedding service unavailable");
            }
            return delegate.embed(text);
        }

        synchronized void failAtCall(int call) {
            this.calls = 0;
            this.failAt = call;
        }

        synchronized void disableFailure() {
            this.failAt = -1;
        }
    }
}
