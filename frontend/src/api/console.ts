/**
 * 控制台适配层 API（/api/console/**）的类型化封装。
 * 与 design.md D3 端点映射表一一对应，覆盖概览与演示、Agent、治理、LLM、记忆、知识、
 * 会话、评测、可观测与协议控制台全部端点；每个函数均可透传取消/超时/上下文等调用控制项。
 */
import { del, get, post, put, type ApiCallOptions } from './http'
import type {
  AgentDto,
  AgentEventsDto,
  AgentExecutionDto,
  AgentExecutionRequest,
  AgentExecutionSummaryDto,
  ConsoleDemoSeedDto,
  ConsoleListDto,
  ConsoleOverviewDto,
  ConsoleScenarioDto,
  EvaluationBaselineDto,
  EvaluationChangeDto,
  EvaluationDatasetCreateRequest,
  EvaluationDatasetDto,
  EvaluationOverviewDto,
  EvaluationReportDto,
  EvaluationTaskCreateRequest,
  EvaluationTaskDto,
  EvaluationTrendsDto,
  GovernanceApprovalConsumeRequest,
  GovernanceApprovalCreateRequest,
  GovernanceApprovalDecisionRequest,
  GovernanceApprovalDto,
  GovernanceCredentialConsumeRequest,
  GovernanceCredentialConsumedDto,
  GovernanceCredentialIssueRequest,
  GovernanceCredentialMetadataDto,
  GovernanceDecideRequest,
  GovernanceDecideResponse,
  GovernanceDecisionDto,
  GovernanceIssuedCredentialDto,
  GovernanceOverviewDto,
  GovernancePolicyDto,
  GovernanceToolDto,
  KnowledgeGraphDto,
  KnowledgeOverviewDto,
  KnowledgeRetrieveRequest,
  KnowledgeRetrieveResponse,
  LlmCacheStatsDto,
  LlmChatRequest,
  LlmChatResponse,
  LlmIssuedKeyDto,
  LlmKeyDto,
  LlmKeyIssueRequest,
  LlmMeteringDto,
  LlmModePayload,
  LlmModeSetting,
  LlmModelsDto,
  LlmOverviewDto,
  LlmQuotaDto,
  LlmRouteExplainRequest,
  LlmRouteExplanationDto,
  ModelConfig,
  ModelConfigPayload,
  ModelConfigTestResult,
  MemoryCleanupReportDto,
  MemoryCleanupReportEntryDto,
  MemoryCleanupRequest,
  MemoryListDto,
  MemoryRecordDto,
  ObservabilityAlertEvaluationDto,
  ObservabilityAlertsDto,
  ObservabilityAuditDto,
  ObservabilityLogDto,
  ObservabilityMetricSnapshotDto,
  ObservabilityMetricTimeseriesDto,
  ObservabilityTraceDetailDto,
  ObservabilityTraceSummaryDto,
  ProtocolA2AChainDto,
  ProtocolA2ATaskDto,
  ProtocolAgUiApprovalDto,
  ProtocolAgUiRunDto,
  ProtocolDemoA2AChainRequest,
  ProtocolDemoApprovalRequest,
  ProtocolOverviewDto,
  ProtocolSseConnectionsDto,
  RegressionMappingCreateRequest,
  RegressionMappingDto,
  RegressionTriggerRequest,
  RegressionTriggerResultDto,
  SessionCommandSubmitRequest,
  SessionCommandSubmittedDto,
  SessionCreateRequest,
  SessionDetailDto,
  SessionExecutionDto,
  SessionForceEndDto,
  SessionForceEndRequest,
  SessionHeartbeatLossDto,
  SessionHeartbeatRequest,
  SessionRecoverDto,
  SessionSummaryDto,
} from './types'

export const CONSOLE_API_PREFIX = '/api/console'

function encodeSegment(value: string): string {
  return encodeURIComponent(value)
}

function consolePath(path: string): string {
  return `${CONSOLE_API_PREFIX}${path}`
}

// ---------------------------------------------------------------------------
// 概览与演示
// ---------------------------------------------------------------------------

export function getConsoleOverview(options?: ApiCallOptions): Promise<ConsoleOverviewDto> {
  return get<ConsoleOverviewDto>(consolePath('/overview'), options)
}

