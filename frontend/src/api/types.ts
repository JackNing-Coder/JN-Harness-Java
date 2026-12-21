/**
 * 控制台适配层与既有协议端点的 TypeScript DTO 类型定义。
 * 与 harness-app console/dto 下的 Java record 字段一一对应；
 * Jackson 配置 non_null 时值为 null 的字段会被省略，可空字段统一声明为可选。
 */

export type JsonObject = Record<string, unknown>

/** ISO-8601 时间字符串（Java Instant 序列化结果）。 */
export type InstantString = string

/** 统一错误响应体：{"error":{"code","errorCode","message","details"?},"traceId"} */
export interface HarnessErrorDetail {
  code: number
  errorCode: string
  message: string
  details?: JsonObject
}

export interface HarnessErrorBody {
  error: HarnessErrorDetail
  traceId?: string
}

/** 通用列表结构。 */
export interface ConsoleListDto<T> {
  items: T[]
  total: number
}

/** 记忆分层计数。 */
export interface MemoryCountsDto {
  l0: number
  l1: number
  l2: number
  l3: number
  total: number
}

// ---------------------------------------------------------------------------
// 概览与演示
// ---------------------------------------------------------------------------

export interface ConsoleOverviewDto {
  profile: string
  tenantId: string
  userId: string
  role: string
  demoTenant: string
  serviceTokenEnabled: boolean
  demoSeeded: boolean
  capabilities: string[]
  agentCount: number
  executionCount: number
  sessionCount: number
  toolCount: number
  executableToolCount: number
  planOnlyToolCount: number
  approvalCount: number
  pendingApprovalCount: number
  decisionCount: number
  credentialCount: number
  keyCount: number
  enabledKeyCount: number
  memoryCount: number
  memoryCounts: MemoryCountsDto
  documentCount: number
  datasetCount: number
  evaluationTaskCount: number
  alertCount: number
  protocolEnabledCount: number
  a2aTaskCount: number
  a2aChainCount: number
  aguiRunCount: number
  aguiPendingApprovalCount: number
  sseConnections: number
  traceCount: number
}

export interface ConsoleDemoSeedDto {
  tenantId: string
  alreadySeeded: boolean
  toolIds: string[]
  agentIds: string[]
  documentIds: string[]
  memoryCounts: MemoryCountsDto
  sessionId: string
  commandId: string
  keyId: string
  maskedKey: string
  ragDatasetId: string
  agentDatasetId: string
  mappingId: string
  baselineTaskId: string
  baselineReportId: string
  executionId: string
  traceId: string
  counts: Record<string, number>
  generatedAt: InstantString
}

export interface ConsoleScenarioDto {
  scenarioId: string
  status: string
  summary: string
  entities: JsonObject
  details: JsonObject
}

// ---------------------------------------------------------------------------
// Agent 执行域
// ---------------------------------------------------------------------------

export interface AgentDto {
  agentId: string
  name: string
  description?: string
  domain?: string
  logicalModel?: string
  systemPrompt?: string
  skillDomains: string[]
  tools: string[]
  maxIterations: number
  tokenBudget: number
  timeoutMs: number
  enabled: boolean
}

export interface AgentEventDto {
  seq: number
  executionId: string
  sessionId?: string
  tenantId: string
  agentId: string
  traceId?: string
  type: string
  timestamp: InstantString
  payload: JsonObject
}

export interface AgentEventsDto {
  executionId: string
  afterSeq: number
  maxSeq: number
  events: AgentEventDto[]
}

/** 执行轨迹步骤（对应 harness-agent-runtime AgentStep）。 */
export interface AgentStep {
  iteration: number
  phase: string
  summary: string
  success: boolean
  detail: JsonObject
}

export interface AgentExecutionDto {
  executionId: string
  sessionId?: string
  tenantId: string
  agentId: string
  traceId?: string
  status: string
  terminationReason?: string
  conclusion?: string
  iterations: number
  inputTokens: number
  outputTokens: number
  totalTokens: number
  errorCode?: string
  errorMessage?: string
  startedAt?: InstantString
  finishedAt?: InstantString
  elapsedMs: number
  trace: AgentStep[]
  events: AgentEventDto[]
}

export interface AgentExecutionRequest {
  agentId: string
  input: string
  sessionId?: string
  executionId?: string
  maxIterations?: number
  tokenBudget?: number
  timeoutMs?: number
  /** 可选：覆盖 Agent 默认逻辑模型（如 custom:<tenantId>:<configId>） */
  logicalModel?: string
}

export interface AgentExecutionSummaryDto {
  executionId: string
  sessionId?: string
  tenantId: string
  agentId: string
  traceId?: string
  status: string
  terminationReason?: string
  conclusion?: string
  iterations: number
  inputTokens: number
  outputTokens: number
  totalTokens: number
  errorCode?: string
  errorMessage?: string
  startedAt?: InstantString
  finishedAt?: InstantString
  elapsedMs: number
  traceStepCount: number
  eventCount: number
}

