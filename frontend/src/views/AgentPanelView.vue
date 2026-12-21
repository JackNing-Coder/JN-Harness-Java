<script setup lang="ts">
/**
 * Agent 执行面板：执行表单（Agent 选择、输入、最大迭代/Token 预算/超时）、
 * SSE 事件时间线（经 createSseClient 连接 /api/protocol/sse/{executionId}，按 seq 增量去重追加，
 * 支持断开、从头重放与 Last-Event-ID 断点续传）、历史执行列表重放与执行检查器
 * （状态、终止原因、结论、迭代/Token、轨迹步骤与原始事件 JSON）。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import EventTimeline from '../components/common/EventTimeline.vue'
import JsonViewer from '../components/common/JsonViewer.vue'
import KeyValueList from '../components/common/KeyValueList.vue'
import ModelPicker from '../components/ModelPicker.vue'
import StatePanel from '../components/common/StatePanel.vue'
import StatusTag from '../components/common/StatusTag.vue'
import {
  formatInlineValue,
  formatTimestamp,
  type KeyValueItem,
  type StatusTone,
  type TimelineEntry,
} from '../components/common/types'
import type { HarnessApiError } from '../api/http'
import {
  createSseClient,
  parseEventSeq,
  type SseClientHandle,
  type SseCloseReason,
  type SseEvent,
} from '../api/sse'
import type {
  AgentDto,
  AgentEventDto,
  AgentExecutionDto,
  AgentExecutionRequest,
  JsonObject,
} from '../api/types'
import { useAgentStore } from '../stores/agent'
import { useContextStore } from '../stores/context'
import { useModelConfigsStore } from '../stores/modelConfigs'

// ---------------------------------------------------------------------------
// 常量与静态映射
// ---------------------------------------------------------------------------

type SsePhase = 'idle' | 'connecting' | 'streaming' | 'closed' | 'error'

const SSE_PHASE_LABELS: Record<SsePhase, string> = {
  idle: 'SSE 未连接',
  connecting: 'SSE 连接中',
  streaming: 'SSE 实时接收中',
  closed: 'SSE 已结束',
  error: 'SSE 连接失败',
}

const SSE_CLOSE_REASON_LABELS: Record<SseCloseReason, string> = {
  closed: '已主动断开',
  terminal: '终态事件结束',
  eof: '服务端流结束',
  error: '连接失败',
}

const EVENT_TITLES: Record<string, string> = {
  EXECUTION_STARTED: '执行开始',
  PLANNING: '规划步骤',
  MODEL_REQUEST: '模型请求',
  MODEL_DELTA: '模型增量',
  TOOL_CALL: '工具调用',
  TOOL_RESULT: '工具结果',
  EVIDENCE_REFERENCE: '证据引用',
  APPROVAL_WAITING: '等待人工审批',
  APPROVAL_RESOLVED: '审批已处理',
  CONCLUSION: '形成结论',
  ERROR: '执行错误',
  EXECUTION_FINISHED: '执行完成',
}

/** SSE 外部事件类型到内部 AgentEventType 的回退映射（payload 缺 internalType 时使用）。 */
const EXTERNAL_TO_INTERNAL_EVENT_TYPE: Record<string, string> = {
  'run.started': 'EXECUTION_STARTED',
  'step.planning': 'PLANNING',
  'model.request': 'MODEL_REQUEST',
  'text.delta': 'MODEL_DELTA',
  'tool.call': 'TOOL_CALL',
  'tool.result': 'TOOL_RESULT',
  'evidence.reference': 'EVIDENCE_REFERENCE',
  'approval.waiting': 'APPROVAL_WAITING',
  'approval.resolved': 'APPROVAL_RESOLVED',
  'run.conclusion': 'CONCLUSION',
  'run.error': 'ERROR',
  'run.finished': 'EXECUTION_FINISHED',
}

/** ProtocolEventMapper 注入的协议元数据键：还原 AgentEventDto.payload 时剔除。 */
const INJECTED_PAYLOAD_KEYS: ReadonlySet<string> = new Set([
  'seq',
  'executionId',
  'sessionId',
  'tenantId',
  'traceId',
  'internalType',
  'timestampMillis',
])

const INPUT_PRESETS: ReadonlyArray<{ label: string; value: string }> = [
  { label: '多轮自主执行：季度经营报告', value: '多轮自主执行：生成季度经营报告' },
  { label: 'L3 高危工具拦截', value: '请调用 L3 高危工具执行清理' },
  { label: '退款审批（L2）', value: '对订单 ORD-2026-DEMO-001 发起退款审批' },
]

// ---------------------------------------------------------------------------
// 通用辅助
// ---------------------------------------------------------------------------

interface FormState {
  agentId: string
  input: string
  maxIterations: string
  tokenBudget: string
  timeoutMs: string
}