export function seedConsoleDemo(options?: ApiCallOptions): Promise<ConsoleDemoSeedDto> {
  return post<ConsoleDemoSeedDto>(consolePath('/demo/seed'), undefined, options)
}

export function runConsoleScenario(scenarioId: string, options?: ApiCallOptions): Promise<ConsoleScenarioDto> {
  return post<ConsoleScenarioDto>(
    consolePath(`/demo/scenarios/${encodeSegment(scenarioId)}`),
    undefined,
    options,
  )
}

// ---------------------------------------------------------------------------
// Agent 执行域
// ---------------------------------------------------------------------------

export interface AgentExecutionEventsQuery {
  /** 只返回 seq 大于该值的事件。 */
  afterSeq?: number
}

export function listAgents(options?: ApiCallOptions): Promise<ConsoleListDto<AgentDto>> {
  return get<ConsoleListDto<AgentDto>>(consolePath('/agents'), options)
}

export function listAgentExecutions(options?: ApiCallOptions): Promise<ConsoleListDto<AgentExecutionSummaryDto>> {
  return get<ConsoleListDto<AgentExecutionSummaryDto>>(consolePath('/agents/executions'), options)
}

export function submitAgentExecution(
  request: AgentExecutionRequest,
  options?: ApiCallOptions,
): Promise<AgentExecutionDto> {
  return post<AgentExecutionDto>(consolePath('/agents/executions'), request, options)
}

export function getAgentExecution(executionId: string, options?: ApiCallOptions): Promise<AgentExecutionDto> {
  return get<AgentExecutionDto>(consolePath(`/agents/executions/${encodeSegment(executionId)}`), options)
}

export function getAgentExecutionEvents(
  executionId: string,
  query: AgentExecutionEventsQuery = {},
  options?: ApiCallOptions,
): Promise<AgentEventsDto> {
  return get<AgentEventsDto>(consolePath(`/agents/executions/${encodeSegment(executionId)}/events`), {
    ...(options ?? {}),
    query: { afterSeq: query.afterSeq },
  })
}

// ---------------------------------------------------------------------------
// 工具治理域
// ---------------------------------------------------------------------------

export function getGovernanceOverview(options?: ApiCallOptions): Promise<GovernanceOverviewDto> {
  return get<GovernanceOverviewDto>(consolePath('/governance/overview'), options)
}

export function listGovernanceTools(options?: ApiCallOptions): Promise<ConsoleListDto<GovernanceToolDto>> {
  return get<ConsoleListDto<GovernanceToolDto>>(consolePath('/governance/tools'), options)
}

export function getGovernancePolicy(options?: ApiCallOptions): Promise<GovernancePolicyDto> {
  return get<GovernancePolicyDto>(consolePath('/governance/policies'), options)
}

export function decideGovernance(
  request: GovernanceDecideRequest,
  options?: ApiCallOptions,
): Promise<GovernanceDecideResponse> {
  return post<GovernanceDecideResponse>(consolePath('/governance/decide'), request, options)
}

export function listGovernanceDecisions(options?: ApiCallOptions): Promise<ConsoleListDto<GovernanceDecisionDto>> {
  return get<ConsoleListDto<GovernanceDecisionDto>>(consolePath('/governance/decisions'), options)
}

export function getGovernanceDecision(decisionId: string, options?: ApiCallOptions): Promise<GovernanceDecisionDto> {
  return get<GovernanceDecisionDto>(consolePath(`/governance/decisions/${encodeSegment(decisionId)}`), options)
}

export function listGovernanceCredentials(
  options?: ApiCallOptions,
): Promise<ConsoleListDto<GovernanceCredentialMetadataDto>> {
  return get<ConsoleListDto<GovernanceCredentialMetadataDto>>(consolePath('/governance/credentials'), options)
}

export function issueGovernanceCredential(
  request: GovernanceCredentialIssueRequest,
  options?: ApiCallOptions,
): Promise<GovernanceIssuedCredentialDto> {
  return post<GovernanceIssuedCredentialDto>(consolePath('/governance/credentials'), request, options)
}

export function consumeGovernanceCredential(
  request: GovernanceCredentialConsumeRequest,
  options?: ApiCallOptions,
): Promise<GovernanceCredentialConsumedDto> {
  return post<GovernanceCredentialConsumedDto>(consolePath('/governance/credentials/consume'), request, options)
}