// ---------------------------------------------------------------------------
// 工具治理域
// ---------------------------------------------------------------------------

export interface GovernanceRingStepDto {
  ring: string
  status: string
}

export interface GovernanceSubjectDto {
  userId: string
  agentId: string
  tenantId: string
  role: string
  chainId?: string
  depth: number
  permissions: string[]
  allowedTools: string[]
  budget: number
}

export interface GovernanceContextDto {
  changeWindowFrozen: boolean
  tainted: boolean
  ticketId?: string
  quotaRemaining: number
  approvalTaskId?: string
  declaredAction?: string
  expectedToolFingerprint?: string
}

export interface GovernanceToolDto {
  toolId: string
  name: string
  description?: string
  riskLevel: string
  derivedAction?: string
  inputSchema?: JsonObject
  guardrails: Record<string, string>
  requiresTicket: boolean
  approvalModeRequired: boolean
  networkAccess: boolean
  sink: boolean
  resourceScope?: string
  enabled: boolean
  planOnly: boolean
}

export interface GovernancePolicyRuleDto {
  id: string
  effect: string
  roles?: string[]
  riskLevels?: string[]
  tools?: string[]
  maxDepth?: number
  minDepth?: number
}

export interface GovernancePolicyDto {
  version: number
  blacklist: string[]
  rules: GovernancePolicyRuleDto[]
  forbiddenParams: string[]
  maxNumericParams: Record<string, number>
  forbiddenPatterns: string[]
  alerts: string[]
}

export interface GovernanceOverviewDto {
  policyVersion: number
  policyAlertCount: number
  executableToolCount: number
  planOnlyToolCount: number
  toolCount: number
  approvalCount: number
  pendingApprovalCount: number
  decisionCount: number
  credentialCount: number
  rings: string[]
}

export interface GovernanceSubjectInput {
  userId?: string
  agentId?: string
  role?: string
  chainId?: string
  depth?: number
  permissions?: string[]
  allowedTools?: string[]
  budget?: number
}

export interface GovernanceContextInput {
  changeWindowFrozen?: boolean
  tainted?: boolean
  ticketId?: string
  quotaRemaining?: number
  approvalTaskId?: string
  declaredAction?: string
  expectedToolFingerprint?: string
}

export interface GovernanceDecideRequest {
  toolId: string
  params?: JsonObject
  resourceUrn?: string
  executionId?: string
  subject?: GovernanceSubjectInput
  context?: GovernanceContextInput
}

export interface GovernanceIssuedCredentialDto {
  credentialId: string
  token: string
  maskedToken: string
  audience?: string
  tenantId: string
  toolId: string
  traceId?: string
  executionId?: string
  paramsDigest?: string
  issuedAt?: InstantString
  expiresAt?: InstantString
  status: string
  subject?: GovernanceSubjectDto
}

export interface GovernanceDecideResponse {
  decisionId: string
  tenantId: string
  toolId: string
  paramsDigest?: string
  subject?: GovernanceSubjectDto
  context?: GovernanceContextDto
  effect: string
  conclusion?: string
  derivedAction?: string
  riskLevel?: string
  reason?: string
  hitRing?: string
  hitRuleId?: string
  denyRuleId?: string
  errorCode?: string
  code?: number
  ringTrace: GovernanceRingStepDto[]
  credentialId?: string
  approvalTaskId?: string
  traceId?: string
  executionId?: string
  createdAt?: InstantString
  credential?: GovernanceIssuedCredentialDto
}

export interface GovernanceDecisionDto {
  decisionId: string
  tenantId: string
  toolId: string
  paramsDigest?: string
  subject?: GovernanceSubjectDto
  context?: GovernanceContextDto
  effect: string
  conclusion?: string
  derivedAction?: string
  riskLevel?: string
  reason?: string
  hitRing?: string
  hitRuleId?: string
  denyRuleId?: string
  errorCode?: string
  code?: number
  ringTrace: GovernanceRingStepDto[]
  credentialId?: string
  approvalTaskId?: string
  traceId?: string
  executionId?: string
  createdAt?: InstantString
}

export interface GovernanceCredentialIssueRequest {
  toolId: string
  params?: JsonObject
  resourceUrn?: string
  executionId?: string
  traceId?: string
  ttlSeconds?: number
  subject?: GovernanceSubjectInput
}

export interface GovernanceCredentialConsumeRequest {
  token: string
  toolId?: string
  params?: JsonObject
  traceId?: string
  executionId?: string
  subject?: GovernanceSubjectInput
}