interface ParsedNumberField {
  value?: number
  error?: string
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function asText(value: unknown): string {
  if (typeof value === 'string') {
    return value.trim()
  }
  if (typeof value === 'number' || typeof value === 'boolean') {
    return String(value)
  }
  return ''
}

function textOf(payload: Record<string, unknown>, key: string): string {
  return asText(payload[key])
}

function numberOf(payload: Record<string, unknown>, key: string): number | null {
  const value = payload[key]
  return typeof value === 'number' && Number.isFinite(value) ? value : null
}

function booleanOf(payload: Record<string, unknown>, key: string): boolean | null {
  const value = payload[key]
  return typeof value === 'boolean' ? value : null
}

function listLengthOf(payload: Record<string, unknown>, key: string): number | null {
  const value = payload[key]
  return Array.isArray(value) ? value.length : null
}

function truncateText(value: string, max: number): string {
  if (value.length <= max) {
    return value
  }
  return `${value.slice(0, max)}…`
}

function joinParts(parts: Array<string | null | undefined | false>): string {
  return parts.filter((part): part is string => typeof part === 'string' && part.trim() !== '').join(' · ')
}

function callIdMeta(payload: Record<string, unknown>): string | undefined {
  const callId = textOf(payload, 'callId')
  return callId ? `callId: ${callId}` : undefined
}

function generateExecutionId(): string {
  const cryptoObj = (globalThis as { crypto?: Crypto }).crypto
  if (cryptoObj && typeof cryptoObj.randomUUID === 'function') {
    return `exec-${cryptoObj.randomUUID()}`
  }
  return `exec-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
}

function parsePositiveField(raw: string | number | null | undefined, label: string): ParsedNumberField {
  const trimmed = String(raw ?? '').trim()
  if (trimmed === '') {
    return {}
  }
  if (!/^\d+$/.test(trimmed)) {
    return { error: `${label}必须为正整数` }
  }
  const parsed = Number(trimmed)
  if (!Number.isSafeInteger(parsed) || parsed <= 0) {
    return { error: `${label}必须为大于 0 的整数` }
  }
  return { value: parsed }
}

function pickDefaultAgentId(list: AgentDto[]): string {
  const enabled = list.filter((agent) => agent.enabled)
  const pool = enabled.length > 0 ? enabled : list
  const preferred =
    pool.find((agent) => agent.agentId === 'console-report-agent') ??
    pool.find((agent) => /report/i.test(agent.agentId))
  if (preferred) {
    return preferred.agentId
  }
  return pool[0]?.agentId ?? ''
}

// ---------------------------------------------------------------------------
// 视图模型类型
// ---------------------------------------------------------------------------

interface AgentSummaryView {
  name: string
  agentId: string
  description: string
  logicalModel: string
  tools: string[]
  skillDomains: string[]
  enabled: boolean
}

interface HistoryItemView {
  executionId: string
  agentId: string
  status: string
  conclusion: string
  terminationReason: string
  iterations: number
  totalTokens: number
  startedAtText: string
  eventCountText: string
  active: boolean
}

interface TraceStepView {
  key: string
  iteration: number
  phase: string
  summary: string
  success: boolean
  successStatus: string
  detail: JsonObject
}

interface InspectorView {
  executionId: string
  agentId: string
  status: string
  terminationReason: string
  conclusion: string
  errorCode: string
  errorMessage: string
  iterations: number
  totalTokens: number
  traceSteps: TraceStepView[]
  items: KeyValueItem[]
}

// ---------------------------------------------------------------------------
// Store 与本地状态
// ---------------------------------------------------------------------------

const agentStore = useAgentStore()
const contextStore = useContextStore()
const modelConfigsStore = useModelConfigsStore()

const form = reactive<FormState>({
  agentId: '',
  input: '',
  maxIterations: '',
  tokenBudget: '',
  timeoutMs: '',
})
const formError = ref('')
const lastAppliedAgentId = ref('')
const submitting = ref(false)

const rawEventSelection = ref<string>('all')
const resumeSeqInput = ref<string | number>('')
const sseControlError = ref('')

const ssePhase = ref<SsePhase>('idle')
const sseTargetExecutionId = ref<string | null>(null)
const sseLastEventId = ref('')
const sseMaxSeq = ref(0)
const sseDeliveredCount = ref(0)
const sseAppendedCount = ref(0)
const sseCloseReason = ref<SseCloseReason | ''>('')
const sseError = ref<HarnessApiError | null>(null)

let sseHandle: SseClientHandle | null = null
let sseGeneration = 0
let pendingSubmitPromise: Promise<AgentExecutionDto | undefined> | null = null

// ---------------------------------------------------------------------------
// 表单与目录 computed
// ---------------------------------------------------------------------------

const agentOptions = computed(() => agentStore.agents)
const refreshing = computed(() => agentStore.agentsLoading || agentStore.executionsLoading)
const agentsLoadingState = computed(
  () => agentStore.agents.length === 0 && agentStore.agentsLoading,
)
const agentsBlockError = computed<HarnessApiError | null>(() =>
  agentStore.agents.length === 0 ? agentStore.agentsError : null,
)
const submitError = computed(() => agentStore.submitError)

const agentSummary = computed<AgentSummaryView | null>(() => {
  const agent = agentStore.agents.find((item) => item.agentId === form.agentId)
  if (!agent) {
    return null
  }
  return {
    name: agent.name,
    agentId: agent.agentId,
    description: agent.description ?? '',
    logicalModel: agent.logicalModel ?? '',
    tools: agent.tools ?? [],
    skillDomains: agent.skillDomains ?? [],
    enabled: agent.enabled,
  }
})

// ---------------------------------------------------------------------------
// 历史执行与执行检查器 computed
// ---------------------------------------------------------------------------

const executionsLoadingState = computed(
  () => agentStore.executions.length === 0 && agentStore.executionsLoading,
)
const executionsBlockError = computed<HarnessApiError | null>(() =>
  agentStore.executions.length === 0 ? agentStore.executionsError : null,
)

const historyView = computed<HistoryItemView[]>(() =>
  agentStore.executions.map((item) => ({
    executionId: item.executionId,
    agentId: item.agentId,
    status: item.status || 'UNKNOWN',
    conclusion: item.conclusion ?? '',
    terminationReason: item.terminationReason ?? '',
    iterations: item.iterations,
    totalTokens: item.totalTokens,
    startedAtText: formatTimestamp(item.startedAt) || '—',
    eventCountText: `${item.traceStepCount} 步 / ${item.eventCount} 事件`,
    active: item.executionId === agentStore.selectedExecutionId,
  })),
)

const currentExecutionId = computed(() => agentStore.selectedExecutionId ?? '')
const currentExecutionHint = computed(() => currentExecutionId.value || '未选择')
const hasActiveExecution = computed(() => currentExecutionId.value !== '')

const inspectorLoading = computed(
  () => agentStore.executionLoading && !agentStore.execution && hasActiveExecution.value,
)
const inspectorError = computed<HarnessApiError | null>(() =>
  !agentStore.execution && hasActiveExecution.value ? agentStore.executionError : null,
)
const inspectorRefreshError = computed<HarnessApiError | null>(() =>
  agentStore.execution ? agentStore.executionError : null,
)
const inspectorEmptyText = computed(() =>
  hasActiveExecution.value
    ? '执行进行中或暂无执行详情；SSE 事件可能先于 REST 详情到达，完成后会自动刷新'
    : '尚未选择执行记录；提交执行或从历史执行列表选择后查看检查器',
)

const inspectorView = computed<InspectorView | null>(() => {
  const data = agentStore.execution
  if (!data) {
    return null
  }
  const traceSteps: TraceStepView[] = (data.trace ?? []).map((step, index) => ({
    key: `${index}-${step.iteration}-${step.phase}`,
    iteration: step.iteration,
    phase: step.phase || '—',
    summary: step.summary || '',
    success: step.success,
    successStatus: step.success ? 'SUCCEEDED' : 'FAILED',
    detail: step.detail ?? {},
  }))
  const items: KeyValueItem[] = [
    { label: '执行 ID executionId', value: data.executionId, mono: true },
    { label: 'Agent agentId', value: data.agentId, mono: true },
    { label: '会话 sessionId', value: data.sessionId || '—', mono: true },
    { label: 'Trace traceId', value: data.traceId || '—', mono: true },
    { label: '迭代 iterations', value: data.iterations },
    { label: 'Token 合计 totalTokens', value: data.totalTokens },
    { label: '输入 / 输出 Token', value: `${data.inputTokens} / ${data.outputTokens}` },
    { label: '耗时 elapsedMs', value: `${data.elapsedMs} ms` },
    { label: '开始时间 startedAt', value: formatTimestamp(data.startedAt) || '—', mono: true },
    { label: '结束时间 finishedAt', value: formatTimestamp(data.finishedAt) || '—', mono: true },
  ]
  return {
    executionId: data.executionId,
    agentId: data.agentId,
    status: data.status || 'UNKNOWN',
    terminationReason: data.terminationReason ?? '',
    conclusion: data.conclusion ?? '',
    errorCode: data.errorCode ?? '',
    errorMessage: data.errorMessage ?? '',
    iterations: data.iterations,
    totalTokens: data.totalTokens,
    traceSteps,
    items,
  }
})

const rawEventValue = computed(() => {
  const selection = rawEventSelection.value
  if (selection === '' || selection === 'all') {
    return agentStore.events
  }
  const seq = Number(selection)
  return agentStore.events.find((event) => event.seq === seq) ?? null
})

const rawEventTitle = computed(() => {
  const selection = rawEventSelection.value
  if (selection === '' || selection === 'all') {
    return `全部事件（${agentStore.events.length} 条）`
  }
  return `事件 #${selection}`
})