export function listGovernanceApprovals(options?: ApiCallOptions): Promise<ConsoleListDto<GovernanceApprovalDto>> {
  return get<ConsoleListDto<GovernanceApprovalDto>>(consolePath('/governance/approvals'), options)
}

export function getGovernanceApproval(taskId: string, options?: ApiCallOptions): Promise<GovernanceApprovalDto> {
  return get<GovernanceApprovalDto>(consolePath(`/governance/approvals/${encodeSegment(taskId)}`), options)
}

export function createGovernanceApproval(
  request: GovernanceApprovalCreateRequest,
  options?: ApiCallOptions,
): Promise<GovernanceApprovalDto> {
  return post<GovernanceApprovalDto>(consolePath('/governance/approvals'), request, options)
}

export function approveGovernanceApproval(
  taskId: string,
  request?: GovernanceApprovalDecisionRequest,
  options?: ApiCallOptions,
): Promise<GovernanceApprovalDto> {
  return post<GovernanceApprovalDto>(
    consolePath(`/governance/approvals/${encodeSegment(taskId)}/approve`),
    request,
    options,
  )
}

export function rejectGovernanceApproval(
  taskId: string,
  request?: GovernanceApprovalDecisionRequest,
  options?: ApiCallOptions,
): Promise<GovernanceApprovalDto> {
  return post<GovernanceApprovalDto>(
    consolePath(`/governance/approvals/${encodeSegment(taskId)}/reject`),
    request,
    options,
  )
}

export function consumeGovernanceApproval(
  taskId: string,
  request?: GovernanceApprovalConsumeRequest,
  options?: ApiCallOptions,
): Promise<GovernanceApprovalDto> {
  return post<GovernanceApprovalDto>(
    consolePath(`/governance/approvals/${encodeSegment(taskId)}/consume`),
    request,
    options,
  )
}

// ---------------------------------------------------------------------------
// LLM 网关域
// ---------------------------------------------------------------------------

export interface LlmMeteringQuery {
  from?: string
  to?: string
  model?: string
  limit?: number
}

export function getLlmOverview(options?: ApiCallOptions): Promise<LlmOverviewDto> {
  return get<LlmOverviewDto>(consolePath('/llm/overview'), options)
}

export function listLlmKeys(options?: ApiCallOptions): Promise<ConsoleListDto<LlmKeyDto>> {
  return get<ConsoleListDto<LlmKeyDto>>(consolePath('/llm/keys'), options)
}

export function issueLlmKey(request: LlmKeyIssueRequest = {}, options?: ApiCallOptions): Promise<LlmIssuedKeyDto> {
  return post<LlmIssuedKeyDto>(consolePath('/llm/keys'), request, options)
}

export function disableLlmKey(keyId: string, options?: ApiCallOptions): Promise<LlmKeyDto> {
  return post<LlmKeyDto>(consolePath(`/llm/keys/${encodeSegment(keyId)}/disable`), undefined, options)
}

export function enableLlmKey(keyId: string, options?: ApiCallOptions): Promise<LlmKeyDto> {
  return post<LlmKeyDto>(consolePath(`/llm/keys/${encodeSegment(keyId)}/enable`), undefined, options)
}

export function getLlmModels(options?: ApiCallOptions): Promise<LlmModelsDto> {
  return get<LlmModelsDto>(consolePath('/llm/models'), options)
}

export function explainLlmRoute(
  request: LlmRouteExplainRequest,
  options?: ApiCallOptions,
): Promise<LlmRouteExplanationDto> {
  return post<LlmRouteExplanationDto>(consolePath('/llm/route/explain'), request, options)
}

export function chatWithLlm(request: LlmChatRequest, options?: ApiCallOptions): Promise<LlmChatResponse> {
  return post<LlmChatResponse>(consolePath('/llm/chat'), request, options)
}

export function getLlmCacheStats(options?: ApiCallOptions): Promise<LlmCacheStatsDto> {
  return get<LlmCacheStatsDto>(consolePath('/llm/cache/stats'), options)
}

export function getLlmQuota(options?: ApiCallOptions): Promise<LlmQuotaDto> {
  return get<LlmQuotaDto>(consolePath('/llm/quotas'), options)
}

export function getLlmMetering(query: LlmMeteringQuery = {}, options?: ApiCallOptions): Promise<LlmMeteringDto> {
  return get<LlmMeteringDto>(consolePath('/llm/metering'), {
    ...(options ?? {}),
    query: {
      from: query.from,
      to: query.to,
      model: query.model,
      limit: query.limit,
    },
  })
}