export interface GovernanceCredentialMetadataDto {
  credentialId: string
  tenantId: string
  toolId: string
  executionId?: string
  traceId?: string
  subject?: GovernanceSubjectDto
  paramsDigest?: string
  maskedToken: string
  audience?: string
  issuedAt?: InstantString
  expiresAt?: InstantString
  status: string
  consumedAt?: InstantString
}

export interface GovernanceCredentialConsumedDto {
  status: string
  credentialId?: string
  tenantId?: string
  toolId?: string
  traceId?: string
  executionId?: string
  userId?: string
  agentId?: string
  chainId?: string
  depth: number
  audience?: string
  paramsDigest?: string
  issuedAt?: InstantString
  expiresAt?: InstantString
  consumedAt?: InstantString
}

export interface GovernanceApprovalDto {
  taskId: string
  executionId?: string
  tenantId: string
  agentId?: string
  toolId: string
  params: JsonObject
  reason?: string
  createdAt?: InstantString
  expiresAt?: InstantString
  status: string
  approver?: string
  resolvedAt?: InstantString
}

export interface GovernanceApprovalCreateRequest {
  executionId?: string
  agentId?: string
  toolId: string
  params?: JsonObject
  reason?: string
  ttlSeconds?: number
}

export interface GovernanceApprovalDecisionRequest {
  approver?: string
}

export interface GovernanceApprovalConsumeRequest {
  executionId?: string
  toolId?: string
}

// ---------------------------------------------------------------------------
// LLM 网关域
// ---------------------------------------------------------------------------

export interface LlmBackendDto {
  backendId: string
  provider: string
  baseUrl?: string
  actualModel: string
  maskedApiKey?: string
  inputPricePer1k: number
  outputPricePer1k: number
}

export interface LlmLogicalModelDto {
  logicalModel: string
  defaultBackendId: string
  sceneBackends: Record<string, string>
  fallbackBackendId?: string
  semanticCacheEnabled: boolean
}

export interface LlmModelsDto {
  backends: LlmBackendDto[]
  logicalModels: LlmLogicalModelDto[]
}

export interface LlmKeyDto {
  keyId: string
  tenantId: string
  maskedKey: string
  allowedLogicalModels: string[]
  enabled: boolean
  createdAt?: InstantString
}

export interface LlmIssuedKeyDto {
  keyId: string
  tenantId: string
  apiKey: string
  maskedKey: string
  allowedLogicalModels: string[]
  enabled: boolean
  createdAt?: InstantString
  notice?: string
}

export interface LlmKeyIssueRequest {
  allowedLogicalModels?: string[]
}

export interface LlmCacheStatsDto {
  hits: number
  misses: number
  writes: number
  savedCalls: number
  savedTokens: number
  hitRate: number
  totalEntries: number
  threshold: number
}

export interface LlmQuotaDto {
  tenantId: string
  rpmLimit: number
  rpmUsed: number
  rpmRemaining: number
  rpmUtilization: number
  monthlyTokenLimit: number
  usedTokens: number
  monthlyTokensRemaining: number
  tokenUtilization: number
  windowMillis: number
}

export interface LlmModelUsageDto {
  calls: number
  inputTokens: number
  outputTokens: number
  totalTokens: number
  cacheHits: number
  cost: number
}

export interface LlmMeteringSummaryDto {
  tenantId: string
  calls: number
  cacheHits: number
  inputTokens: number
  outputTokens: number
  totalTokens: number
  savedTokens: number
  totalCost: number
  byModel: Record<string, LlmModelUsageDto>
}

export interface LlmMeteringRecordDto {
  id: string
  tenantId: string
  logicalModel: string
  actualModel?: string
  backendId?: string
  inputTokens: number
  outputTokens: number
  totalTokens: number
  cacheHit: boolean
  savedTokens: number
  degraded: boolean
  cost: number
  timestamp?: InstantString
}

export interface LlmMeteringDto {
  from?: InstantString
  to?: InstantString
  model?: string
  totalRecords: number
  summary: LlmMeteringSummaryDto
  records: LlmMeteringRecordDto[]
}

export interface LlmOverviewDto {
  tenantId: string
  keyCount: number
  enabledKeyCount: number
  logicalModelCount: number
  backendCount: number
  cache: LlmCacheStatsDto
  quota: LlmQuotaDto
  metering: LlmMeteringSummaryDto
}

export interface LlmRouteExplainRequest {
  logicalModel: string
  scene?: string
}

export interface LlmRouteExplanationDto {
  logicalModel: string
  scene?: string
  sceneMatched: boolean
  backend?: LlmBackendDto
  fallbackBackend?: LlmBackendDto
  sceneBackends: Record<string, string>
}

export interface LlmChatMessage {
  role: string
  content: string
}

