package com.jn.harness.app.config;

import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.common.event.EventBus;
import com.jn.harness.common.event.LocalEventBus;
import com.jn.harness.evaluation.dataset.EvaluationDatasetService;
import com.jn.harness.evaluation.evaluator.AgentEvaluator;
import com.jn.harness.evaluation.evaluator.RagEvaluator;
import com.jn.harness.evaluation.model.AgentExecutionResult;
import com.jn.harness.evaluation.model.EvaluationLayer;
import com.jn.harness.evaluation.model.GatePolicy;
import com.jn.harness.evaluation.model.RetrievedContext;
import com.jn.harness.evaluation.port.AgentExecutionPort;
import com.jn.harness.evaluation.port.RagRetriever;
import com.jn.harness.evaluation.service.EvaluationHistoryService;
import com.jn.harness.evaluation.service.EvaluationTaskDispatcher;
import com.jn.harness.evaluation.service.EvaluationTaskService;
import com.jn.harness.evaluation.service.RegressionTriggerService;
import com.jn.harness.infra.local.LocalQueueStore;
import com.jn.harness.knowledge.retrieval.EvidenceReference;
import com.jn.harness.knowledge.retrieval.KnowledgeRetrievalService;
import com.jn.harness.knowledge.retrieval.RetrievalRequest;
import com.jn.harness.knowledge.retrieval.RetrievalResult;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 质量评测与自动回归装配配置：
 * 评测数据集服务、RAG/Agent 评测执行器（对接统一检索与 Agent 运行时）→
 * 评测任务服务（门禁策略、基线对比）→ 本地队列异步分发器 → 回归触发器（订阅变更发布事件）与历史趋势查询服务。
 */
@Configuration
public class EvaluationConfiguration {

    @Bean
    public EventBus eventBus() {
        return new LocalEventBus();
    }

    @Bean
    public EvaluationDatasetService evaluationDatasetService() {
        return new EvaluationDatasetService();
    }

    @Bean
    public GatePolicy evaluationGatePolicy(Environment environment) {
        GatePolicy defaults = GatePolicy.defaults();
        boolean updateBaselineOnPass = environment.getProperty(
                "harness.evaluation.gate.update-baseline-on-pass", Boolean.class, true);
        if (updateBaselineOnPass) {
            return defaults;
        }
        Map<EvaluationLayer, Map<String, Double>> thresholds = new EnumMap<>(EvaluationLayer.class);
        for (EvaluationLayer layer : EvaluationLayer.values()) {
            thresholds.put(layer, defaults.thresholdsFor(layer));
        }
        return new GatePolicy(thresholds, false);
    }

    /** RAG 检索端口适配：将统一检索结果映射为评测上下文（向量取相似度，图谱/指标取置信度）。 */
    @Bean
    public RagRetriever ragRetriever(KnowledgeRetrievalService retrievalService) {
        return (tenantId, query, topK) -> {
            RetrievalResult result = retrievalService.retrieve(
                    RetrievalRequest.of(tenantId, query).withTopK(topK));
            List<RetrievedContext> contexts = new ArrayList<>(result.evidences().size());
            for (EvidenceReference evidence : result.evidences()) {
                double score = evidence.similarity() != null
                        ? evidence.similarity()
                        : evidence.confidence() != null ? evidence.confidence() : 0.0d;
                contexts.add(new RetrievedContext(evidence.evidenceId(), evidence.source(),
                        evidence.snippet(), score));
            }
            return contexts;
        };
    }

    /** Agent 执行端口适配：经 Agent 运行时端到端执行，并从事件流提取实际调用的工具标识。 */
    @Bean
    public AgentExecutionPort agentExecutionPort(AgentRuntimeService runtimeService) {
        return request -> {
            AgentResult result = runtimeService.execute(AgentRequest.builder()
                    .tenantId(request.tenantId())
                    .userId(request.userId())
                    .agentId(request.agentId())
                    .input(request.input())
                    .executionId(request.executionId())
                    .traceId(request.traceId())
                    .build());
            Set<String> toolsInvoked = new LinkedHashSet<>();
            for (AgentEvent event : result.events()) {
                if (event.type() == AgentEventType.TOOL_CALL) {
                    Object toolId = event.payload().get("toolId");
                    if (toolId != null && !toolId.toString().isBlank()) {
                        toolsInvoked.add(toolId.toString());
                    }
                }
            }
            return new AgentExecutionResult(result.succeeded(), result.conclusion(), result.executionId(),
                    result.traceId(), List.copyOf(toolsInvoked), result.errorCode(), result.errorMessage());
        };
    }

    @Bean
    public RagEvaluator ragEvaluator(RagRetriever ragRetriever) {
        return new RagEvaluator(ragRetriever);
    }

    @Bean
    public AgentEvaluator agentEvaluator(AgentExecutionPort agentExecutionPort) {
        return new AgentEvaluator(agentExecutionPort);
    }

    @Bean
    public EvaluationTaskService evaluationTaskService(EvaluationDatasetService datasetService,
                                                       RagEvaluator ragEvaluator,
                                                       AgentEvaluator agentEvaluator,
                                                       GatePolicy gatePolicy) {
        return new EvaluationTaskService(datasetService, ragEvaluator, agentEvaluator, gatePolicy);
    }

    @Bean(destroyMethod = "close")
    public EvaluationTaskDispatcher evaluationTaskDispatcher(Environment environment,
                                                             EvaluationTaskService taskService) {
        Path queueDir = resolveDir(environment, "harness.storage.queue-dir", "jn-harness-local/queues");
        return new EvaluationTaskDispatcher(new LocalQueueStore(queueDir), taskService);
    }

    @Bean
    public RegressionTriggerService regressionTriggerService(EvaluationDatasetService datasetService,
                                                             EvaluationTaskService taskService,
                                                             EvaluationTaskDispatcher dispatcher,
                                                             EventBus eventBus) {
        RegressionTriggerService trigger = new RegressionTriggerService(datasetService, taskService, dispatcher);
        trigger.subscribe(eventBus);
        return trigger;
    }

    @Bean
    public EvaluationHistoryService evaluationHistoryService(EvaluationTaskService taskService) {
        return new EvaluationHistoryService(taskService);
    }

    private static Path resolveDir(Environment environment, String key, String fallback) {
        String configured = environment.getProperty(key);
        if (configured == null || configured.isBlank()) {
            return Path.of(System.getProperty("java.io.tmpdir"), fallback);
        }
        return Path.of(environment.resolvePlaceholders(configured.trim()));
    }
}