// ---------------------------------------------------------------------------
// 用户自定义大模型配置与平台默认调用模式
// ---------------------------------------------------------------------------

export function listModelConfigs(options?: ApiCallOptions): Promise<ConsoleListDto<ModelConfig>> {
  return get<ConsoleListDto<ModelConfig>>(consolePath('/llm/model-configs'), options)
}

export function createModelConfig(
  payload: ModelConfigPayload,
  options?: ApiCallOptions,
): Promise<ModelConfig> {
  return post<ModelConfig>(consolePath('/llm/model-configs'), payload, options)
}

export function updateModelConfig(
  configId: string,
  payload: ModelConfigPayload,
  options?: ApiCallOptions,
): Promise<ModelConfig> {
  return put<ModelConfig>(consolePath(`/llm/model-configs/${encodeSegment(configId)}`), payload, options)
}

export function deleteModelConfig(configId: string, options?: ApiCallOptions): Promise<ModelConfig> {
  return del<ModelConfig>(consolePath(`/llm/model-configs/${encodeSegment(configId)}`), options)
}

export function enableModelConfig(configId: string, options?: ApiCallOptions): Promise<ModelConfig> {
  return post<ModelConfig>(
    consolePath(`/llm/model-configs/${encodeSegment(configId)}/enable`),
    undefined,
    options,
  )
}

export function disableModelConfig(configId: string, options?: ApiCallOptions): Promise<ModelConfig> {
  return post<ModelConfig>(
    consolePath(`/llm/model-configs/${encodeSegment(configId)}/disable`),
    undefined,
    options,
  )
}

export function testModelConfig(
  configId: string,
  options?: ApiCallOptions,
): Promise<ModelConfigTestResult> {
  return post<ModelConfigTestResult>(
    consolePath(`/llm/model-configs/${encodeSegment(configId)}/test`),
    undefined,
    options,
  )
}

export function getLlmMode(options?: ApiCallOptions): Promise<LlmModeSetting> {
  return get<LlmModeSetting>(consolePath('/llm/mode'), options)
}

export function updateLlmMode(
  payload: LlmModePayload,
  options?: ApiCallOptions,
): Promise<LlmModeSetting> {
  return put<LlmModeSetting>(consolePath('/llm/mode'), payload, options)
}

// ---------------------------------------------------------------------------
// 记忆与知识域
// ---------------------------------------------------------------------------

export interface MemoryListQuery {
  layer?: string
  sessionId?: string
  type?: string
  includeInactive?: boolean
}

export interface KnowledgeGraphQuery {
  topic?: string
  limit?: number
  depth?: number
}

export function listMemories(query: MemoryListQuery = {}, options?: ApiCallOptions): Promise<MemoryListDto> {
  return get<MemoryListDto>(consolePath('/memories'), {
    ...(options ?? {}),
    query: {
      layer: query.layer,
      sessionId: query.sessionId,
      type: query.type,
      includeInactive: query.includeInactive,
    },
  })
}

export function getMemoryDetail(memoryId: string, options?: ApiCallOptions): Promise<MemoryRecordDto> {
  return get<MemoryRecordDto>(consolePath(`/memories/${encodeSegment(memoryId)}`), options)
}

export function cleanupMemories(
  request?: MemoryCleanupRequest,
  options?: ApiCallOptions,
): Promise<MemoryCleanupReportDto> {
  return post<MemoryCleanupReportDto>(consolePath('/memories/cleanup'), request, options)
}

export function listMemoryCleanupReports(
  options?: ApiCallOptions,
): Promise<ConsoleListDto<MemoryCleanupReportEntryDto>> {
  return get<ConsoleListDto<MemoryCleanupReportEntryDto>>(consolePath('/memories/cleanup/reports'), options)
}

export function getKnowledgeOverview(options?: ApiCallOptions): Promise<KnowledgeOverviewDto> {
  return get<KnowledgeOverviewDto>(consolePath('/knowledge/overview'), options)
}

export function getKnowledgeGraph(
  query: KnowledgeGraphQuery = {},
  options?: ApiCallOptions,
): Promise<KnowledgeGraphDto> {
  return get<KnowledgeGraphDto>(consolePath('/knowledge/graph'), {
    ...(options ?? {}),
    query: {
      topic: query.topic,
      limit: query.limit,
      depth: query.depth,
    },
  })
}