export interface LlmChatRequest {
  apiKey?: string
  keyId?: string
  logicalModel?: string
  scene?: string
  messages: LlmChatMessage[]
  temperature?: number
  maxTokens?: number
}

export interface LlmChatUsageDto {
  prompt_tokens: number
  completion_tokens: number
  total_tokens: number
}

export interface LlmChatHarnessDto {
  logicalModel: string
  scene?: string
  actualModel?: string
  backendId?: string
  provider?: string
  sceneMatched: boolean
  degraded: boolean
  cacheHit: boolean
  attempts: number
  cost: number
  savedTokens?: number
  traceId?: string
}

export interface LlmChatResponse {
  id?: string
  object?: string
  model?: string
  content: string
  finishReason?: string
  usage?: LlmChatUsageDto
  /** 后端 @JsonProperty("x_harness") 序列化为 x_harness。 */
  x_harness?: LlmChatHarnessDto
  metering?: LlmMeteringSummaryDto
}

// ---------------------------------------------------------------------------
// 用户自定义大模型配置与平台默认调用模式
// ---------------------------------------------------------------------------

/** 用户自定义大模型配置视图：仅包含掩码 API Key，绝不回显明文。 */
export interface ModelConfig {
  configId: string
  name: string
  provider: string
  baseUrl: string
  model: string
  maskedApiKey: string
  hasApiKey: boolean
  enabled: boolean
  logicalModelId: string
  createdAt?: InstantString
  updatedAt?: InstantString
}

/** 自定义模型配置创建/编辑请求：编辑时 apiKey 留空表示保留原值。 */
export interface ModelConfigPayload {
  name: string
  provider: string
  baseUrl?: string
  model: string
  apiKey?: string
  enabled?: boolean
}

/** 自定义大模型测试连接结果：失败信息已脱敏，不包含明文 API Key。 */
export interface ModelConfigTestResult {
  configId: string
  ok: boolean
  durationMs: number
  actualModel?: string
  backendId?: string
  message?: string
  errorCode?: string
}

/** 平台默认调用模式：stub 为本地确定性桩，openai-compatible 为平台默认远端模型。 */
export type LlmCallMode = 'stub' | 'openai-compatible'

/** 平台默认调用模式视图：全局生效，包含所选远端配置名称与更新时间。 */
export interface LlmModeSetting {
  mode: LlmCallMode
  platformModelConfigId: string | null
  platformModelConfigName: string | null
  updatedAt: string | null
}

/** 平台默认调用模式更新请求。 */
export interface LlmModePayload {
  mode: LlmCallMode
  platformModelConfigId?: string | null
}

// ---------------------------------------------------------------------------
// 记忆与知识域
// ---------------------------------------------------------------------------

export interface MemoryRecordDto {
  memoryId: string
  tenantId: string
  sessionId?: string
  domain?: string
  layer: string
  type: string
  classification?: string
  content: string
  source?: string
  sourceSessionId?: string
  confidence: number
  status: string
  createdAt?: InstantString
  updatedAt?: InstantString
  expiresAt?: InstantString
  metadata?: JsonObject
}

export interface MemoryListDto {
  items: MemoryRecordDto[]
  total: number
  counts: MemoryCountsDto
}

export interface MemoryCleanupRequest {
  sessionId?: string
}

export interface MemoryCleanupReportDto {
  reportId: string
  scope: string
  tenantId: string
  sessionId?: string
  operator?: string
  startedAt?: InstantString
  completedAt?: InstantString
  l0Count: number
  l1Count: number
  l2Count: number
  l3Count: number
  memoryCount: number
  cacheCount: number
  totalCount: number
  status: string
  auditRecordId?: string
}

export interface MemoryCleanupReportEntryDto {
  auditRecordId?: string
  reportId: string
  scope: string
  tenantId: string
  sessionId?: string
  operator?: string
  startedAt?: InstantString
  completedAt?: InstantString
  l0Count: number
  l1Count: number
  l2Count: number
  l3Count: number
  memoryCount: number
  cacheCount: number
  totalCount: number
  status: string
  summary?: string
  timestamp?: InstantString
}

export interface KnowledgeOverviewDto {
  tenantId: string
  documentCount: number
  vectorCount: number
  graphNodeCount: number
  graphEdgeCount: number
  chunkCount: number
  ingestionJobCount: number
  completedJobCount: number
  failedJobCount: number
  memoryCounts: MemoryCountsDto
}

export interface KnowledgeGraphNodeDto {
  id: string
  tenantId: string
  documentId?: string
  type: string
  name: string
  classification?: string
  properties: JsonObject
}

export interface KnowledgeGraphEdgeDto {
  id: string
  tenantId: string
  documentId?: string
  type: string
  fromId: string
  toId: string
  classification?: string
  properties: JsonObject
}