// ---------------------------------------------------------------------------
// SSE 状态 computed
// ---------------------------------------------------------------------------

const ssePhaseLabel = computed(() => SSE_PHASE_LABELS[ssePhase.value] ?? ssePhase.value)
const ssePhaseTone = computed<StatusTone>(() => {
  switch (ssePhase.value) {
    case 'connecting':
    case 'streaming':
      return 'info'
    case 'error':
      return 'danger'
    default:
      return 'neutral'
  }
})
const sseLastEventIdText = computed(() => sseLastEventId.value || '—')
const sseCloseReasonText = computed(() => {
  const reason = sseCloseReason.value
  if (!reason) {
    return '—'
  }
  return SSE_CLOSE_REASON_LABELS[reason] ?? reason
})
const sseActive = computed(
  () => ssePhase.value === 'connecting' || ssePhase.value === 'streaming',
)
const eventsError = computed(() => agentStore.eventsError)
const resumePlaceholder = computed(() => `留空=#${agentStore.maxSeq}`)
const resumeHint = computed(() => {
  const id = currentExecutionId.value
  if (!id) {
    return '选择执行后可按 Last-Event-ID 断点续传，仅回放缺失序号的事件。'
  }
  return `当前最大 seq：#${agentStore.maxSeq}；断点续传将以 Last-Event-ID: ${id}:<seq> 重连，仅回放缺失事件。`
})

// ---------------------------------------------------------------------------
// 时间线映射
// ---------------------------------------------------------------------------

interface EventDescription {
  description: string
  status?: string
  meta?: string
}

function describeEventPayload(type: string, payload: Record<string, unknown>): EventDescription {
  switch (type) {
    case 'EXECUTION_STARTED': {
      const input = textOf(payload, 'input')
      const logicalModel = textOf(payload, 'logicalModel')
      const toolsLen = listLengthOf(payload, 'availableTools')
      return {
        description:
          joinParts([
            input ? `输入：${truncateText(input, 120)}` : '',
            logicalModel ? `模型 ${logicalModel}` : '',
            toolsLen !== null ? `可用工具 ${toolsLen} 个` : '',
          ]) || '执行已启动',
        status: 'STARTED',
      }
    }
    case 'PLANNING': {
      const iteration = numberOf(payload, 'iteration')
      const maxIterations = numberOf(payload, 'maxIterations')
      const toolsLen = listLengthOf(payload, 'availableTools')
      return {
        description: joinParts([
          iteration !== null
            ? `第 ${iteration} 轮规划${maxIterations !== null ? `（最大 ${maxIterations} 轮）` : ''}`
            : '规划阶段',
          toolsLen !== null ? `可用工具 ${toolsLen} 个` : '',
        ]),
        status: 'RUNNING',
      }
    }
    case 'MODEL_REQUEST': {
      const logicalModel = textOf(payload, 'logicalModel')
      const attempt = numberOf(payload, 'attempt')
      const maxAttempts = numberOf(payload, 'maxAttempts')
      const scene = textOf(payload, 'scene')
      const messageCount = numberOf(payload, 'messageCount')
      const toolCount = numberOf(payload, 'toolCount')
      return {
        description:
          joinParts([
            logicalModel ? `模型 ${logicalModel}` : '',
            attempt !== null
              ? `请求尝试 ${attempt}${maxAttempts !== null ? `/${maxAttempts}` : ''}`
              : '',
            scene ? `场景 ${scene}` : '',
            messageCount !== null ? `消息 ${messageCount} 条` : '',
            toolCount !== null ? `工具 ${toolCount} 个` : '',
          ]) || '模型请求',
        status: 'RUNNING',
      }
    }
    case 'MODEL_DELTA': {
      const text =
        textOf(payload, 'text') || textOf(payload, 'delta') || textOf(payload, 'content')
      return { description: text ? truncateText(text, 240) : '模型增量输出' }
    }
    case 'TOOL_CALL': {
      const toolId = textOf(payload, 'toolId')
      const iteration = numberOf(payload, 'iteration')
      const args = payload.arguments
      return {
        description:
          joinParts([
            toolId ? `工具 ${toolId}` : '',
            iteration !== null ? `第 ${iteration} 轮` : '',
            args !== undefined && args !== null
              ? `参数 ${truncateText(formatInlineValue(args), 200)}`
              : '',
          ]) || '工具调用',
        status: 'RUNNING',
        meta: callIdMeta(payload),
      }
    }
    case 'TOOL_RESULT': {
      const toolId = textOf(payload, 'toolId')
      const success = booleanOf(payload, 'success')
      const content = textOf(payload, 'content')
      const errorCode = textOf(payload, 'errorCode')
      const outcome =
        success === null ? '' : success ? '结果成功' : `结果失败${errorCode ? `（${errorCode}）` : ''}`
      return {
        description:
          joinParts([toolId ? `工具 ${toolId}` : '', outcome, content ? truncateText(content, 200) : '']) ||
          '工具结果',
        status: success === null ? undefined : success ? 'SUCCEEDED' : 'FAILED',
        meta: callIdMeta(payload),
      }
    }
    case 'EVIDENCE_REFERENCE': {
      const index = numberOf(payload, 'index')
      const evidence = payload.evidence
      return {
        description:
          joinParts([
            textOf(payload, 'toolId') ? `工具 ${textOf(payload, 'toolId')}` : '',
            index !== null ? `证据 #${index + 1}` : '证据引用',
            evidence !== undefined && evidence !== null
              ? truncateText(formatInlineValue(evidence), 200)
              : '',
          ]) || '证据引用',
        meta: callIdMeta(payload),
      }
    }
    case 'APPROVAL_WAITING': {
      return {
        description:
          joinParts([
            textOf(payload, 'toolId') ? `工具 ${textOf(payload, 'toolId')}` : '',
            textOf(payload, 'approvalTaskId') ? `审批任务 ${textOf(payload, 'approvalTaskId')}` : '',
            textOf(payload, 'status') ? `状态 ${textOf(payload, 'status')}` : '',
          ]) || '等待人工审批',
        status: 'PENDING',
        meta: callIdMeta(payload),
      }
    }
    case 'APPROVAL_RESOLVED': {
      return {
        description:
          joinParts([
            textOf(payload, 'approvalTaskId') ? `审批任务 ${textOf(payload, 'approvalTaskId')}` : '',
            textOf(payload, 'status') ? `结果 ${textOf(payload, 'status')}` : '',
            textOf(payload, 'approver') ? `审批人 ${textOf(payload, 'approver')}` : '',
          ]) || '审批已处理',
        status: textOf(payload, 'status') || 'APPROVED',
        meta: callIdMeta(payload),
      }
    }
    case 'CONCLUSION': {
      const conclusion = textOf(payload, 'conclusion')
      const iteration = numberOf(payload, 'iteration')
      const totalTokens = numberOf(payload, 'totalTokens')
      return {
        description: joinParts([
          conclusion ? `结论：${truncateText(conclusion, 300)}` : '已形成结论',
          iteration !== null ? `第 ${iteration} 轮` : '',
          totalTokens !== null ? `累计 Token ${totalTokens}` : '',
        ]),
        status: 'COMPLETED',
      }
    }
    case 'ERROR': {
      const stage = textOf(payload, 'stage')
      const errorCode = textOf(payload, 'errorCode')
      const message = textOf(payload, 'message')
      const attempt = numberOf(payload, 'attempt')
      const maxAttempts = numberOf(payload, 'maxAttempts')
      const retryable = booleanOf(payload, 'retryable')
      const willRetry = booleanOf(payload, 'willRetry')
      return {
        description:
          joinParts([
            stage ? `阶段 ${stage}` : '',
            errorCode ? `错误 ${errorCode}` : '',
            message ? truncateText(message, 200) : '',
            attempt !== null ? `尝试 ${attempt}${maxAttempts !== null ? `/${maxAttempts}` : ''}` : '',
            retryable === true ? '可重试' : retryable === false ? '不可重试' : '',
            willRetry === true ? '将重试' : willRetry === false ? '不重试' : '',
          ]) || '执行错误',
        status: 'FAILED',
      }
    }
    case 'EXECUTION_FINISHED': {
      const status = textOf(payload, 'status')
      const terminationReason = textOf(payload, 'terminationReason')
      const iterations = numberOf(payload, 'iterations')
      const totalTokens = numberOf(payload, 'totalTokens')
      const elapsedMs = numberOf(payload, 'elapsedMs')
      const errorCode = textOf(payload, 'errorCode')
      return {
        description:
          joinParts([
            status ? `状态 ${status}` : '',
            terminationReason ? `终止原因 ${terminationReason}` : '',
            iterations !== null ? `迭代 ${iterations} 轮` : '',
            totalTokens !== null ? `Token ${totalTokens}` : '',
            elapsedMs !== null ? `耗时 ${elapsedMs} ms` : '',
            errorCode ? `错误码 ${errorCode}` : '',
          ]) || '执行完成',
        status: status || 'COMPLETED',
      }
    }
    default:
      return { description: truncateText(formatInlineValue(payload), 240) }
  }
}