export function retrieveKnowledge(
  request: KnowledgeRetrieveRequest,
  options?: ApiCallOptions,
): Promise<KnowledgeRetrieveResponse> {
  return post<KnowledgeRetrieveResponse>(consolePath('/knowledge/retrieve'), request, options)
}

// ---------------------------------------------------------------------------
// 会话调度域
// ---------------------------------------------------------------------------

export function listSessions(options?: ApiCallOptions): Promise<ConsoleListDto<SessionSummaryDto>> {
  return get<ConsoleListDto<SessionSummaryDto>>(consolePath('/sessions'), options)
}

export function createSession(
  request: SessionCreateRequest = {},
  options?: ApiCallOptions,
): Promise<SessionDetailDto> {
  return post<SessionDetailDto>(consolePath('/sessions'), request, options)
}

export function getSessionDetail(sessionId: string, options?: ApiCallOptions): Promise<SessionDetailDto> {
  return get<SessionDetailDto>(consolePath(`/sessions/${encodeSegment(sessionId)}`), options)
}

export function submitSessionCommand(
  sessionId: string,
  request: SessionCommandSubmitRequest,
  options?: ApiCallOptions,
): Promise<SessionCommandSubmittedDto> {
  return post<SessionCommandSubmittedDto>(
    consolePath(`/sessions/${encodeSegment(sessionId)}/commands`),
    request,
    options,
  )
}

export function sendSessionHeartbeat(
  sessionId: string,
  request?: SessionHeartbeatRequest,
  options?: ApiCallOptions,
): Promise<SessionExecutionDto> {
  return post<SessionExecutionDto>(
    consolePath(`/sessions/${encodeSegment(sessionId)}/heartbeat`),
    request,
    options,
  )
}

export function simulateSessionHeartbeatLoss(
  sessionId: string,
  options?: ApiCallOptions,
): Promise<SessionHeartbeatLossDto> {
  return post<SessionHeartbeatLossDto>(
    consolePath(`/sessions/${encodeSegment(sessionId)}/simulate-heartbeat-loss`),
    undefined,
    options,
  )
}

export function recoverSession(sessionId: string, options?: ApiCallOptions): Promise<SessionRecoverDto> {
  return post<SessionRecoverDto>(consolePath(`/sessions/${encodeSegment(sessionId)}/recover`), undefined, options)
}

export function forceEndSession(
  sessionId: string,
  request?: SessionForceEndRequest,
  options?: ApiCallOptions,
): Promise<SessionForceEndDto> {
  return post<SessionForceEndDto>(
    consolePath(`/sessions/${encodeSegment(sessionId)}/force-end`),
    request,
    options,
  )
}

// ---------------------------------------------------------------------------
// 质量评测域
// ---------------------------------------------------------------------------

export interface EvaluationTaskQuery {
  layer?: string
  datasetId?: string
  agentId?: string
}

export interface EvaluationTrendQuery {
  layer?: string
  agentId?: string
  datasetId?: string
}

export function getEvaluationOverview(options?: ApiCallOptions): Promise<EvaluationOverviewDto> {
  return get<EvaluationOverviewDto>(consolePath('/evaluation/overview'), options)
}

export function listEvaluationDatasets(options?: ApiCallOptions): Promise<ConsoleListDto<EvaluationDatasetDto>> {
  return get<ConsoleListDto<EvaluationDatasetDto>>(consolePath('/evaluation/datasets'), options)
}

export function createEvaluationDataset(
  request?: EvaluationDatasetCreateRequest,
  options?: ApiCallOptions,
): Promise<EvaluationDatasetDto> {
  return post<EvaluationDatasetDto>(consolePath('/evaluation/datasets'), request, options)
}

export function listEvaluationTasks(
  query: EvaluationTaskQuery = {},
  options?: ApiCallOptions,
): Promise<ConsoleListDto<EvaluationTaskDto>> {
  return get<ConsoleListDto<EvaluationTaskDto>>(consolePath('/evaluation/tasks'), {
    ...(options ?? {}),
    query: {
      layer: query.layer,
      datasetId: query.datasetId,
      agentId: query.agentId,
    },
  })
}