export interface KnowledgeGraphPathDto {
  summary: string
  confidence: number
  nodes: KnowledgeGraphNodeDto[]
  edges: KnowledgeGraphEdgeDto[]
}

export interface KnowledgeGraphDto {
  tenantId: string
  topic?: string
  depth: number
  limit: number
  confidence: number
  nodeCount: number
  edgeCount: number
  pathCount: number
  nodes: KnowledgeGraphNodeDto[]
  edges: KnowledgeGraphEdgeDto[]
  paths: KnowledgeGraphPathDto[]
}

export interface KnowledgeRetrieveRequest {
  query: string
  topK?: number
  minSimilarity?: number
  sources?: string[]
}

export interface KnowledgeEvidenceDto {
  evidenceId: string
  type: string
  source?: string
  snippet?: string
  locator?: string
  similarity?: number
  confidence?: number
  metadata?: JsonObject
}

export interface KnowledgeSourcesDto {
  vector: number
  graph: number
  metric: number
}

export interface KnowledgeRetrieveResponse {
  tenantId: string
  query: string
  classification?: string
  count: number
  evidenceIds: string[]
  evidence: KnowledgeEvidenceDto[]
  sources: KnowledgeSourcesDto
}

// ---------------------------------------------------------------------------
// 会话调度域
// ---------------------------------------------------------------------------

export interface SessionSummaryDto {
  sessionId: string
  tenantId: string
  userId?: string
  status: string
  createdAt?: InstantString
  lastActiveAt?: InstantString
  updatedAt?: InstantString
  queuedCommandCount: number
  executionCount: number
  runningExecutionId?: string
}

export interface SessionCreateRequest {
  sessionId?: string
  agentId?: string
  userId?: string
}

export interface SessionCommandSubmitRequest {
  input: string
  commandId?: string
  agentId?: string
  userId?: string
}

export interface SessionCommandSubmittedDto {
  commandId: string
  executionId?: string
  sessionId: string
  status: string
  traceId?: string
}

export interface SessionCommandRecordDto {
  commandId: string
  executionId?: string
  sessionId: string
  tenantId: string
  userId?: string
  agentId?: string
  input?: string
  traceId?: string
  status: string
  conclusion?: string
  errorCode?: string
  errorMessage?: string
  attempts: number
  submittedAt?: InstantString
  startedAt?: InstantString
  finishedAt?: InstantString
}

export interface SessionExecutionDto {
  executionId: string
  sessionId: string
  tenantId: string
  userId?: string
  agentId?: string
  input?: string
  traceId?: string
  status: string
  attempts: number
  createdAt?: InstantString
  startedAt?: InstantString
  finishedAt?: InstantString
  lastHeartbeatAt?: InstantString
}

export interface SessionHistoryEntryDto {
  kind: string
  sessionId: string
  executionId?: string
  commandId?: string
  from?: string
  to?: string
  reason?: string
  trigger?: string
  at?: InstantString
}

export interface SessionQueuedCommandDto {
  seq: number
  commandId: string
  sessionId: string
  tenantId: string
  userId?: string
  agentId?: string
  input?: string
  traceId?: string
  enqueuedAt?: InstantString
  attempts: number
}

export interface SessionRecoveryEventDto {
  sessionId: string
  executionId?: string
  type: string
  reason?: string
  requeuedCommandIds: string[]
  timestamp?: InstantString
  previousStatus?: string
  currentStatus?: string
}

export interface SessionDetailDto {
  sessionId: string
  tenantId: string
  userId?: string
  status: string
  createdAt?: InstantString
  lastActiveAt?: InstantString
  updatedAt?: InstantString
  history: SessionHistoryEntryDto[]
  queue: SessionQueuedCommandDto[]
  leaseOwner?: string
  executions: SessionExecutionDto[]
  commands: SessionCommandRecordDto[]
  recoveryEvents: SessionRecoveryEventDto[]
}

export interface SessionHeartbeatRequest {
  executionId?: string
}

export interface SessionHeartbeatLossDto {
  sessionId: string
  executionId?: string
  previousStatus?: string
  currentStatus: string
  synthesized: boolean
  recoveryEvent?: SessionRecoveryEventDto
  execution?: SessionExecutionDto
}

export interface SessionRecoverDto {
  sessionId: string
  sessionStatus: string
  eventCount: number
  events: SessionRecoveryEventDto[]
}

export interface SessionForceEndRequest {
  executionId?: string
  targetSessionStatus?: string
  reason?: string
}

export interface SessionForceEndDto {
  sessionId: string
  sessionStatus: string
  execution?: SessionExecutionDto
  reason?: string
}

// ---------------------------------------------------------------------------
// 质量评测域
// ---------------------------------------------------------------------------

export interface EvaluationOverviewDto {
  tenantId: string
  datasetCount: number
  enabledDatasetCount: number
  taskCount: number
  tasksByLayer: Record<string, number>
  tasksByStatus: Record<string, number>
  latestGate?: EvaluationGateDto
  regressionMappingCount: number
}

