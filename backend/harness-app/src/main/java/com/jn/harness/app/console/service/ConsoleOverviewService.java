package com.jn.harness.app.console.service;

import com.jn.harness.app.console.config.ConsoleProperties;
import com.jn.harness.app.console.dto.ConsoleOverviewDto;
import com.jn.harness.app.console.dto.EvaluationOverviewDto;
import com.jn.harness.app.console.dto.GovernanceOverviewDto;
import com.jn.harness.app.console.dto.KnowledgeOverviewDto;
import com.jn.harness.app.console.dto.LlmOverviewDto;
import com.jn.harness.app.console.dto.MemoryCountsDto;
import com.jn.harness.app.console.dto.ObservabilityAlertsDto;
import com.jn.harness.app.console.dto.ProtocolOverviewDto;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 控制台概览服务：汇总当前 profile、演示租户、服务令牌开关、演示数据初始化状态
 * 与八大能力域的实体计数，全部复用各域控制台服务的只读查询。
 */
@Service
public class ConsoleOverviewService {

    private static final List<String> CAPABILITIES = List.of(
            "agents", "governance", "llm", "memory-knowledge",
            "sessions", "evaluation", "observability", "protocol");

    private final Environment environment;
    private final ConsoleProperties properties;
    private final ConsoleDemoSeedService demoSeedService;
    private final ConsoleAgentService agentService;
    private final ConsoleSessionService sessionService;
    private final ConsoleGovernanceService governanceService;
    private final ConsoleLlmService llmService;
    private final ConsoleKnowledgeService knowledgeService;
    private final ConsoleEvaluationService evaluationService;
    private final ConsoleObservabilityService observabilityService;
    private final ConsoleProtocolService protocolService;

    public ConsoleOverviewService(Environment environment,
                                  ConsoleProperties properties,
                                  ConsoleDemoSeedService demoSeedService,
                                  ConsoleAgentService agentService,
                                  ConsoleSessionService sessionService,
                                  ConsoleGovernanceService governanceService,
                                  ConsoleLlmService llmService,
                                  ConsoleKnowledgeService knowledgeService,
                                  ConsoleEvaluationService evaluationService,
                                  ConsoleObservabilityService observabilityService,
                                  ConsoleProtocolService protocolService) {
        this.environment = environment;
        this.properties = properties;
        this.demoSeedService = demoSeedService;
        this.agentService = agentService;
        this.sessionService = sessionService;
        this.governanceService = governanceService;
        this.llmService = llmService;
        this.knowledgeService = knowledgeService;
        this.evaluationService = evaluationService;
        this.observabilityService = observabilityService;
        this.protocolService = protocolService;
    }

    /** 汇总当前租户的控制台概览计数。 */
    public ConsoleOverviewDto overview(ConsoleRequestContext context) {
        String tenantId = context.tenantId();
        int agentCount = agentService.list(context).total();
        int executionCount = agentService.executions(context).total();
        int sessionCount = sessionService.list(context).total();
        GovernanceOverviewDto governance = governanceService.overview(context);
        LlmOverviewDto llm = llmService.overview(context);
        KnowledgeOverviewDto knowledge = knowledgeService.overview(context);
        EvaluationOverviewDto evaluation = evaluationService.overview(context);
        ObservabilityAlertsDto alerts = observabilityService.alerts(context);
        int traceCount = observabilityService.traces(context, 1, 1).total();
        ProtocolOverviewDto protocol = protocolService.overview(context);
        MemoryCountsDto memoryCounts = knowledge.memoryCounts() == null
                ? MemoryCountsDto.of(0L, 0L, 0L, 0L) : knowledge.memoryCounts();
        return new ConsoleOverviewDto(
                activeProfile(),
                tenantId,
                context.userId(),
                context.role().name(),
                properties.demoTenantValue(),
                properties.serviceTokenEnabled(),
                demoSeedService.isSeeded(tenantId),
                CAPABILITIES,
                agentCount,
                executionCount,
                sessionCount,
                governance.toolCount(),
                governance.executableToolCount(),
                governance.planOnlyToolCount(),
                governance.approvalCount(),
                governance.pendingApprovalCount(),
                governance.decisionCount(),
                governance.credentialCount(),
                llm.keyCount(),
                llm.enabledKeyCount(),
                memoryCounts.total(),
                memoryCounts,
                knowledge.documentCount(),
                evaluation.datasetCount(),
                evaluation.taskCount(),
                alerts.active().size(),
                protocol.enabledProtocols().size(),
                protocol.a2aTaskCount(),
                protocol.a2aChainCount(),
                protocol.aguiRunCount(),
                protocol.aguiPendingApprovalCount(),
                protocol.sseTenantConnections(),
                traceCount);
    }

    /** 当前激活 profile（多个以逗号拼接），未激活时回退默认 profile。 */
    private String activeProfile() {
        String[] active = environment.getActiveProfiles();
        if (active.length > 0) {
            return String.join(",", active);
        }
        String[] defaults = environment.getDefaultProfiles();
        return defaults.length == 0 ? "default" : String.join(",", defaults);
    }
}