function buildTimelineEntry(event: AgentEventDto): TimelineEntry {
  const payload = isRecord(event.payload) ? event.payload : {}
  const type = event.type || 'UNKNOWN'
  const described = describeEventPayload(type, payload)
  return {
    id: `${event.executionId}:${event.seq}`,
    seq: event.seq,
    type,
    timestamp: event.timestamp,
    title: EVENT_TITLES[type] ?? type,
    description: described.description,
    status: described.status,
    payload: event.payload,
    meta: described.meta,
  }
}

const timelineEntries = computed<TimelineEntry[]>(() =>
  agentStore.events.map((event) => buildTimelineEntry(event)),
)
const timelineLoading = computed(
  () =>
    agentStore.events.length === 0 &&
    (agentStore.eventsLoading || (agentStore.executionLoading && hasActiveExecution.value)),
)
const timelineEmptyText = computed(() =>
  hasActiveExecution.value
    ? '暂无事件；执行进行中或可通过"从头重放 / 断点续传"重新接收事件流'
    : '尚未选择执行记录，请提交执行或从历史执行列表选择后重放事件流',
)

// ---------------------------------------------------------------------------
// SSE 客户端管理
// ---------------------------------------------------------------------------

function resetSseState(): void {
  ssePhase.value = 'idle'
  sseTargetExecutionId.value = null
  sseLastEventId.value = ''
  sseMaxSeq.value = 0
  sseDeliveredCount.value = 0
  sseAppendedCount.value = 0
  sseCloseReason.value = ''
  sseError.value = null
}

function detachSse(): void {
  sseGeneration += 1
  const handle = sseHandle
  sseHandle = null
  if (handle) {
    handle.close()
  }
}

/** 将 SSE 协议事件还原为领域 AgentEventDto（剔除协议注入元数据，保留原始载荷）。 */
function toAgentEventDto(targetId: string, event: SseEvent): AgentEventDto | null {
  const payload = isRecord(event.payload) ? event.payload : {}
  const payloadSeq =
    typeof payload.seq === 'number' && Number.isFinite(payload.seq) ? payload.seq : undefined
  const seq = event.seq ?? payloadSeq
  if (seq === undefined || !Number.isSafeInteger(seq) || seq <= 0) {
    return null
  }
  const internalType = asText(payload.internalType)
  const type =
    internalType || EXTERNAL_TO_INTERNAL_EVENT_TYPE[event.event] || event.event || 'UNKNOWN'
  const timestampMillis = payload.timestampMillis
  const timestamp =
    typeof timestampMillis === 'number' && Number.isFinite(timestampMillis)
      ? new Date(timestampMillis).toISOString()
      : new Date().toISOString()
  const cleanPayload: JsonObject = {}
  for (const [key, value] of Object.entries(payload)) {
    if (!INJECTED_PAYLOAD_KEYS.has(key)) {
      cleanPayload[key] = value
    }
  }
  const sessionId = asText(payload.sessionId)
  const traceId = asText(payload.traceId)
  const dto: AgentEventDto = {
    seq,
    executionId: asText(payload.executionId) || targetId,
    tenantId: asText(payload.tenantId),
    agentId: asText(payload.agentId),
    type,
    timestamp,
    payload: cleanPayload,
  }
  if (sessionId) {
    dto.sessionId = sessionId
  }
  if (traceId) {
    dto.traceId = traceId
  }
  return dto
}

async function syncAfterStream(executionId: string, generation: number): Promise<void> {
  const pending = pendingSubmitPromise
  if (pending) {
    const result = await pending
    if (generation !== sseGeneration) {
      return
    }
    if (!result) {
      return
    }
  }
  if (generation !== sseGeneration) {
    return
  }
  if (agentStore.selectedExecutionId !== executionId) {
    return
  }
  await agentStore.loadExecution(executionId)
  if (generation !== sseGeneration) {
    return
  }
  await agentStore.loadExecutions()
}