export interface EvaluationCaseDto {
  caseId: string
  input: string
  expectedEvidenceIds: string[]
  expectedKeywords: string[]
  expectedTools: string[]
  enabled: boolean
}

export interface EvaluationCaseRequest {
  caseId?: string
  input: string
  expectedEvidenceIds?: string[]
  expectedKeywords?: string[]
  expectedTools?: string[]
  enabled?: boolean
}

export interface EvaluationDatasetDto {
  datasetId: string
  tenantId: string
  name: string
  description?: string
  layer: string
  targetAgentId?: string
  status: string
  latestVersion: number
  caseCount: number
  cases: EvaluationCaseDto[]
  createdAtMillis: number
  updatedAtMillis: number
}

export interface EvaluationDatasetCreateRequest {
  name: string
  description?: string
  layer: string
  targetAgentId?: string
  cases?: EvaluationCaseRequest[]
  note?: string
}

export interface EvaluationTaskCreateRequest {
  layer: string
  datasetId: string
  datasetVersion?: number
  agentId?: string
}

export interface EvaluationTaskDto {
  taskId: string
  tenantId: string
  layer: string
  datasetId: string
  datasetVersion: number
  agentId?: string
  changeId?: string
  trigger?: string
  status: string
  createdAtMillis: number
  startedAtMillis?: number
  finishedAtMillis?: number
  durationMillis?: number
  metrics?: Record<string, number>
  reportId?: string
  failureStage?: string
  failureReason?: string
}

export interface EvaluationCaseResultDto {
  caseId: string
  input?: string
  passed: boolean
  expected: JsonObject
  actual: JsonObject
  decisionBasis?: string
  executionId?: string
  traceId?: string
  toolsInvoked: string[]
  failureReason?: string
  metrics: Record<string, number>
}

export interface EvaluationReportDto {
  reportId: string
  taskId: string
  tenantId: string
  layer: string
  datasetId: string
  datasetVersion: number
  agentId?: string
  changeId?: string
  metrics: Record<string, number>
  baselineTaskId?: string
  baselineMetrics?: Record<string, number>
  metricDeltas?: Record<string, number>
  passed: boolean
  blocksRelease: boolean
  regressed: boolean
  baselineUpdated: boolean
  conclusion?: string
  generatedAtMillis: number
  caseResults: EvaluationCaseResultDto[]
}

export interface EvaluationGateDto {
  reportId: string
  taskId: string
  layer: string
  datasetId: string
  agentId?: string
  passed: boolean
  blocksRelease: boolean
  regressed: boolean
  baselineUpdated: boolean
  conclusion?: string
  generatedAtMillis: number
}

export interface EvaluationBaselineDto {
  baselineId: string
  tenantId: string
  layer: string
  datasetId: string
  agentId?: string
  datasetVersion: number
  taskId: string
  metrics: Record<string, number>
  createdAtMillis: number
}

export interface MetricPointDto {
  timestampMillis: number
  taskId: string
  value: number
}

export interface EvaluationTrendsDto {
  tasks: EvaluationTaskDto[]
  trends: Record<string, MetricPointDto[]>
}

export interface RegressionMappingDto {
  mappingId: string
  tenantId: string
  changeType: string
  layer: string
  targetAgentId?: string
  datasetId: string
  datasetVersion?: number
  enabled: boolean
}

export interface RegressionMappingCreateRequest {
  changeType: string
  layer: string
  targetAgentId?: string
  datasetId: string
  datasetVersion?: number
}

export interface RegressionTriggerRequest {
  changeId?: string
  changeType: string
  agentId?: string
  summary?: string
}

export interface RegressionTriggerResultDto {
  changeId: string
  changeType: string
  agentId?: string
  summary?: string
  tasks: EvaluationTaskDto[]
  reports: EvaluationReportDto[]
  isReleaseBlocked: boolean
}

export interface EvaluationChangeDto {
  tenantId: string
  changeId: string
  tasks: EvaluationTaskDto[]
  reports: EvaluationReportDto[]
  isReleaseBlocked: boolean
}

// ---------------------------------------------------------------------------
// 可观测域
// ---------------------------------------------------------------------------

export interface ObservabilityTraceSummaryDto {
  traceId: string
  tenantId: string
  rootSpanId?: string
  rootSpanName?: string
  status: string
  startMillis: number
  endMillis: number
  durationMillis: number
  spanCount: number
  errorSpanCount: number
  executionId?: string
  agentId?: string
  spans: ObservabilitySpanDto[]
}