export function createEvaluationTask(
  request: EvaluationTaskCreateRequest,
  options?: ApiCallOptions,
): Promise<EvaluationTaskDto> {
  return post<EvaluationTaskDto>(consolePath('/evaluation/tasks'), request, options)
}

export function getEvaluationTask(taskId: string, options?: ApiCallOptions): Promise<EvaluationTaskDto> {
  return get<EvaluationTaskDto>(consolePath(`/evaluation/tasks/${encodeSegment(taskId)}`), options)
}

export function getEvaluationTaskReport(taskId: string, options?: ApiCallOptions): Promise<EvaluationReportDto> {
  return get<EvaluationReportDto>(consolePath(`/evaluation/tasks/${encodeSegment(taskId)}/report`), options)
}

export function rerunEvaluationTask(taskId: string, options?: ApiCallOptions): Promise<EvaluationTaskDto> {
  return post<EvaluationTaskDto>(consolePath(`/evaluation/tasks/${encodeSegment(taskId)}/rerun`), undefined, options)
}

export function getEvaluationBaseline(
  query: EvaluationTaskQuery = {},
  options?: ApiCallOptions,
): Promise<EvaluationBaselineDto> {
  return get<EvaluationBaselineDto>(consolePath('/evaluation/baselines'), {
    ...(options ?? {}),
    query: {
      layer: query.layer,
      datasetId: query.datasetId,
      agentId: query.agentId,
    },
  })
}

export function getEvaluationTrends(
  query: EvaluationTrendQuery = {},
  options?: ApiCallOptions,
): Promise<EvaluationTrendsDto> {
  return get<EvaluationTrendsDto>(consolePath('/evaluation/history/trends'), {
    ...(options ?? {}),
    query: {
      layer: query.layer,
      agentId: query.agentId,
      datasetId: query.datasetId,
    },
  })
}

export function listRegressionMappings(options?: ApiCallOptions): Promise<ConsoleListDto<RegressionMappingDto>> {
  return get<ConsoleListDto<RegressionMappingDto>>(consolePath('/evaluation/regression/mappings'), options)
}

export function createRegressionMapping(
  request: RegressionMappingCreateRequest,
  options?: ApiCallOptions,
): Promise<RegressionMappingDto> {
  return post<RegressionMappingDto>(consolePath('/evaluation/regression/mappings'), request, options)
}

export function triggerRegression(
  request: RegressionTriggerRequest,
  options?: ApiCallOptions,
): Promise<RegressionTriggerResultDto> {
  return post<RegressionTriggerResultDto>(consolePath('/evaluation/regression/trigger'), request, options)
}

export function getEvaluationChange(changeId: string, options?: ApiCallOptions): Promise<EvaluationChangeDto> {
  return get<EvaluationChangeDto>(consolePath(`/evaluation/changes/${encodeSegment(changeId)}`), options)
}

// ---------------------------------------------------------------------------
// 可观测域
// ---------------------------------------------------------------------------

export interface ObservabilityTracesQuery {
  limit?: number
  spanLimit?: number
}

export interface ObservabilityLogsQuery {
  traceId?: string
  level?: string
  component?: string
  limit?: number
}

export interface MetricsRangeQuery {
  from?: string
  to?: string
}

export interface MetricsTimeseriesQuery extends MetricsRangeQuery {
  bucketMs?: number
}

export interface AuditLogsQuery {
  category?: string
  traceId?: string
  executionId?: string
  limit?: number
}

export function listObservabilityTraces(
  query: ObservabilityTracesQuery = {},
  options?: ApiCallOptions,
): Promise<ConsoleListDto<ObservabilityTraceSummaryDto>> {
  return get<ConsoleListDto<ObservabilityTraceSummaryDto>>(consolePath('/observability/traces'), {
    ...(options ?? {}),
    query: {
      limit: query.limit,
      spanLimit: query.spanLimit,
    },
  })
}

export function getObservabilityTrace(
  traceId: string,
  options?: ApiCallOptions,
): Promise<ObservabilityTraceDetailDto> {
  return get<ObservabilityTraceDetailDto>(
    consolePath(`/observability/traces/${encodeSegment(traceId)}`),
    options,
  )
}