function startSseStream(executionId: string, lastEventId: string | null): void {
  const id = executionId.trim()
  if (!id) {
    return
  }
  detachSse()
  const generation = sseGeneration
  const initialLastEventId = (lastEventId ?? '').trim()
  sseTargetExecutionId.value = id
  ssePhase.value = 'connecting'
  sseLastEventId.value = initialLastEventId
  sseMaxSeq.value = parseEventSeq(initialLastEventId || undefined) ?? 0
  sseDeliveredCount.value = 0
  sseAppendedCount.value = 0
  sseCloseReason.value = ''
  sseError.value = null

  const handle = createSseClient({
    url: `/api/protocol/sse/${encodeURIComponent(id)}`,
    ...(initialLastEventId ? { lastEventId: initialLastEventId } : {}),
    onOpen: () => {
      if (generation !== sseGeneration) {
        return
      }
      ssePhase.value = 'streaming'
    },
    onEvent: (event) => {
      if (generation !== sseGeneration) {
        return
      }
      sseDeliveredCount.value += 1
      if (event.id) {
        sseLastEventId.value = event.id
      }
      if (typeof event.seq === 'number') {
        sseMaxSeq.value = Math.max(sseMaxSeq.value, event.seq)
      }
      const dto = toAgentEventDto(id, event)
      if (!dto) {
        return
      }
      const beforeCount = agentStore.events.length
      agentStore.appendEvent(id, dto)
      if (agentStore.events.length > beforeCount) {
        sseAppendedCount.value += 1
      }
    },
    onError: (error) => {
      if (generation !== sseGeneration) {
        return
      }
      sseError.value = error
      ssePhase.value = 'error'
      sseCloseReason.value = 'error'
    },
    onClose: (info) => {
      if (generation !== sseGeneration) {
        return
      }
      sseHandle = null
      sseCloseReason.value = info.reason
      if (typeof info.maxSeenSeq === 'number') {
        sseMaxSeq.value = Math.max(sseMaxSeq.value, info.maxSeenSeq)
      }
      if (info.lastEventId) {
        sseLastEventId.value = info.lastEventId
      }
      if (info.reason === 'error') {
        if (!sseError.value && info.error) {
          sseError.value = info.error
        }
        ssePhase.value = 'error'
        return
      }
      if (info.reason === 'closed') {
        ssePhase.value = 'closed'
        return
      }
      ssePhase.value = 'closed'
      void syncAfterStream(id, generation)
    },
  })
  if (generation === sseGeneration) {
    sseHandle = handle
  } else {
    handle.close()
  }
}

function handleDisconnectSse(): void {
  if (!sseTargetExecutionId.value) {
    return
  }
  detachSse()
  if (ssePhase.value === 'connecting' || ssePhase.value === 'streaming') {
    ssePhase.value = 'closed'
    sseCloseReason.value = 'closed'
  }
}

function handleReplayFromStart(): void {
  const id = currentExecutionId.value
  if (!id) {
    return
  }
  sseControlError.value = ''
  agentStore.resetEvents()
  startSseStream(id, null)
}

function handleResumeSse(): void {
  const id = currentExecutionId.value
  if (!id) {
    return
  }
  sseControlError.value = ''
  const raw = String(resumeSeqInput.value ?? '').trim()
  let seq = agentStore.maxSeq
  if (raw !== '') {
    if (!/^\d+$/.test(raw)) {
      sseControlError.value = '续传起点 seq 必须为非负整数'
      return
    }
    seq = Number(raw)
    if (!Number.isSafeInteger(seq) || seq < 0) {
      sseControlError.value = '续传起点 seq 必须为非负整数'
      return
    }
  }
  startSseStream(id, `${id}:${seq}`)
}

function handleRetrySse(): void {
  const id = sseTargetExecutionId.value ?? agentStore.selectedExecutionId
  if (!id) {
    return
  }
  sseControlError.value = ''
  const lastEventId = sseLastEventId.value.trim() || null
  startSseStream(id, lastEventId)
}

// ---------------------------------------------------------------------------
// 表单动作
// ---------------------------------------------------------------------------

function applyAgentDefaults(agent: AgentDto | null): void {
  form.maxIterations = agent ? String(agent.maxIterations) : ''
  form.tokenBudget = agent ? String(agent.tokenBudget) : ''
  form.timeoutMs = agent ? String(agent.timeoutMs) : ''
}

function applyDefaultAgent(): void {
  const list = agentStore.agents
  if (list.length === 0) {
    form.agentId = ''
    lastAppliedAgentId.value = ''
    return
  }
  const existing = list.find((agent) => agent.agentId === form.agentId)
  if (existing) {
    if (lastAppliedAgentId.value === '') {
      lastAppliedAgentId.value = existing.agentId
    }
    return
  }
  const nextId = pickDefaultAgentId(list)
  const nextAgent = list.find((agent) => agent.agentId === nextId) ?? null
  form.agentId = nextId
  lastAppliedAgentId.value = nextId
  applyAgentDefaults(nextAgent)
}

function resetForm(): void {
  form.agentId = ''
  form.input = ''
  form.maxIterations = ''
  form.tokenBudget = ''
  form.timeoutMs = ''
  formError.value = ''
  lastAppliedAgentId.value = ''
}

function handleAgentChange(): void {
  const agent = agentStore.agents.find((item) => item.agentId === form.agentId) ?? null
  lastAppliedAgentId.value = form.agentId
  applyAgentDefaults(agent)
  formError.value = ''
}

function handleApplyPreset(value: string): void {
  form.input = value
  formError.value = ''
}

function handleResetFormInput(): void {
  form.input = ''
  formError.value = ''
}

async function refreshAll(): Promise<void> {
  await Promise.all([agentStore.loadAgents(), agentStore.loadExecutions()])
  applyDefaultAgent()
}

async function handleRefreshAll(): Promise<void> {
  await refreshAll()
}

async function handleRetryAgents(): Promise<void> {
  await agentStore.loadAgents()
  applyDefaultAgent()
}

async function handleRefreshExecutions(): Promise<void> {
  await agentStore.loadExecutions()
}

async function handleSubmit(): Promise<void> {
  formError.value = ''
  const agentId = form.agentId.trim()
  const input = form.input.trim()
  if (!agentId) {
    formError.value = '请先选择 Agent'
    return
  }
  if (!input) {
    formError.value = '执行输入不能为空'
    return
  }
  const maxIterations = parsePositiveField(form.maxIterations, '最大迭代次数 maxIterations')
  if (maxIterations.error) {
    formError.value = maxIterations.error
    return
  }
  const tokenBudget = parsePositiveField(form.tokenBudget, 'Token 预算 tokenBudget')
  if (tokenBudget.error) {
    formError.value = tokenBudget.error
    return
  }
  const timeoutMs = parsePositiveField(form.timeoutMs, '超时时间 timeoutMs')
  if (timeoutMs.error) {
    formError.value = timeoutMs.error
    return
  }

  const executionId = generateExecutionId()
  const request: AgentExecutionRequest = { agentId, input, executionId }
  if (maxIterations.value !== undefined) {
    request.maxIterations = maxIterations.value
  }
  if (tokenBudget.value !== undefined) {
    request.tokenBudget = tokenBudget.value
  }
  if (timeoutMs.value !== undefined) {
    request.timeoutMs = timeoutMs.value
  }
  if (modelConfigsStore.selectedLogicalModel) {
    request.logicalModel = modelConfigsStore.selectedLogicalModel
  }

  // 先切到新的 executionId 并预连 SSE，再提交 POST：保证早期事件不被旧选中丢弃、也不遗漏
  detachSse()
  resetSseState()
  rawEventSelection.value = 'all'
  resumeSeqInput.value = ''
  sseControlError.value = ''
  agentStore.selectExecution(executionId)
  startSseStream(executionId, null)

  submitting.value = true
  const promise = agentStore.submitExecution(request)
  pendingSubmitPromise = promise
  let result: AgentExecutionDto | undefined
  try {
    result = await promise
  } finally {
    if (pendingSubmitPromise === promise) {
      pendingSubmitPromise = null
    }
    submitting.value = false
  }
  if (!result) {
    if (sseTargetExecutionId.value === executionId) {
      handleDisconnectSse()
    }
    if (agentStore.selectedExecutionId === executionId) {
      agentStore.selectExecution(null)
    }
    resetSseState()
  }
}

// ---------------------------------------------------------------------------
// 历史执行与检查器动作
// ---------------------------------------------------------------------------