export interface ObservabilitySpanDto {
  spanId: string
  traceId: string
  parentSpanId?: string
  name: string
  startMillis: number
  endMillis: number
  durationMillis: number
  status: string
  error: boolean
  tenantId?: string
  executionId?: string
  agentId?: string
  depth: number
  attributes: JsonObject
}

export interface ObservabilityTraceDto {
  traceId: string
  spans: ObservabilitySpanDto[]
  rootSpanId?: string
  totalDurationMs: number
  complete: boolean
}

export interface ObservabilityTraceDetailDto {
  trace: ObservabilityTraceDto
  logs: ObservabilityLogDto[]
  audits: ObservabilityAuditDto[]
}

export interface ObservabilityLogDto {
  traceId?: string
  tenantId?: string
  component: string
  level: string
  message: string
  fields: JsonObject
  timestampMillis: number
}

export interface ObservabilityAuditDto {
  auditId: string
  executionId?: string
  tenantId: string
  userId?: string
  agentId?: string
  traceId?: string
  category: string
  logicalModel?: string
  actualModel?: string
  summary?: string
  detail: JsonObject
  evidenceIds: string[]
  approver?: string
  approvalDecision?: string
  conclusion?: string
  timestampMillis: number
}

export interface ObservabilityDimensionStatsDto {
  calls: number
  errors: number
  tokens: number
  avgLatencyMs: number
}

export interface ObservabilityMetricSnapshotDto {
  tenantId: string
  fromMillis?: number
  toMillis?: number
  modelCalls: number
  modelErrors: number
  modelErrorRate: number
  avgLatencyMs: number
  totalTokens: number
  cacheHits: number
  cacheHitRate: number
  degradedCalls: number
  toolDecisions: number
  toolRejections: number
  toolRejectionRate: number
  shortCircuitByRing: Record<string, number>
  maxQueueLength: number
  avgQueueWaitMs: number
  heartbeatLosts: number
  forceEnds: number
  sseConnections: number
  maxQuotaUtilization: number
  byAgent: Record<string, ObservabilityDimensionStatsDto>
  byModel: Record<string, ObservabilityDimensionStatsDto>
}

export interface ObservabilityMetricBucketDto {
  bucketStartMillis: number
  bucketEndMillis: number
  modelCalls: number
  modelErrors: number
  avgLatency: number
  totalTokens: number
  cacheHits: number
  toolDecisions: number
  toolRejections: number
  shortCircuit: Record<string, number>
  maxQueue: number
  avgWait: number
  lostHeartbeats: number
  forceEnds: number
  maxQuotaUtilization: number
}

export interface ObservabilityMetricTimeseriesDto {
  tenantId: string
  fromMillis: number
  toMillis: number
  bucketMs: number
  bucketCount: number
  buckets: ObservabilityMetricBucketDto[]
}

export interface ObservabilityAlertNotificationDto {
  receiver: string
  message: string
  sentAtMillis: number
}

export interface ObservabilityAlertDto {
  alertId: string
  ruleName: string
  metric: string
  tenantId: string
  resource?: string
  message: string
  threshold: number
  observedValue: number
  triggeredAtMillis: number
  resolvedAtMillis?: number
  status: string
  notifications: ObservabilityAlertNotificationDto[]
}

export interface ObservabilityAlertRuleDto {
  name: string
  metric: string
  threshold: number
  breachSamples: number
  healthySamples: number
  severity: string
  channel: string
}

export interface ObservabilityAlertsDto {
  rules: ObservabilityAlertRuleDto[]
  active: ObservabilityAlertDto[]
  history: ObservabilityAlertDto[]
}

export interface ObservabilityAlertEvaluationDto {
  tenantId: string
  evaluatedAtMillis: number
  changed: ObservabilityAlertDto[]
  active: ObservabilityAlertDto[]
}

// ---------------------------------------------------------------------------
// 协议适配域（控制台 DTO）
// ---------------------------------------------------------------------------

export interface ProtocolOverviewDto {
  tenantId: string
  enabledProtocols: string[]
  mcpEndpoint: string
  mcpProtocolVersion: string
  mcpToolCount: number
  a2aAgentCount: number
  a2aTaskCount: number
  a2aChainCount: number
  aguiRunCount: number
  aguiPendingApprovalCount: number
  sseActiveSubscribers: number
  sseTenantConnections: number
}

export interface ProtocolA2ATaskDto {
  taskId: string
  chainId?: string
  parentTaskId?: string
  sourceAgentId?: string
  targetAgentId?: string
  tenantId: string
  userId?: string
  traceId?: string
  executionId?: string
  depth: number
  budget: number
  permissions: string[]
  allowedTools: string[]
  status: string
  input?: string
  result?: string
  failureNode?: string
  failureReason?: string
  errorCode?: string
  createdAtMillis: number
  finishedAtMillis: number
}