export function listObservabilityLogs(
  query: ObservabilityLogsQuery = {},
  options?: ApiCallOptions,
): Promise<ConsoleListDto<ObservabilityLogDto>> {
  return get<ConsoleListDto<ObservabilityLogDto>>(consolePath('/observability/logs'), {
    ...(options ?? {}),
    query: {
      traceId: query.traceId,
      level: query.level,
      component: query.component,
      limit: query.limit,
    },
  })
}

export function getMetricsSnapshot(
  query: MetricsRangeQuery = {},
  options?: ApiCallOptions,
): Promise<ObservabilityMetricSnapshotDto> {
  return get<ObservabilityMetricSnapshotDto>(consolePath('/observability/metrics/snapshot'), {
    ...(options ?? {}),
    query: {
      from: query.from,
      to: query.to,
    },
  })
}

export function getMetricsTimeseries(
  query: MetricsTimeseriesQuery = {},
  options?: ApiCallOptions,
): Promise<ObservabilityMetricTimeseriesDto> {
  return get<ObservabilityMetricTimeseriesDto>(consolePath('/observability/metrics/timeseries'), {
    ...(options ?? {}),
    query: {
      from: query.from,
      to: query.to,
      bucketMs: query.bucketMs,
    },
  })
}

export function listAuditLogs(
  query: AuditLogsQuery = {},
  options?: ApiCallOptions,
): Promise<ConsoleListDto<ObservabilityAuditDto>> {
  return get<ConsoleListDto<ObservabilityAuditDto>>(consolePath('/observability/audit'), {
    ...(options ?? {}),
    query: {
      category: query.category,
      traceId: query.traceId,
      executionId: query.executionId,
      limit: query.limit,
    },
  })
}

export function getObservabilityAlerts(options?: ApiCallOptions): Promise<ObservabilityAlertsDto> {
  return get<ObservabilityAlertsDto>(consolePath('/observability/alerts'), options)
}

export function evaluateObservabilityAlerts(
  query: MetricsRangeQuery = {},
  options?: ApiCallOptions,
): Promise<ObservabilityAlertEvaluationDto> {
  return post<ObservabilityAlertEvaluationDto>(consolePath('/observability/alerts/evaluate'), undefined, {
    ...(options ?? {}),
    query: {
      from: query.from,
      to: query.to,
    },
  })
}

// ---------------------------------------------------------------------------
// 协议适配控制台域
// ---------------------------------------------------------------------------

export function getProtocolOverview(options?: ApiCallOptions): Promise<ProtocolOverviewDto> {
  return get<ProtocolOverviewDto>(consolePath('/protocol/overview'), options)
}

export function listProtocolA2ATasks(options?: ApiCallOptions): Promise<ConsoleListDto<ProtocolA2ATaskDto>> {
  return get<ConsoleListDto<ProtocolA2ATaskDto>>(consolePath('/protocol/a2a/tasks'), options)
}

export function listProtocolA2AChains(options?: ApiCallOptions): Promise<ConsoleListDto<ProtocolA2AChainDto>> {
  return get<ConsoleListDto<ProtocolA2AChainDto>>(consolePath('/protocol/a2a/chains'), options)
}

export function getProtocolA2AChain(chainId: string, options?: ApiCallOptions): Promise<ProtocolA2AChainDto> {
  return get<ProtocolA2AChainDto>(consolePath(`/protocol/a2a/chains/${encodeSegment(chainId)}`), options)
}

export function triggerProtocolDemoA2AChain(
  request: ProtocolDemoA2AChainRequest = {},
  options?: ApiCallOptions,
): Promise<ProtocolA2AChainDto> {
  return post<ProtocolA2AChainDto>(consolePath('/protocol/demo/a2a-chain'), request, options)
}

export function startProtocolDemoAgUiApproval(
  request: ProtocolDemoApprovalRequest = {},
  options?: ApiCallOptions,
): Promise<ProtocolAgUiApprovalDto> {
  return post<ProtocolAgUiApprovalDto>(consolePath('/protocol/demo/agui-approval'), request, options)
}

export function listProtocolAgUiRuns(options?: ApiCallOptions): Promise<ConsoleListDto<ProtocolAgUiRunDto>> {
  return get<ConsoleListDto<ProtocolAgUiRunDto>>(consolePath('/protocol/agui/runs'), options)
}

export function getProtocolSseConnections(options?: ApiCallOptions): Promise<ProtocolSseConnectionsDto> {
  return get<ProtocolSseConnectionsDto>(consolePath('/protocol/sse/connections'), options)
}