async function handleSelectHistory(executionId: string): Promise<void> {
  const id = executionId.trim()
  if (!id) {
    return
  }
  detachSse()
  resetSseState()
  rawEventSelection.value = 'all'
  resumeSeqInput.value = ''
  sseControlError.value = ''
  agentStore.selectExecution(id)
  await agentStore.loadExecution(id)
}

async function handleRefreshExecution(): Promise<void> {
  const id = currentExecutionId.value
  if (!id) {
    return
  }
  await agentStore.loadExecution(id)
}

async function handleRetryExecution(): Promise<void> {
  const id = currentExecutionId.value
  if (!id) {
    return
  }
  await agentStore.loadExecution(id)
}

// ---------------------------------------------------------------------------
// 生命周期
// ---------------------------------------------------------------------------

watch(
  () => contextStore.version,
  () => {
    void handleContextChange()
  },
)

async function handleContextChange(): Promise<void> {
  detachSse()
  pendingSubmitPromise = null
  submitting.value = false
  resetSseState()
  rawEventSelection.value = 'all'
  resumeSeqInput.value = ''
  sseControlError.value = ''
  resetForm()
  agentStore.reset()
  await refreshAll()
}

onMounted(() => {
  void refreshAll()
})

onBeforeUnmount(() => {
  detachSse()
  pendingSubmitPromise = null
})
</script>