export interface ProtocolA2AChainDto {
  chainId: string
  tenantId: string
  traceId?: string
  status: string
  failedNode?: string
  failureReason?: string
  taskCount: number
  finalResult?: string
  createdAtMillis: number
  finishedAtMillis: number
  tasks: ProtocolA2ATaskDto[]
}

export interface ProtocolAgUiRunDto {
  executionId: string
  agentId?: string
  sessionId?: string
  traceId?: string
  tenantId: string
  eventCount: number
  lastSeq: number
  active: boolean
  terminal: boolean
  pendingApproval: boolean
  status: string
  lastEventType?: string
  lastEventTimestampMillis: number
}

export interface ProtocolAgUiApprovalDto {
  executionId: string
  agentId?: string
  sessionId?: string
  traceId?: string
  tenantId: string
  status: string
}

export interface ProtocolSseConnectionsDto {
  tenantId: string
  endpoint: string
  activeSubscribers: number
  tenantConnections: number
}

export interface ProtocolDemoA2AChainRequest {
  input?: string
  budget?: number
}

export interface ProtocolDemoApprovalRequest {
  agentId?: string
  input?: string
  executionId?: string
}

// ---------------------------------------------------------------------------
// 既有协议端点（MCP / A2A / AG-UI / SSE）
// ---------------------------------------------------------------------------

export interface McpJsonRpcRequest {
  jsonrpc: '2.0' | string
  id?: string | number | null
  method: string
  params?: JsonObject
}

export interface McpJsonRpcError {
  code: number
  message: string
  data?: unknown
}

export interface McpJsonRpcResponse {
  jsonrpc: string
  id?: string | number | null
  result?: unknown
  error?: McpJsonRpcError
}

export interface A2AAgentCard {
  agentId: string
  name: string
  description?: string
  domain?: string
  version?: string
  logicalModel?: string
  skills: string[]
  tools: string[]
  capabilities: JsonObject
  endpoint: string
}

export interface A2ADiscoveryResponse {
  tenantId: string
  agents: A2AAgentCard[]
}

export interface A2ASendTaskRequest {
  targetAgentId: string
  input: string
  traceId?: string
  requestedBudget?: number
  requestedTools?: string[]
  requestedPermissions?: string[]
  parentTaskId?: string
  sourceAgentId?: string
  chainId?: string
  role?: string
  permissions?: string[]
  allowedTools?: string[]
  budget?: number
}

export interface A2ATask {
  taskId: string
  chainId?: string
  parentTaskId?: string
  sourceAgentId?: string
  targetAgentId?: string
  tenantId: string
  userId?: string
  traceId?: string
  executionId?: string
  depth: number
  budget: number
  permissions: string[]
  allowedTools: string[]
  status?: string
  input?: string
  result?: string
  failureNode?: string
  failureReason?: string
  errorCode?: string
  createdAtMillis: number
  finishedAtMillis: number
}

export interface A2ARunChainRequest {
  input: string
  traceId?: string
  permissions?: string[]
  allowedTools?: string[]
  budget?: number
}

export interface A2AChainResult {
  tenantId: string
  userId?: string
  traceId?: string
  chainId: string
  failedNode?: string
  failureReason?: string
  tasks: A2ATask[]
  finalResult?: string
  succeeded?: boolean
}

export interface A2AChainDetailResponse {
  tenantId: string
  chainId: string
  tasks: A2ATask[]
}

export interface AgUiStartRunRequest {
  agentId: string
  input: string
  sessionId?: string
  executionId?: string
  traceId?: string
  role?: string
  permissions?: string[]
  allowedTools?: string[]
  maxIterations?: number
  tokenBudget?: number
  timeoutMs?: number
}

export interface AgUiStartRunResponse {
  executionId: string
  agentId: string
  sessionId?: string
  tenantId: string
  traceId: string
  status: string
}

export interface AgUiEvent {
  eventId: string
  type: string
  executionId?: string
  seq: number
  timestampMillis?: number
  data: JsonObject
  terminal?: boolean
}

export interface AgUiEventsResponse {
  executionId: string
  tenantId: string
  active: boolean
  pendingApproval: boolean
  events: AgUiEvent[]
}

export interface AgUiCommandRequest {
  type: string
  executionId?: string
  approvalTaskId?: string
  approver?: string
  reason?: string
  [key: string]: unknown
}

export interface AgUiCommandResult {
  accepted: boolean
  commandId?: string
  type?: string
  executionId?: string
  approvalTaskId?: string
  status?: string
  message?: string
}

/** 通用 SSE 推送事件数据（/api/protocol/sse/{executionId} 的 data 字段 JSON）。 */
export interface ProtocolSseEventData {
  executionId?: string
  sessionId?: string
  tenantId?: string
  agentId?: string
  traceId?: string
  type?: string
  timestamp?: InstantString
  [key: string]: unknown
}