<template>
  <section class="agent-panel">
    <header class="view-header">
      <div>
        <h2>Agent 执行</h2>
        <p>
          选择 Agent 提交执行，实时接收 SSE 事件流，并在执行检查器中查看状态、终止原因、结论、迭代/Token、轨迹步骤与原始事件
          JSON。
        </p>
      </div>
      <div class="view-actions">
        <button type="button" class="btn" :disabled="refreshing" @click="handleRefreshAll">
          {{ refreshing ? '刷新中…' : '刷新 Agent 与历史' }}
        </button>
      </div>
    </header>

    <div class="agent-layout">
      <div class="agent-column agent-column--left">
        <section class="panel">
          <header class="panel-header">
            <h3>执行表单</h3>
            <span class="panel-hint">预生成 executionId 先连 SSE 再提交，避免丢失早期事件</span>
          </header>
          <StatePanel
            :loading="agentsLoadingState"
            :error="agentsBlockError"
            :empty="agentOptions.length === 0"
            error-title="Agent 目录加载失败"
            loading-text="正在加载 Agent 目录…"
            empty-text="暂无可用 Agent，请先初始化演示数据或确认后端已启动"
            @retry="handleRetryAgents"
          >
            <form class="exec-form" @submit.prevent="handleSubmit">
              <label class="field">
                <span class="field-label">Agent</span>
                <select
                  v-model="form.agentId"
                  class="input"
                  data-testid="agent-select"
                  @change="handleAgentChange"
                >
                  <option v-for="agent in agentOptions" :key="agent.agentId" :value="agent.agentId">
                    {{ agent.name }}（{{ agent.agentId }}）{{ agent.enabled ? '' : ' · 已停用' }}
                  </option>
                </select>
              </label>
              <div v-if="agentSummary" class="agent-summary">
                <p v-if="agentSummary.description" class="agent-desc">{{ agentSummary.description }}</p>
                <div class="chip-row">
                  <span v-if="agentSummary.logicalModel" class="chip">
                    模型 {{ agentSummary.logicalModel }}
                  </span>
                  <span v-for="tool in agentSummary.tools" :key="tool" class="chip chip--mono">
                    {{ tool }}
                  </span>
                  <span v-for="domain in agentSummary.skillDomains" :key="domain" class="chip">
                    技能 {{ domain }}
                  </span>
                </div>
              </div>
              <label class="field">
                <span class="field-label">执行输入 input</span>
                <textarea
                  v-model="form.input"
                  class="input textarea"
                  rows="4"
                  data-testid="input-textarea"
                  placeholder="输入执行指令，例如：多轮自主执行：生成季度经营报告"
                ></textarea>
              </label>
              <div class="preset-row">
                <span class="field-label">预置输入</span>
                <div class="preset-buttons">
                  <button
                    v-for="preset in INPUT_PRESETS"
                    :key="preset.value"
                    type="button"
                    class="btn btn--ghost btn--sm"
                    @click="handleApplyPreset(preset.value)"
                  >
                    {{ preset.label }}
                  </button>
                </div>
              </div>
              <div class="input-picker-row">
                <span class="field-hint">模型选择：未选择时使用 Agent 默认模型</span>
                <ModelPicker />
              </div>
              <div class="field-grid">
                <label class="field">
                  <span class="field-label">最大迭代 maxIterations</span>
                  <input v-model="form.maxIterations" type="number" min="1" step="1" class="input" />
                </label>
                <label class="field">
                  <span class="field-label">Token 预算 tokenBudget</span>
                  <input v-model="form.tokenBudget" type="number" min="1" step="1" class="input" />
                </label>
                <label class="field">
                  <span class="field-label">超时（ms）timeoutMs</span>
                  <input v-model="form.timeoutMs" type="number" min="1" step="1" class="input" />
                </label>
              </div>
              <p class="field-hint">数值留空则使用 Agent 默认值；填写时必须为正整数。</p>
              <div v-if="formError" class="inline-warning" role="alert">{{ formError }}</div>
              <div class="form-actions">
                <button type="button" class="btn btn--primary" :disabled="submitting" @click="handleSubmit">
                  {{ submitting ? '提交执行中…' : '提交执行' }}
                </button>
                <button
                  type="button"
                  class="btn btn--ghost"
                  :disabled="submitting"
                  @click="handleResetFormInput"
                >
                  清空输入
                </button>
                <span v-if="submitting" class="panel-hint" role="status">
                  执行进行中，SSE 事件将实时追加到时间线…
                </span>
              </div>
            </form>
          </StatePanel>
          <StatePanel
            v-if="submitError"
            :error="submitError"
            error-title="提交执行失败"
            :show-retry="false"
            compact
          />
        </section>

        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>历史执行</h3>
              <span class="panel-hint">共 {{ historyView.length }} 条</span>
            </div>
            <div class="panel-actions">
              <button
                type="button"
                class="btn btn--ghost btn--sm"
                :disabled="agentStore.executionsLoading"
                @click="handleRefreshExecutions"
              >
                {{ agentStore.executionsLoading ? '刷新中…' : '刷新历史' }}
              </button>
            </div>
          </header>
          <StatePanel
            :loading="executionsLoadingState"
            :error="executionsBlockError"
            :empty="historyView.length === 0"
            error-title="历史执行加载失败"
            loading-text="正在加载历史执行…"
            empty-text="暂无执行记录，提交一次执行或先初始化演示数据"
            @retry="handleRefreshExecutions"
          >
            <div class="history-list">
              <button
                v-for="item in historyView"
                :key="item.executionId"
                type="button"
                class="history-item"
                :class="{ 'is-active': item.active }"
                :data-execution-id="item.executionId"
                @click="handleSelectHistory(item.executionId)"
              >
                <div class="history-head">
                  <StatusTag :status="item.status" size="sm" />
                  <code class="history-id">{{ item.executionId }}</code>
                </div>
                <div class="history-sub">
                  {{ item.agentId }} · {{ item.iterations }} 轮 · {{ item.totalTokens }} Token
                </div>
                <div v-if="item.conclusion || item.terminationReason" class="history-desc">
                  {{ item.conclusion || item.terminationReason }}
                </div>
                <div class="history-meta">{{ item.startedAtText }} · {{ item.eventCountText }}</div>
              </button>
            </div>
          </StatePanel>
        </section>
      </div>

      <div class="agent-column agent-column--middle">
        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>事件时间线</h3>
              <StatusTag :status="ssePhase" :label="ssePhaseLabel" :tone="ssePhaseTone" size="sm" />
              <span class="panel-hint">当前执行：{{ currentExecutionHint }}</span>
            </div>
            <span class="panel-hint">
              已加载 {{ agentStore.events.length }} 条 · 最大 seq #{{ agentStore.maxSeq }}
            </span>
          </header>

          <div class="sse-console">
            <div class="sse-meta">
              <span>Last-Event-ID：<code class="inline-code">{{ sseLastEventIdText }}</code></span>
              <span>已接收帧 <strong>{{ sseDeliveredCount }}</strong></span>
              <span>已追加 <strong>{{ sseAppendedCount }}</strong> 条（去重）</span>
              <span>SSE 最大 seq <strong>#{{ sseMaxSeq }}</strong></span>
              <span>关闭原因：{{ sseCloseReasonText }}</span>
            </div>
            <div class="sse-controls">
              <button
                type="button"
                class="btn btn--ghost btn--sm"
                :disabled="!sseActive"
                @click="handleDisconnectSse"
              >
                断开 SSE
              </button>
              <button
                type="button"
                class="btn btn--sm"
                :disabled="!hasActiveExecution"
                @click="handleReplayFromStart"
              >
                从头重放
              </button>
              <button
                type="button"
                class="btn btn--sm"
                :disabled="!hasActiveExecution || agentStore.executionLoading"
                @click="handleRefreshExecution"
              >
                刷新执行详情
              </button>
              <span class="resume-group">
                <label class="resume-label" for="agent-resume-seq">续传起点 seq</label>
                <input
                  id="agent-resume-seq"
                  v-model="resumeSeqInput"
                  type="number"
                  min="0"
                  step="1"
                  class="input resume-input"
                  :placeholder="resumePlaceholder"
                  :disabled="!hasActiveExecution"
                />
                <button
                  type="button"
                  class="btn btn--sm"
                  :disabled="!hasActiveExecution"
                  @click="handleResumeSse"
                >
                  断点续传
                </button>
              </span>
            </div>
            <p class="field-hint">{{ resumeHint }}</p>
            <div v-if="sseControlError" class="inline-warning" role="alert">{{ sseControlError }}</div>
          </div>

          <StatePanel
            v-if="sseError"
            :error="sseError"
            error-title="SSE 连接失败"
            compact
            @retry="handleRetrySse"
          />
          <StatePanel
            v-if="eventsError"
            :error="eventsError"
            error-title="事件加载失败"
            compact
            @retry="handleRefreshExecution"
          />

          <EventTimeline
            :entries="timelineEntries"
            :loading="timelineLoading"
            :empty-text="timelineEmptyText"
            :max-height="620"
          />
        </section>
      </div>

      <div class="agent-column agent-column--right">
        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>执行检查器</h3>
              <StatusTag v-if="inspectorView" :status="inspectorView.status" size="sm" />
              <StatusTag
                v-if="inspectorView && inspectorView.errorCode"
                :status="inspectorView.errorCode"
                tone="danger"
                size="sm"
              />
            </div>
            <span v-if="inspectorView" class="panel-hint">
              {{ inspectorView.iterations }} 轮 · {{ inspectorView.totalTokens }} Token
            </span>
          </header>

          <StatePanel
            v-if="inspectorRefreshError"
            :error="inspectorRefreshError"
            error-title="执行详情刷新失败"
            compact
            @retry="handleRefreshExecution"
          />

          <StatePanel v-if="inspectorLoading" loading loading-text="正在加载执行详情…" />
          <StatePanel
            v-else-if="inspectorError"
            :error="inspectorError"
            error-title="执行详情加载失败"
            @retry="handleRetryExecution"
          />
          <div v-else-if="inspectorView" class="inspector">
            <div class="inspector-top">
              <code class="inspector-id">{{ inspectorView.executionId }}</code>
              <span class="panel-hint">Agent {{ inspectorView.agentId }}</span>
            </div>

            <section class="inspector-block">
              <span class="block-label">终止原因 terminationReason</span>
              <p class="block-text">{{ inspectorView.terminationReason || '—' }}</p>
            </section>
            <section class="inspector-block inspector-block--conclusion">
              <span class="block-label">结论 conclusion</span>
              <p class="block-text">{{ inspectorView.conclusion || '—' }}</p>
            </section>
            <section
              v-if="inspectorView.errorCode || inspectorView.errorMessage"
              class="inspector-block inspector-block--error"
            >
              <span class="block-label">错误 error</span>
              <p class="block-text">
                <code v-if="inspectorView.errorCode" class="inline-code">
                  {{ inspectorView.errorCode }}
                </code>
                <span v-if="inspectorView.errorMessage"> {{ inspectorView.errorMessage }}</span>
              </p>
            </section>

            <h4 class="sub-title">执行指标</h4>
            <KeyValueList :items="inspectorView.items" :columns="2" />

            <h4 class="sub-title">轨迹步骤 trace（{{ inspectorView.traceSteps.length }} 步）</h4>
            <div v-if="inspectorView.traceSteps.length > 0" class="trace-list">
              <article v-for="step in inspectorView.traceSteps" :key="step.key" class="trace-step">
                <header class="trace-head">
                  <span class="trace-iteration">第 {{ step.iteration }} 轮</span>
                  <code class="trace-phase">{{ step.phase }}</code>
                  <StatusTag :status="step.successStatus" size="sm" />
                </header>
                <p class="trace-summary">{{ step.summary || '—' }}</p>
                <details class="trace-detail">
                  <summary>查看步骤详情 detail</summary>
                  <JsonViewer :value="step.detail" :max-height="180" compact />
                </details>
              </article>
            </div>
            <p v-else class="panel-placeholder">暂无轨迹步骤</p>

            <div class="raw-events">
              <div class="raw-head">
                <h4 class="sub-title">原始事件 JSON</h4>
                <select v-model="rawEventSelection" class="input raw-select" data-testid="raw-event-select">
                  <option value="all">全部事件（{{ agentStore.events.length }} 条）</option>
                  <option v-for="event in agentStore.events" :key="event.seq" :value="String(event.seq)">
                    #{{ event.seq }} {{ event.type }}
                  </option>
                </select>
              </div>
              <JsonViewer :value="rawEventValue" :title="rawEventTitle" :max-height="360" />
            </div>
          </div>
          <StatePanel v-else empty :empty-text="inspectorEmptyText" />
        </section>
      </div>
    </div>
  </section>
</template>

<style scoped>
.agent-panel {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.view-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
}

.view-header h2 {
  margin: 0;
  font-size: 18px;
  color: var(--harness-text);
}

.view-header p {
  margin: 4px 0 0;
  font-size: 13px;
  color: var(--harness-text-muted);
}

.view-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 6px 12px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #ffffff;
  color: var(--harness-text);
  font-size: 13px;
  line-height: 1.4;
  cursor: pointer;
  white-space: nowrap;
}

.btn:hover:not(:disabled) {
  border-color: #b8c2d3;
  background: #f8fafc;
}

.btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.btn--primary {
  border-color: var(--harness-primary);
  background: var(--harness-primary);
  color: #ffffff;
}

.btn--primary:hover:not(:disabled) {
  border-color: #1d4ed8;
  background: #1d4ed8;
}

.btn--ghost {
  background: transparent;
}

.btn--sm {
  padding: 4px 8px;
  font-size: 12px;
}

.agent-layout {
  display: grid;
  grid-template-columns: minmax(280px, 340px) minmax(0, 1fr) minmax(320px, 420px);
  gap: 16px;
  align-items: start;
}

.agent-column {
  display: flex;
  flex-direction: column;
  gap: 16px;
  min-width: 0;
}

.panel {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 16px;
  border: 1px solid var(--harness-border);
  border-radius: var(--harness-radius);
  background: var(--harness-surface);
  min-width: 0;
}

.panel-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.panel-title-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.panel-header h3 {
  margin: 0;
  font-size: 15px;
  color: var(--harness-text);
}

.panel-hint {
  font-size: 12px;
  color: var(--harness-text-muted);
  word-break: break-word;
}

.panel-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.panel-placeholder {
  margin: 0;
  font-size: 13px;
  color: var(--harness-text-muted);
}

.inline-warning {
  padding: 8px 12px;
  border: 1px solid #fde68a;
  border-radius: 6px;
  background: #fffbeb;
  color: #b45309;
  font-size: 13px;
  line-height: 1.5;
}

.inline-code {
  padding: 1px 6px;
  border: 1px solid var(--harness-border);
  border-radius: 4px;
  background: #f8fafc;
  font-family: var(--harness-font-mono);
  font-size: 12px;
  word-break: break-all;
}

.sub-title {
  margin: 8px 0 0;
  font-size: 13px;
  color: var(--harness-text);
}

.exec-form {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.field-label {
  font-size: 12px;
  color: var(--harness-text-muted);
}

.field-hint {
  margin: 0;
  font-size: 12px;
  color: var(--harness-text-muted);
  word-break: break-word;
}

.input {
  width: 100%;
  padding: 6px 8px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #ffffff;
  color: var(--harness-text);
  font-size: 13px;
  line-height: 1.45;
  min-width: 0;
}

.input:focus {
  outline: none;
  border-color: var(--harness-primary);
  box-shadow: 0 0 0 2px rgba(37, 99, 235, 0.15);
}

.input:disabled {
  background: #f8fafc;
  color: var(--harness-text-muted);
  cursor: not-allowed;
}

.textarea {
  resize: vertical;
  min-height: 88px;
  font-family: inherit;
}

.agent-summary {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px 10px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #f8fafc;
}

.agent-desc {
  margin: 0;
  font-size: 12px;
  color: var(--harness-text);
}

.chip-row {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.chip {
  padding: 1px 7px;
  border: 1px solid var(--harness-border);
  border-radius: 999px;
  background: #ffffff;
  color: var(--harness-text-muted);
  font-size: 11px;
  line-height: 1.6;
}

.chip--mono {
  font-family: var(--harness-font-mono);
}

.preset-row {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.preset-buttons {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.field-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(110px, 1fr));
  gap: 8px;
}

.form-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.input-picker-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.history-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: 520px;
  overflow: auto;
  padding-right: 2px;
}

.history-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
  width: 100%;
  padding: 10px;
  border: 1px solid var(--harness-border);
  border-radius: 8px;
  background: #ffffff;
  text-align: left;
  cursor: pointer;
}

.history-item:hover {
  border-color: #b8c2d3;
  background: #f8fafc;
}

.history-item.is-active {
  border-color: var(--harness-primary);
  box-shadow: 0 0 0 2px rgba(37, 99, 235, 0.15);
}

.history-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.history-id {
  font-family: var(--harness-font-mono);
  font-size: 11px;
  color: var(--harness-text);
  word-break: break-all;
}

.history-sub {
  font-size: 12px;
  color: var(--harness-text);
  word-break: break-word;
}

.history-desc {
  font-size: 12px;
  color: var(--harness-text-muted);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  word-break: break-word;
}

.history-meta {
  font-size: 11px;
  color: var(--harness-text-muted);
  font-family: var(--harness-font-mono);
}

.sse-console {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 12px;
  border: 1px solid var(--harness-border);
  border-radius: 8px;
  background: #f8fafc;
}

.sse-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 14px;
  font-size: 12px;
  color: var(--harness-text-muted);
  word-break: break-word;
}

.sse-meta strong {
  color: var(--harness-text);
  font-family: var(--harness-font-mono);
  font-weight: 600;
}

.sse-controls {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.resume-group {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.resume-label {
  font-size: 12px;
  color: var(--harness-text-muted);
}

.resume-input {
  width: 112px;
}

.inspector {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-width: 0;
}

.inspector-top {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.inspector-id {
  font-family: var(--harness-font-mono);
  font-size: 12px;
  color: var(--harness-text);
  word-break: break-all;
}

.inspector-block {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 8px 10px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #f8fafc;
}

.inspector-block--conclusion {
  border-color: #bfdbfe;
  background: #eff6ff;
}

.inspector-block--error {
  border-color: #fecaca;
  background: #fef2f2;
}

.block-label {
  font-size: 11px;
  color: var(--harness-text-muted);
}

.block-text {
  margin: 0;
  font-size: 13px;
  color: var(--harness-text);
  white-space: pre-wrap;
  word-break: break-word;
}

.trace-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.trace-step {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 8px 10px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #ffffff;
}

.trace-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.trace-iteration {
  font-size: 12px;
  font-weight: 600;
  color: var(--harness-text);
}

.trace-phase {
  padding: 1px 6px;
  border-radius: 4px;
  background: #f1f5f9;
  color: #475569;
  font-family: var(--harness-font-mono);
  font-size: 11px;
  line-height: 1.5;
}

.trace-summary {
  margin: 0;
  font-size: 12px;
  color: var(--harness-text);
  word-break: break-word;
}

.trace-detail summary {
  cursor: pointer;
  font-size: 12px;
  color: var(--harness-primary);
  user-select: none;
}

.trace-detail :deep(.json-viewer) {
  margin-top: 6px;
}

.raw-events {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 4px;
}

.raw-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.raw-head .sub-title {
  margin: 0;
}

.raw-select {
  width: auto;
  max-width: 100%;
  flex: 1 1 160px;
}

@media (max-width: 1280px) {
  .agent-layout {
    grid-template-columns: minmax(260px, 320px) minmax(0, 1fr);
  }

  .agent-column--right {
    grid-column: 1 / -1;
  }
}

@media (max-width: 860px) {
  .agent-layout {
    grid-template-columns: 1fr;
  }

  .agent-column--right {
    grid-column: auto;
  }
}
</style>

