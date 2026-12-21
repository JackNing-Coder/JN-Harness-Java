<script setup lang="ts">
/**
 * 协议适配面板：协议总览与 SSE 连接统计、MCP JSON-RPC 请求编辑与单帧 SSE 调用、
 * A2A Agent 卡片/任务/链式协同、AG-UI 运行创建与事件流审批命令，
 * 以及通用 SSE 断线续传演示（主动断开后以 Last-Event-ID 续传并校验 seq 连续性）。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import EventTimeline from '../components/common/EventTimeline.vue'
import JsonViewer from '../components/common/JsonViewer.vue'
import KeyValueList from '../components/common/KeyValueList.vue'
import StatePanel from '../components/common/StatePanel.vue'
import StatusTag from '../components/common/StatusTag.vue'
import {
  formatInlineValue,
  formatTimestamp,
  type KeyValueItem,
  type StatusTone,
  type TimelineEntry,
} from '../components/common/types'
import { listAgentExecutions } from '../api/console'
import { normalizeApiError, type HarnessApiError } from '../api/http'
import {
  agUiCommandsEndpoint,
  agUiEventStreamEndpoint,
  agUiEventsEndpoint,
  buildMcpToolsCallRequest,
  buildMcpToolsListRequest,
  createAgUiEventStream,
  createProtocolSseClient,
  protocolSseEndpoint,
  type McpRequestOptions,
} from '../api/protocol'
import {
  parseEventSeq,
  type SseClientHandle,
  type SseCloseReason,
  type SseEvent,
} from '../api/sse'
import type {
  A2AAgentCard,
  AgentExecutionSummaryDto,
  AgUiCommandRequest,
  AgUiStartRunRequest,
  ConsoleScenarioDto,
  JsonObject,
  McpJsonRpcRequest,
} from '../api/types'
import { useContextStore } from '../stores/context'
import { useProtocolStore } from '../stores/protocol'

// ---------------------------------------------------------------------------
// 类型与常量
// ---------------------------------------------------------------------------

type StreamPhase = 'idle' | 'connecting' | 'streaming' | 'closed' | 'error'
type McpMode = 'list' | 'call' | 'raw'
type AgUiCommandKind = 'confirm-approval' | 'reject-approval' | 'interrupt'

interface AgUiStreamEvent {
  eventId: string
  type: string
  seq: number
  timestampMillis?: number
  data: JsonObject
  terminal: boolean
  source: 'history' | 'stream'
  rawData: string
}

interface SseResumeRow {
  key: string
  eventId: string
  type: string
  seq?: number
  terminal: boolean
  timestampMillis?: number
  internalType: string
  payload: unknown
  rawData: string
  round: number
}

interface SeqChip {
  key: string
  label: string
  tone: StatusTone
  title: string
}

interface PendingApprovalInfo {
  approvalTaskId: string
  callId: string
  toolId: string
  riskLevel: string
  reason: string
  seq: number
}

interface OverviewCard {
  label: string
  value: string
  sub: string
}

const MCP_ENDPOINT = '/api/protocol/mcp'
const DEFAULT_AGUI_AGENT = 'console-approval-agent'
const DEFAULT_AGUI_INPUT = '审批演示：为订单 ORD-2026-DEMO-001 发起退款审批'
const DEFAULT_A2A_CHAIN_INPUT = 'A2A 链式协同演示：解析测评材料并输出综合评分结论'

const PHASE_LABELS: Record<StreamPhase, string> = {
  idle: '未连接',
  connecting: '连接中',
  streaming: '实时接收中',
  closed: '已关闭',
  error: '连接失败',
}

const CLOSE_REASON_LABELS: Record<SseCloseReason, string> = {
  closed: '已主动断开',
  terminal: '终态事件结束',
  eof: '服务端流结束',
  error: '连接失败',
}

/** AG-UI 外部事件类型标题。 */
const AGUI_EVENT_TITLES: Record<string, string> = {
  'run.started': '运行开始',
  'step.planning': '规划步骤',
  'model.request': '模型请求',
  'text.delta': '文本增量',
  'tool.call': '工具调用',
  'tool.result': '工具结果',
  'evidence.reference': '证据引用',
  'approval.waiting': '等待人工审批',
  'approval.resolved': '审批已处理',
  'run.conclusion': '形成结论',
  'run.error': '运行错误',
  'run.finished': '运行结束',
}

/** 内部事件类型标题（通用 SSE 续传演示时间线使用）。 */
const INTERNAL_EVENT_TITLES: Record<string, string> = {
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

/** 外部事件类型到内部事件类型的回退映射（data 缺 internalType 时使用）。 */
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

// ---------------------------------------------------------------------------
// 通用辅助
// ---------------------------------------------------------------------------

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function asText(value: unknown): string {
  if (typeof value === 'string') {
    return value
  }
  if (typeof value === 'number' || typeof value === 'boolean') {
    return String(value)
  }
  return ''
}

function truncateText(value: string, max = 160): string {
  const text = value.trim()
  if (text.length <= max) {
    return text
  }
  return `${text.slice(0, max)}…`
}

function errorText(error: HarnessApiError | null | undefined): string {
  if (!error) {
    return ''
  }
  const code = error.errorCode ? `${error.errorCode}: ` : ''
  const trace = error.traceId ? `（traceId ${error.traceId}）` : ''
  return `${code}${error.message}${trace}`
}

function phaseLabel(phase: StreamPhase): string {
  return PHASE_LABELS[phase]
}

function closeReasonLabel(reason: SseCloseReason | ''): string {
  return reason ? CLOSE_REASON_LABELS[reason] : '—'
}

function parsePositiveInt(
  text: string | number | null | undefined,
  field: string,
): { value?: number; error?: string } {
  const raw = String(text ?? '').trim()
  if (raw === '') {
    return {}
  }
  if (!/^\d+$/.test(raw)) {
    return { error: `${field} 必须为正整数` }
  }
  const num = Number(raw)
  if (!Number.isSafeInteger(num) || num <= 0) {
    return { error: `${field} 必须为正整数` }
  }
  return { value: num }
}

function parseAutoDisconnect(
  text: string | number | null | undefined,
): { value: number; error?: string } {
  const raw = String(text ?? '').trim()
  if (raw === '') {
    return { value: 0 }
  }
  if (!/^\d+$/.test(raw)) {
    return { value: 0, error: '自动断开条数必须为非负整数（0 表示不自动断开）' }
  }
  const num = Number(raw)
  if (!Number.isSafeInteger(num) || num < 0) {
    return { value: 0, error: '自动断开条数必须为非负整数（0 表示不自动断开）' }
  }
  return { value: num }
}

function summarizeResult(value: unknown): string {
  if (Array.isArray(value)) {
    return `数组 ${value.length} 项`
  }
  if (isRecord(value)) {
    const keys = Object.keys(value)
    return `对象字段：${keys.length > 0 ? keys.join(', ') : '（空）'}`
  }
  return truncateText(formatInlineValue(value), 160)
}

function aguiEventStatusText(type: string, data: JsonObject): string {
  switch (type) {
    case 'run.started':
      return 'RUNNING'
    case 'approval.waiting':
      return 'WAITING_APPROVAL'
    case 'approval.resolved':
      return asText(data.status) || 'RESOLVED'
    case 'run.finished':
      return 'COMPLETED'
    case 'run.error':
      return 'FAILED'
    default:
      return ''
  }
}

function describeAgUiEvent(type: string, data: JsonObject): string {
  switch (type) {
    case 'approval.waiting':
      return [
        asText(data.toolId) ? `工具 ${asText(data.toolId)}` : '',
        asText(data.approvalTaskId) ? `approvalTaskId=${asText(data.approvalTaskId)}` : '',
        asText(data.riskLevel) ? `风险 ${asText(data.riskLevel)}` : '',
        asText(data.reason),
      ]
        .filter(Boolean)
        .join(' · ')
    case 'approval.resolved':
      return [
        asText(data.status) ? `结果 ${asText(data.status)}` : '',
        asText(data.approver) ? `审批人 ${asText(data.approver)}` : '',
        asText(data.reason),
      ]
        .filter(Boolean)
        .join(' · ')
    case 'tool.call':
    case 'tool.result':
      return [
        asText(data.toolId) ? `工具 ${asText(data.toolId)}` : '',
        asText(data.callId) ? `callId=${asText(data.callId)}` : '',
        asText(data.status),
      ]
        .filter(Boolean)
        .join(' · ')
    case 'run.error':
      return [asText(data.errorCode), asText(data.errorMessage) || asText(data.message)]
        .filter(Boolean)
        .join(' · ')
    case 'run.conclusion':
      return truncateText(asText(data.conclusion) || asText(data.text) || asText(data.summary), 160)
    case 'run.finished':
      return truncateText(
        [asText(data.status), asText(data.terminationReason), asText(data.conclusion)]
          .filter(Boolean)
          .join(' · '),
        160,
      )
    case 'text.delta':
      return truncateText(asText(data.delta) || asText(data.text) || asText(data.content), 120)
    default:
      return ''
  }
}

// ---------------------------------------------------------------------------
// store 与基础生命周期
// ---------------------------------------------------------------------------

const protocolStore = useProtocolStore()
const contextStore = useContextStore()

// ---------------------------------------------------------------------------
// 表单与本地状态
// ---------------------------------------------------------------------------

// MCP
const mcpForm = reactive({
  mode: 'list' as McpMode,
  toolName: '',
  argsJson: '{}',
  rawJson: '{\n  "jsonrpc": "2.0",\n  "id": "raw-1",\n  "method": "tools/list"\n}',
  sse: false,
  agentId: '',
  executionId: '',
})
const mcpFormError = ref('')

// A2A 链式协同
const chainForm = reactive({ input: DEFAULT_A2A_CHAIN_INPUT, budget: '100' })
const chainFormError = ref('')

// AG-UI 运行
const aguiRunForm = reactive({
  agentId: DEFAULT_AGUI_AGENT,
  input: DEFAULT_AGUI_INPUT,
  sessionId: '',
  executionId: '',
  role: '',
  maxIterations: '',
  tokenBudget: '',
  timeoutMs: '',
})
const aguiRunFormError = ref('')

// AG-UI 事件流与审批命令
const aguiTargetExecutionId = ref('')
const aguiPhase = ref<StreamPhase>('idle')
const aguiLastEventId = ref('')
const aguiMaxSeq = ref(0)
const aguiDeliveredCount = ref(0)
const aguiAppendedCount = ref(0)
const aguiCloseReason = ref<SseCloseReason | ''>('')
const aguiStreamError = ref<HarnessApiError | null>(null)
const aguiStreamControlError = ref('')
const aguiStreamEvents = ref<AgUiStreamEvent[]>([])
const aguiApprover = ref('agui-operator')
const aguiReason = ref('')
const aguiCommandFormError = ref('')
let aguiGeneration = 0
let aguiHandle: SseClientHandle | null = null

// SSE 续传演示
const sseResumeForm = reactive({ executionId: '', lastEventId: '', autoDisconnectAfter: '3' })
const sseResumeFormError = ref('')
const sseResumePhase = ref<StreamPhase>('idle')
const sseResumeTargetExecutionId = ref<string | null>(null)
const sseResumeLastEventId = ref('')
const sseResumeMaxSeq = ref(0)
const sseResumeDelivered = ref(0)
const sseResumeAppended = ref(0)
const sseResumeSkipped = ref(0)
const sseResumeRounds = ref(0)
const sseResumeRows = ref<SseResumeRow[]>([])
const sseResumeCloseReason = ref<SseCloseReason | ''>('')
const sseResumeError = ref<HarnessApiError | null>(null)
const sseResumeDisconnectReason = ref('')
let sseResumeGeneration = 0
let sseResumeHandle: SseClientHandle | null = null
let sseResumeAutoDisconnectPending = false

// 历史执行（SSE 续传目标选择）
const executions = ref<AgentExecutionSummaryDto[]>([])
const executionsLoading = ref(false)
const executionsError = ref<HarnessApiError | null>(null)

// ---------------------------------------------------------------------------
// 协议总览与 SSE 连接统计
// ---------------------------------------------------------------------------

const overviewCards = computed<OverviewCard[]>(() => {
  const overview = protocolStore.overview
  if (!overview) {
    return []
  }
  const protocols = overview.enabledProtocols ?? []
  return [
    {
      label: '已启用协议',
      value: String(protocols.length),
      sub: protocols.length > 0 ? protocols.join(' / ') : '未启用任何协议',
    },
    {
      label: 'MCP 工具数',
      value: String(overview.mcpToolCount),
      sub: `${overview.mcpProtocolVersion} · ${overview.mcpEndpoint}`,
    },
    {
      label: 'A2A 协同',
      value: `${overview.a2aAgentCount} Agent`,
      sub: `任务 ${overview.a2aTaskCount} · 链 ${overview.a2aChainCount}`,
    },
    {
      label: 'AG-UI 运行',
      value: String(overview.aguiRunCount),
      sub: `待审批 ${overview.aguiPendingApprovalCount}`,
    },
    {
      label: 'SSE 活跃连接',
      value: String(overview.sseActiveSubscribers),
      sub: `当前租户连接 ${overview.sseTenantConnections}`,
    },
  ]
})

const sseConnectionsItems = computed<KeyValueItem[]>(() => {
  const info = protocolStore.sseConnections
  if (!info) {
    return []
  }
  return [
    { label: '租户', value: info.tenantId, mono: true },
    { label: 'SSE 端点模板', value: info.endpoint, mono: true },
    { label: '全局活跃订阅者', value: info.activeSubscribers, mono: true },
    { label: '当前租户连接数', value: info.tenantConnections, mono: true },
  ]
})

// ---------------------------------------------------------------------------
// MCP 工具发现与调用
// ---------------------------------------------------------------------------

const mcpRequestPreview = computed<string>(() => {
  try {
    if (mcpForm.mode === 'list') {
      return JSON.stringify(buildMcpToolsListRequest('preview-tools-list'), null, 2)
    }
    if (mcpForm.mode === 'call') {
      const rawArgs = mcpForm.argsJson.trim()
      const parsedArgs: unknown = rawArgs === '' ? {} : JSON.parse(rawArgs)
      if (!isRecord(parsedArgs)) {
        return '// arguments 必须是 JSON 对象'
      }
      return JSON.stringify(
        buildMcpToolsCallRequest(mcpForm.toolName.trim() || '<tool-name>', parsedArgs, 'preview-tools-call'),
        null,
        2,
      )
    }
    return mcpForm.rawJson
  } catch {
    return '// 当前参数不是合法 JSON'
  }
})

const mcpResponseItems = computed<KeyValueItem[]>(() => {
  const result = protocolStore.mcpResult
  if (!result) {
    return []
  }
  const items: KeyValueItem[] = [
    {
      label: '响应模式',
      value: result.sse ? '单帧 SSE（Accept: text/event-stream）' : 'JSON（Accept: application/json）',
    },
  ]
  if (result.frame) {
    items.push(
      { label: 'SSE event', value: result.frame.event || '—', mono: true },
      { label: 'SSE id', value: result.frame.id || '—', mono: true },
      { label: 'SSE seq', value: result.frame.seq ?? '—', mono: true },
      { label: '终态事件', value: result.frame.terminal ? '是' : '否' },
    )
  }
  const response = result.response
  if (response) {
    items.push(
      { label: 'jsonrpc', value: response.jsonrpc || '—', mono: true },
      { label: 'id', value: response.id ?? '—', mono: true },
    )
    if (response.error) {
      items.push(
        { label: '错误码', value: response.error.code, mono: true },
        { label: '错误信息', value: response.error.message },
      )
      if (response.error.data !== undefined && response.error.data !== null) {
        items.push({ label: '错误数据', value: summarizeResult(response.error.data), mono: true })
      }
    } else if (response.result !== undefined) {
      items.push({ label: 'result 摘要', value: summarizeResult(response.result), mono: true })
    }
  } else {
    items.push({ label: '解析结果', value: '响应不是合法 JSON-RPC 对象，已展示原始文本' })
  }
  return items
})

const mcpFramePayload = computed<unknown>(() => {
  const frame = protocolStore.mcpResult?.frame
  if (!frame) {
    return undefined
  }
  return frame.payload !== undefined ? frame.payload : frame.data
})

async function handleInvokeMcp(): Promise<void> {
  mcpFormError.value = ''
  let payload: McpJsonRpcRequest | string
  if (mcpForm.mode === 'list') {
    payload = buildMcpToolsListRequest()
  } else if (mcpForm.mode === 'call') {
    const toolName = mcpForm.toolName.trim()
    if (!toolName) {
      mcpFormError.value = '请填写要调用的工具名 name'
      return
    }
    const rawArgs = mcpForm.argsJson.trim()
    let args: Record<string, unknown> = {}
    if (rawArgs !== '') {
      try {
        const parsed: unknown = JSON.parse(rawArgs)
        if (!isRecord(parsed)) {
          mcpFormError.value = 'arguments 必须是 JSON 对象'
          return
        }
        args = parsed
      } catch {
        mcpFormError.value = 'arguments 不是合法 JSON'
        return
      }
    }
    payload = buildMcpToolsCallRequest(toolName, args)
  } else {
    const raw = mcpForm.rawJson.trim()
    if (!raw) {
      mcpFormError.value = '请填写原始 JSON-RPC 请求体'
      return
    }
    try {
      const parsed: unknown = JSON.parse(raw)
      if (!isRecord(parsed)) {
        mcpFormError.value = '原始请求体必须是 JSON 对象'
        return
      }
    } catch {
      mcpFormError.value = '原始请求体不是合法 JSON'
      return
    }
    payload = raw
  }
  const options: McpRequestOptions = {
    sse: mcpForm.sse,
    ...(mcpForm.agentId.trim() ? { agentId: mcpForm.agentId.trim() } : {}),
    ...(mcpForm.executionId.trim() ? { executionId: mcpForm.executionId.trim() } : {}),
  }
  await protocolStore.invokeMcpRequest(payload, options)
}

// ---------------------------------------------------------------------------
// A2A Agent 卡片、任务列表与链式协同
// ---------------------------------------------------------------------------

const agentCardItems = computed<KeyValueItem[]>(() => {
  const card = protocolStore.agentCard
  if (!card) {
    return []
  }
  return [
    { label: 'agentId', value: card.agentId, mono: true },
    { label: 'name', value: card.name },
    { label: 'domain', value: card.domain ?? '—' },
    { label: 'version', value: card.version ?? '—' },
    { label: 'logicalModel', value: card.logicalModel ?? '—' },
    { label: 'endpoint', value: card.endpoint ?? '—', mono: true },
    { label: 'description', value: card.description ?? '—' },
    { label: 'skills', value: (card.skills ?? []).join(', ') || '—' },
    { label: 'tools', value: (card.tools ?? []).join(', ') || '—' },
  ]
})

const agentCardCapabilities = computed<unknown>(() => protocolStore.agentCard?.capabilities)

const selectedA2ATask = computed(() => protocolStore.lastA2ATask)

const selectedA2ATaskItems = computed<KeyValueItem[]>(() => {
  const task = selectedA2ATask.value
  if (!task) {
    return []
  }
  return [
    { label: 'taskId', value: task.taskId, mono: true },
    { label: 'chainId', value: task.chainId ?? '—', mono: true },
    { label: 'parentTaskId', value: task.parentTaskId ?? '—', mono: true },
    { label: '来源 Agent', value: task.sourceAgentId ?? '—', mono: true },
    { label: '目标 Agent', value: task.targetAgentId ?? '—', mono: true },
    { label: '状态', value: task.status ?? '—' },
    { label: 'depth / budget', value: `${task.depth} / ${task.budget}`, mono: true },
    { label: 'traceId', value: task.traceId ?? '—', mono: true },
    { label: 'executionId', value: task.executionId ?? '—', mono: true },
    { label: 'permissions', value: (task.permissions ?? []).join(', ') || '—' },
    { label: 'allowedTools', value: (task.allowedTools ?? []).join(', ') || '—' },
    { label: 'failureNode', value: task.failureNode ?? '—' },
    { label: 'failureReason', value: task.failureReason ?? '—' },
    { label: 'errorCode', value: task.errorCode ?? '—', mono: true },
    { label: '创建时间', value: formatTimestamp(task.createdAtMillis), mono: true },
    { label: '完成时间', value: formatTimestamp(task.finishedAtMillis), mono: true },
  ]
})

const selectedChain = computed(() => protocolStore.selectedChain)

const selectedChainItems = computed<KeyValueItem[]>(() => {
  const chain = selectedChain.value
  if (!chain) {
    return []
  }
  return [
    { label: 'chainId', value: chain.chainId, mono: true },
    { label: 'tenantId', value: chain.tenantId, mono: true },
    { label: 'traceId', value: chain.traceId ?? '—', mono: true },
    { label: '状态', value: chain.status || '—' },
    { label: '子任务数', value: chain.taskCount, mono: true },
    { label: '失败节点', value: chain.failedNode ?? '—' },
    { label: '失败原因', value: chain.failureReason ?? '—' },
    { label: '创建时间', value: formatTimestamp(chain.createdAtMillis), mono: true },
    { label: '完成时间', value: formatTimestamp(chain.finishedAtMillis), mono: true },
    { label: '最终结果', value: chain.finalResult ?? '—' },
  ]
})

const selectedChainTasks = computed(() => selectedChain.value?.tasks ?? [])

async function handleSelectAgentCard(card: A2AAgentCard): Promise<void> {
  if (!card.agentId) {
    return
  }
  await protocolStore.loadAgentCard(card.agentId)
}

async function handleSelectA2ATask(taskId: string): Promise<void> {
  const id = taskId.trim()
  if (!id) {
    return
  }
  await protocolStore.loadA2ATaskDetail(id)
}

async function handleSelectChain(chainId: string): Promise<void> {
  const id = chainId.trim()
  if (!id) {
    return
  }
  await protocolStore.loadA2AChain(id)
}

async function handleTriggerDemoChain(): Promise<void> {
  chainFormError.value = ''
  const input = chainForm.input.trim()
  const budget = parsePositiveInt(chainForm.budget, 'budget')
  if (budget.error) {
    chainFormError.value = budget.error
    return
  }
  await protocolStore.triggerDemoA2AChain({
    ...(input ? { input } : {}),
    ...(budget.value !== undefined ? { budget: budget.value } : {}),
  })
}

// ---------------------------------------------------------------------------
// AG-UI 运行、事件流与审批命令
// ---------------------------------------------------------------------------

const aguiRunItems = computed<KeyValueItem[]>(() => {
  const run = protocolStore.aguiRun
  if (!run) {
    return []
  }
  return [
    { label: 'executionId', value: run.executionId, mono: true },
    { label: 'agentId', value: run.agentId, mono: true },
    { label: 'sessionId', value: run.sessionId ?? '—', mono: true },
    { label: 'tenantId', value: run.tenantId, mono: true },
    { label: 'traceId', value: run.traceId, mono: true },
    { label: 'status', value: run.status },
  ]
})

const aguiApprovalItems = computed<KeyValueItem[]>(() => {
  const approval = protocolStore.aguiApproval
  if (!approval) {
    return []
  }
  return [
    { label: 'executionId', value: approval.executionId, mono: true },
    { label: 'agentId', value: approval.agentId ?? '—', mono: true },
    { label: 'sessionId', value: approval.sessionId ?? '—', mono: true },
    { label: 'traceId', value: approval.traceId ?? '—', mono: true },
    { label: 'tenantId', value: approval.tenantId, mono: true },
    { label: 'status', value: approval.status },
  ]
})

const aguiEndpoints = computed<{ events: string; stream: string; commands: string } | null>(() => {
  const id = aguiTargetExecutionId.value
  if (!id) {
    return null
  }
  return {
    events: agUiEventsEndpoint(id),
    stream: agUiEventStreamEndpoint(id),
    commands: agUiCommandsEndpoint(id),
  }
})

const aguiEventsMetaItems = computed<KeyValueItem[]>(() => {
  const response = protocolStore.aguiEvents
  if (!response || response.executionId !== aguiTargetExecutionId.value) {
    return []
  }
  return [
    { label: 'executionId', value: response.executionId, mono: true },
    { label: 'active', value: response.active ? '是' : '否' },
    { label: 'pendingApproval', value: response.pendingApproval ? '是' : '否' },
    { label: '历史事件数', value: response.events.length, mono: true },
  ]
})

const aguiHistoryMatchesTarget = computed(
  () =>
    !!protocolStore.aguiEvents &&
    protocolStore.aguiEvents.executionId === aguiTargetExecutionId.value,
)

const aguiMergedEvents = computed<AgUiStreamEvent[]>(() => {
  const bySeq = new Map<number, AgUiStreamEvent>()
  const extras: AgUiStreamEvent[] = []
  const add = (item: AgUiStreamEvent) => {
    if (!Number.isFinite(item.seq) || item.seq <= 0) {
      extras.push(item)
      return
    }
    const existing = bySeq.get(item.seq)
    if (!existing || (existing.source === 'history' && item.source === 'stream')) {
      bySeq.set(item.seq, item)
    }
  }
  if (aguiHistoryMatchesTarget.value) {
    for (const event of protocolStore.aguiEvents?.events ?? []) {
      add({
        eventId: event.eventId || `${aguiTargetExecutionId.value}:${event.seq}`,
        type: event.type,
        seq: event.seq,
        ...(typeof event.timestampMillis === 'number'
          ? { timestampMillis: event.timestampMillis }
          : {}),
        data: event.data ?? {},
        terminal: event.terminal === true,
        source: 'history',
        rawData: '',
      })
    }
  }
  for (const event of aguiStreamEvents.value) {
    add(event)
  }
  const sorted = [...bySeq.values()].sort((a, b) => a.seq - b.seq)
  return [...sorted, ...extras]
})

const aguiTimelineEntries = computed<TimelineEntry[]>(() =>
  aguiMergedEvents.value.map((event) => {
    const status = aguiEventStatusText(event.type, event.data)
    const description = describeAgUiEvent(event.type, event.data)
    return {
      id: event.eventId,
      seq: event.seq,
      type: event.type,
      timestamp: event.timestampMillis ?? null,
      title: AGUI_EVENT_TITLES[event.type] ?? event.type,
      ...(description ? { description } : {}),
      ...(status ? { status } : {}),
      payload: event.data,
      meta: `${event.source === 'stream' ? 'SSE 事件流' : '历史事件接口'} · eventId=${event.eventId}`,
    }
  }),
)

const pendingApprovalInfo = computed<PendingApprovalInfo | null>(() => {
  const waiting = new Map<string, PendingApprovalInfo>()
  for (const event of aguiMergedEvents.value) {
    const data = event.data
    if (event.type === 'approval.waiting') {
      const taskId = asText(data.approvalTaskId) || asText(data.taskId) || `seq-${event.seq}`
      waiting.set(taskId, {
        approvalTaskId: taskId,
        callId: asText(data.callId),
        toolId: asText(data.toolId),
        riskLevel: asText(data.riskLevel),
        reason: asText(data.reason),
        seq: event.seq,
      })
    } else if (event.type === 'approval.resolved') {
      const taskId = asText(data.approvalTaskId)
      if (taskId && waiting.has(taskId)) {
        waiting.delete(taskId)
      } else if (!taskId && waiting.size > 0) {
        const lastKey = [...waiting.keys()].pop()
        if (lastKey) {
          waiting.delete(lastKey)
        }
      }
    } else if (event.type === 'run.finished' || event.type === 'run.error') {
      waiting.clear()
    }
  }
  if (waiting.size === 0) {
    return null
  }
  const list = [...waiting.values()]
  return list[list.length - 1] ?? null
})

const pendingApprovalItems = computed<KeyValueItem[]>(() => {
  const info = pendingApprovalInfo.value
  if (!info) {
    return []
  }
  return [
    { label: 'approvalTaskId', value: info.approvalTaskId, mono: true },
    { label: 'callId', value: info.callId || '—', mono: true },
    { label: 'toolId', value: info.toolId || '—', mono: true },
    { label: 'riskLevel', value: info.riskLevel || '—' },
    { label: '等待原因', value: info.reason || '—' },
    { label: '事件 seq', value: `#${info.seq}`, mono: true },
  ]
})

const aguiCommandResultItems = computed<KeyValueItem[]>(() => {
  const result = protocolStore.lastAgUiCommand
  if (!result) {
    return []
  }
  return [
    { label: 'accepted', value: result.accepted ? '是' : '否' },
    { label: 'commandId', value: result.commandId ?? '—', mono: true },
    { label: 'type', value: result.type ?? '—', mono: true },
    { label: 'executionId', value: result.executionId ?? '—', mono: true },
    { label: 'approvalTaskId', value: result.approvalTaskId ?? '—', mono: true },
    { label: 'status', value: result.status ?? '—' },
    { label: 'message', value: result.message ?? '—' },
  ]
})

function resetAgUiStreamState(): void {
  aguiPhase.value = 'idle'
  aguiLastEventId.value = ''
  aguiMaxSeq.value = 0
  aguiDeliveredCount.value = 0
  aguiAppendedCount.value = 0
  aguiCloseReason.value = ''
  aguiStreamError.value = null
  aguiStreamEvents.value = []
}

function detachAgUiStream(): void {
  aguiGeneration += 1
  const handle = aguiHandle
  aguiHandle = null
  if (handle) {
    handle.close()
  }
}

async function syncAgUiAfterStream(executionId: string, generation: number): Promise<void> {
  if (generation !== aguiGeneration) {
    return
  }
  if (aguiTargetExecutionId.value === executionId) {
    await protocolStore.loadAgUiEvents(executionId)
  }
  if (generation !== aguiGeneration) {
    return
  }
  await Promise.all([protocolStore.loadAgUiRuns(), protocolStore.loadOverview()])
}

function startAgUiStream(executionId: string, lastEventId: string | null): void {
  const id = executionId.trim()
  if (!id) {
    return
  }
  detachAgUiStream()
  const generation = aguiGeneration
  const initialLastEventId = (lastEventId ?? '').trim()
  aguiTargetExecutionId.value = id
  aguiPhase.value = 'connecting'
  aguiDeliveredCount.value = 0
  aguiCloseReason.value = ''
  aguiStreamError.value = null
  if (initialLastEventId === '') {
    // 从头连接时清空本地流式事件，历史事件由事件查询接口重新加载后合并去重
    aguiStreamEvents.value = []
    aguiAppendedCount.value = 0
    aguiLastEventId.value = ''
    aguiMaxSeq.value = 0
  } else {
    aguiLastEventId.value = initialLastEventId
    aguiMaxSeq.value = parseEventSeq(initialLastEventId) ?? 0
  }

  const handle = createAgUiEventStream(id, {
    ...(initialLastEventId ? { lastEventId: initialLastEventId } : {}),
    onOpen: () => {
      if (generation !== aguiGeneration) {
        return
      }
      aguiPhase.value = 'streaming'
    },
    onEvent: (event) => {
      if (generation !== aguiGeneration) {
        return
      }
      aguiDeliveredCount.value += 1
      if (event.id) {
        aguiLastEventId.value = event.id
      }
      if (typeof event.seq === 'number') {
        aguiMaxSeq.value = Math.max(aguiMaxSeq.value, event.seq)
      }
      const payload = isRecord(event.payload) ? event.payload : {}
      const payloadSeq = typeof payload.seq === 'number' ? payload.seq : undefined
      const seq = typeof event.seq === 'number' ? event.seq : payloadSeq
      if (seq === undefined || !Number.isFinite(seq)) {
        return
      }
      const eventId = event.id || `${id}:${seq}`
      if (aguiStreamEvents.value.some((item) => item.eventId === eventId || item.seq === seq)) {
        return
      }
      const timestampMillis =
        typeof payload.timestampMillis === 'number' ? payload.timestampMillis : undefined
      aguiStreamEvents.value = [
        ...aguiStreamEvents.value,
        {
          eventId,
          type: event.event,
          seq,
          ...(timestampMillis !== undefined ? { timestampMillis } : {}),
          data: payload,
          terminal: event.terminal,
          source: 'stream',
          rawData: event.data,
        },
      ]
      aguiAppendedCount.value += 1
    },
    onError: (error) => {
      if (generation !== aguiGeneration) {
        return
      }
      aguiStreamError.value = error
      aguiPhase.value = 'error'
      aguiCloseReason.value = 'error'
    },
    onClose: (info) => {
      if (generation !== aguiGeneration) {
        return
      }
      aguiHandle = null
      aguiCloseReason.value = info.reason
      if (info.lastEventId) {
        aguiLastEventId.value = info.lastEventId
      }
      if (typeof info.maxSeenSeq === 'number') {
        aguiMaxSeq.value = Math.max(aguiMaxSeq.value, info.maxSeenSeq)
      }
      if (info.reason === 'error') {
        if (!aguiStreamError.value && info.error) {
          aguiStreamError.value = info.error
        }
        aguiPhase.value = 'error'
        return
      }
      aguiPhase.value = 'closed'
      if (info.reason === 'terminal' || info.reason === 'eof') {
        void syncAgUiAfterStream(id, generation)
      }
    },
  })
  if (generation === aguiGeneration) {
    aguiHandle = handle
  } else {
    handle.close()
  }
}

async function selectAgUiExecution(
  executionId: string,
  options: { connectStream?: boolean } = {},
): Promise<void> {
  const id = executionId.trim()
  if (!id) {
    return
  }
  detachAgUiStream()
  aguiTargetExecutionId.value = id
  resetAgUiStreamState()
  aguiCommandFormError.value = ''
  aguiStreamControlError.value = ''
  await protocolStore.loadAgUiEvents(id)
  if (options.connectStream) {
    startAgUiStream(id, null)
  }
}

async function handleSelectAgUiRun(executionId: string): Promise<void> {
  await selectAgUiExecution(executionId, { connectStream: false })
}

function handleConnectAgUiStream(resume: boolean): void {
  aguiStreamControlError.value = ''
  const id = aguiTargetExecutionId.value.trim()
  if (!id) {
    aguiStreamControlError.value = '请先选择或创建 AG-UI 运行'
    return
  }
  if (resume) {
    const lastEventId = aguiLastEventId.value.trim()
    if (!lastEventId) {
      aguiStreamControlError.value = '当前没有可续传的 Last-Event-ID，请从头连接事件流'
      return
    }
    startAgUiStream(id, lastEventId)
    return
  }
  startAgUiStream(id, null)
}

function handleDisconnectAgUiStream(): void {
  if (!aguiTargetExecutionId.value) {
    return
  }
  detachAgUiStream()
  if (aguiPhase.value === 'connecting' || aguiPhase.value === 'streaming') {
    aguiPhase.value = 'closed'
    aguiCloseReason.value = 'closed'
  }
}

async function handleStartAgUiRun(): Promise<void> {
  aguiRunFormError.value = ''
  const agentId = aguiRunForm.agentId.trim()
  const input = aguiRunForm.input.trim()
  if (!agentId) {
    aguiRunFormError.value = '请填写 agentId'
    return
  }
  if (!input) {
    aguiRunFormError.value = '请填写运行输入 input'
    return
  }
  const maxIterations = parsePositiveInt(aguiRunForm.maxIterations, 'maxIterations')
  if (maxIterations.error) {
    aguiRunFormError.value = maxIterations.error
    return
  }
  const tokenBudget = parsePositiveInt(aguiRunForm.tokenBudget, 'tokenBudget')
  if (tokenBudget.error) {
    aguiRunFormError.value = tokenBudget.error
    return
  }
  const timeoutMs = parsePositiveInt(aguiRunForm.timeoutMs, 'timeoutMs')
  if (timeoutMs.error) {
    aguiRunFormError.value = timeoutMs.error
    return
  }
  const body: AgUiStartRunRequest = {
    agentId,
    input,
    ...(aguiRunForm.sessionId.trim() ? { sessionId: aguiRunForm.sessionId.trim() } : {}),
    ...(aguiRunForm.executionId.trim() ? { executionId: aguiRunForm.executionId.trim() } : {}),
    ...(aguiRunForm.role.trim() ? { role: aguiRunForm.role.trim().toUpperCase() } : {}),
    ...(maxIterations.value !== undefined ? { maxIterations: maxIterations.value } : {}),
    ...(tokenBudget.value !== undefined ? { tokenBudget: tokenBudget.value } : {}),
    ...(timeoutMs.value !== undefined ? { timeoutMs: timeoutMs.value } : {}),
  }
  const result = await protocolStore.startAgUiRun(body)
  if (result) {
    await selectAgUiExecution(result.executionId, { connectStream: true })
  }
}

async function handleStartDemoApproval(): Promise<void> {
  aguiRunFormError.value = ''
  aguiStreamControlError.value = ''
  const agentId = aguiRunForm.agentId.trim()
  const input = aguiRunForm.input.trim()
  const executionId = aguiRunForm.executionId.trim()
  const result = await protocolStore.startDemoAgUiApproval({
    ...(agentId ? { agentId } : {}),
    ...(input ? { input } : {}),
    ...(executionId ? { executionId } : {}),
  })
  if (result) {
    await selectAgUiExecution(result.executionId, { connectStream: true })
  }
}

async function handleAgUiCommand(kind: AgUiCommandKind): Promise<void> {
  aguiCommandFormError.value = ''
  const executionId = aguiTargetExecutionId.value.trim()
  if (!executionId) {
    aguiCommandFormError.value = '请先选择或创建 AG-UI 运行'
    return
  }
  const pending = pendingApprovalInfo.value
  if (kind !== 'interrupt' && !pending) {
    aguiCommandFormError.value = '当前没有待处理的审批节点'
    return
  }
  const approver = aguiApprover.value.trim() || 'agui-operator'
  const reason = aguiReason.value.trim()
  const command: AgUiCommandRequest = {
    type: kind,
    executionId,
    approver,
    ...(pending ? { approvalTaskId: pending.approvalTaskId } : {}),
    ...(reason ? { reason } : {}),
  }
  const result = await protocolStore.dispatchAgUiCommand(executionId, command)
  if (result) {
    aguiReason.value = ''
  }
}

// ---------------------------------------------------------------------------
// SSE 续传演示
// ---------------------------------------------------------------------------

const sseScenarioRunning = computed(() => contextStore.scenarioRunningId === 'sse-resume')

const sseScenarioResult = computed<ConsoleScenarioDto | null>(() =>
  contextStore.lastScenarioId === 'sse-resume' ? contextStore.scenarioResult : null,
)

const sseScenarioError = computed<HarnessApiError | null>(() =>
  contextStore.lastScenarioId === 'sse-resume' ? contextStore.scenarioError : null,
)

const sseScenarioItems = computed<KeyValueItem[]>(() => {
  const result = sseScenarioResult.value
  if (!result) {
    return []
  }
  const items: KeyValueItem[] = [
    { label: 'scenarioId', value: result.scenarioId, mono: true },
    { label: 'status', value: result.status },
    { label: 'summary', value: result.summary },
  ]
  const entities = result.entities ?? {}
  for (const key of [
    'executionId',
    'agentId',
    'traceId',
    'eventCount',
    'lastSeq',
    'lastEventId',
    'status',
  ]) {
    if (entities[key] !== undefined && entities[key] !== null) {
      items.push({
        label: `entities.${key}`,
        value: formatInlineValue(entities[key]),
        mono: true,
      })
    }
  }
  const details = result.details ?? {}
  for (const key of ['sseEndpoint', 'eventCount', 'lastSeq', 'lastEventId', 'status', 'eventTypes']) {
    if (details[key] !== undefined && details[key] !== null) {
      items.push({
        label: `details.${key}`,
        value: formatInlineValue(details[key]),
        mono: true,
      })
    }
  }
  return items
})

const sseResumeTargetId = computed(
  () => sseResumeTargetExecutionId.value || sseResumeForm.executionId.trim(),
)

const sseResumeEndpoint = computed(() => {
  const id = sseResumeTargetId.value
  return id ? protocolSseEndpoint(id) : '/api/protocol/sse/{executionId}'
})

const sseResumeIsActive = computed(
  () => sseResumePhase.value === 'connecting' || sseResumePhase.value === 'streaming',
)

const sseResumeSeqSummary = computed<{ label: string; tone: StatusTone }>(() => {
  const seqs = sseResumeRows.value
    .map((row) => row.seq)
    .filter((seq): seq is number => typeof seq === 'number' && Number.isFinite(seq))
  if (seqs.length === 0) {
    return { label: '暂无 seq 可校验', tone: 'neutral' }
  }
  const unique = Array.from(new Set(seqs)).sort((a, b) => a - b)
  const min = unique[0]
  const max = unique[unique.length - 1]
  if (min === undefined || max === undefined) {
    return { label: '暂无 seq 可校验', tone: 'neutral' }
  }
  const missing = max - min + 1 - unique.length
  if (missing > 0) {
    return { label: `存在缺口：seq #${min}–#${max} 缺失 ${missing} 条`, tone: 'warning' }
  }
  return { label: `seq 连续：#${min}–#${max}（共 ${unique.length} 条）`, tone: 'success' }
})

const sseResumeSeqChips = computed<SeqChip[]>(() => {
  const seqs = sseResumeRows.value
    .map((row) => row.seq)
    .filter((seq): seq is number => typeof seq === 'number' && Number.isFinite(seq))
  const unique = Array.from(new Set(seqs)).sort((a, b) => a - b)
  const chips: SeqChip[] = []
  let previous: number | null = null
  for (const seq of unique) {
    if (previous !== null && seq > previous + 1) {
      const missing = seq - previous - 1
      chips.push({
        key: `gap-${previous}-${seq}`,
        label: `缺口 ${missing} 条（#${previous}→#${seq}）`,
        tone: 'warning',
        title: `序号 #${previous} 与 #${seq} 之间缺失 ${missing} 条事件`,
      })
    }
    chips.push({
      key: `seq-${seq}`,
      label: `#${seq}`,
      tone: 'success',
      title: `已接收序号 #${seq}`,
    })
    previous = seq
  }
  return chips
})

const sseResumeTimelineEntries = computed<TimelineEntry[]>(() =>
  sseResumeRows.value.map((row) => ({
    id: row.eventId,
    ...(row.seq !== undefined ? { seq: row.seq } : {}),
    type: row.type,
    timestamp: row.timestampMillis ?? null,
    title: INTERNAL_EVENT_TITLES[row.internalType] ?? row.type,
    ...(row.terminal ? { status: 'COMPLETED' } : {}),
    payload: row.payload,
    meta: `内部类型 ${row.internalType} · 第 ${row.round} 轮连接 · eventId=${row.eventId}`,
  })),
)

function resetSseResumeStreamState(): void {
  sseResumePhase.value = 'idle'
  sseResumeTargetExecutionId.value = null
  sseResumeLastEventId.value = ''
  sseResumeMaxSeq.value = 0
  sseResumeDelivered.value = 0
  sseResumeAppended.value = 0
  sseResumeSkipped.value = 0
  sseResumeRounds.value = 0
  sseResumeRows.value = []
  sseResumeCloseReason.value = ''
  sseResumeError.value = null
  sseResumeDisconnectReason.value = ''
  sseResumeAutoDisconnectPending = false
}

function detachSseResume(): void {
  sseResumeGeneration += 1
  const handle = sseResumeHandle
  sseResumeHandle = null
  if (handle) {
    handle.close()
  }
}

function handleSseResumeDisconnect(): void {
  if (!sseResumeTargetExecutionId.value) {
    return
  }
  detachSseResume()
  if (sseResumePhase.value === 'connecting' || sseResumePhase.value === 'streaming') {
    sseResumePhase.value = 'closed'
    sseResumeCloseReason.value = 'closed'
  }
}

function handleSseResumeEvent(event: SseEvent, threshold: number): void {
  sseResumeDelivered.value += 1
  if (event.id) {
    sseResumeLastEventId.value = event.id
  }
  if (typeof event.seq === 'number') {
    sseResumeMaxSeq.value = Math.max(sseResumeMaxSeq.value, event.seq)
  }
  const payload = isRecord(event.payload) ? event.payload : undefined
  const payloadSeq = typeof payload?.seq === 'number' ? payload.seq : undefined
  const seq = typeof event.seq === 'number' ? event.seq : payloadSeq
  const targetId = sseResumeTargetExecutionId.value ?? ''
  const eventId = event.id || (seq !== undefined ? `${targetId}:${seq}` : `${event.event}-${sseResumeDelivered.value}`)

  // 本地按 seq / eventId 去重，确保续传只追加断点之后的事件
  const duplicate = sseResumeRows.value.some(
    (row) => (typeof seq === 'number' && row.seq === seq) || row.eventId === eventId,
  )
  if (duplicate) {
    sseResumeSkipped.value += 1
    return
  }

  const timestampMillis =
    typeof payload?.timestampMillis === 'number' ? payload.timestampMillis : undefined
  const internalType =
    asText(payload?.internalType) || EXTERNAL_TO_INTERNAL_EVENT_TYPE[event.event] || event.event
  sseResumeRows.value = [
    ...sseResumeRows.value,
    {
      key: `${eventId}-${sseResumeDelivered.value}`,
      eventId,
      type: event.event,
      ...(seq !== undefined ? { seq } : {}),
      terminal: event.terminal,
      ...(timestampMillis !== undefined ? { timestampMillis } : {}),
      internalType,
      payload: event.payload,
      rawData: event.data,
      round: sseResumeRounds.value,
    },
  ]
  sseResumeAppended.value += 1

  if (threshold > 0 && sseResumeAutoDisconnectPending && sseResumeDelivered.value >= threshold) {
    sseResumeAutoDisconnectPending = false
    sseResumeDisconnectReason.value = `已接收 ${sseResumeDelivered.value} 条事件，自动断开连接（模拟中途断线）`
    handleSseResumeDisconnect()
  }
}

function startSseResume(executionId: string, lastEventId: string | null, resetRows: boolean): void {
  const id = executionId.trim()
  if (!id) {
    return
  }
  const threshold = parseAutoDisconnect(sseResumeForm.autoDisconnectAfter)
  if (threshold.error) {
    sseResumeFormError.value = threshold.error
    return
  }
  detachSseResume()
  const generation = sseResumeGeneration
  const initialLastEventId = (lastEventId ?? '').trim()
  sseResumeTargetExecutionId.value = id
  sseResumeForm.executionId = id
  sseResumePhase.value = 'connecting'
  sseResumeCloseReason.value = ''
  sseResumeError.value = null
  sseResumeDisconnectReason.value = ''
  sseResumeDelivered.value = 0
  if (resetRows) {
    sseResumeRows.value = []
    sseResumeAppended.value = 0
    sseResumeSkipped.value = 0
    sseResumeRounds.value = 1
    sseResumeLastEventId.value = initialLastEventId
    sseResumeMaxSeq.value = parseEventSeq(initialLastEventId || undefined) ?? 0
  } else {
    sseResumeRounds.value += 1
    if (initialLastEventId) {
      sseResumeLastEventId.value = initialLastEventId
    }
  }
  sseResumeAutoDisconnectPending = threshold.value > 0

  const handle = createProtocolSseClient(id, {
    ...(initialLastEventId ? { lastEventId: initialLastEventId } : {}),
    onOpen: () => {
      if (generation !== sseResumeGeneration) {
        return
      }
      sseResumePhase.value = 'streaming'
    },
    onEvent: (event) => {
      if (generation !== sseResumeGeneration) {
        return
      }
      handleSseResumeEvent(event, threshold.value)
    },
    onError: (error) => {
      if (generation !== sseResumeGeneration) {
        return
      }
      sseResumeError.value = error
      sseResumePhase.value = 'error'
      sseResumeCloseReason.value = 'error'
    },
    onClose: (info) => {
      if (generation !== sseResumeGeneration) {
        return
      }
      sseResumeHandle = null
      sseResumeCloseReason.value = info.reason
      if (info.lastEventId) {
        sseResumeLastEventId.value = info.lastEventId
      }
      if (typeof info.maxSeenSeq === 'number') {
        sseResumeMaxSeq.value = Math.max(sseResumeMaxSeq.value, info.maxSeenSeq)
      }
      if (info.reason === 'error') {
        if (!sseResumeError.value && info.error) {
          sseResumeError.value = info.error
        }
        sseResumePhase.value = 'error'
        return
      }
      sseResumePhase.value = 'closed'
    },
  })
  if (generation === sseResumeGeneration) {
    sseResumeHandle = handle
  } else {
    handle.close()
  }
}

function handleSseResumeConnect(): void {
  sseResumeFormError.value = ''
  const id = sseResumeForm.executionId.trim()
  if (!id) {
    sseResumeFormError.value = '请输入 executionId，或先触发 sse-resume 场景 / 选择历史执行'
    return
  }
  const lastEventId = sseResumeForm.lastEventId.trim()
  startSseResume(id, lastEventId || null, true)
}

function handleSseResumeResume(): void {
  sseResumeFormError.value = ''
  const id = sseResumeTargetExecutionId.value ?? sseResumeForm.executionId.trim()
  if (!id) {
    sseResumeFormError.value = '请先连接一次 SSE 建立断点'
    return
  }
  const lastEventId = sseResumeLastEventId.value.trim()
  if (!lastEventId) {
    sseResumeFormError.value = '当前没有可用的 Last-Event-ID，请先连接并接收至少一条事件'
    return
  }
  sseResumeForm.lastEventId = lastEventId
  startSseResume(id, lastEventId, false)
}

async function loadExecutionHistory(): Promise<void> {
  executionsLoading.value = true
  executionsError.value = null
  try {
    const data = await listAgentExecutions()
    executions.value = data.items
  } catch (caught) {
    executionsError.value = normalizeApiError(caught)
  } finally {
    executionsLoading.value = false
  }
}

function handleSelectExecutionForSse(executionId: string): void {
  const id = executionId.trim()
  if (!id) {
    return
  }
  sseResumeFormError.value = ''
  sseResumeForm.executionId = id
  sseResumeForm.lastEventId = ''
}

async function handleRunSseResumeScenario(): Promise<void> {
  sseResumeFormError.value = ''
  detachSseResume()
  resetSseResumeStreamState()
  const result = await contextStore.runScenario('sse-resume')
  if (!result) {
    return
  }
  const entities = result.entities ?? {}
  const executionId = asText(entities.executionId)
  if (executionId) {
    sseResumeForm.executionId = executionId
  }
  sseResumeForm.lastEventId = ''
  await Promise.all([
    protocolStore.loadOverview(),
    protocolStore.loadSseConnections(),
    loadExecutionHistory(),
  ])
}

// ---------------------------------------------------------------------------
// 全量加载与上下文切换
// ---------------------------------------------------------------------------

async function loadAll(): Promise<void> {
  await Promise.all([
    protocolStore.loadOverview(),
    protocolStore.loadSseConnections(),
    protocolStore.loadA2ATasks(),
    protocolStore.loadA2AChains(),
    protocolStore.loadAgUiRuns(),
    protocolStore.discoverA2AAgents(),
    loadExecutionHistory(),
  ])
}

function resetLocalState(): void {
  detachAgUiStream()
  aguiTargetExecutionId.value = ''
  resetAgUiStreamState()
  aguiApprover.value = contextStore.userId || 'agui-operator'
  aguiReason.value = ''
  aguiCommandFormError.value = ''
  aguiRunFormError.value = ''
  aguiStreamControlError.value = ''
  mcpFormError.value = ''
  chainFormError.value = ''
  detachSseResume()
  resetSseResumeStreamState()
  sseResumeFormError.value = ''
  sseResumeForm.executionId = ''
  sseResumeForm.lastEventId = ''
  sseResumeForm.autoDisconnectAfter = '3'
  executions.value = []
  executionsError.value = null
}

onMounted(() => {
  aguiApprover.value = contextStore.userId || 'agui-operator'
  void loadAll()
})

watch(
  () => contextStore.version,
  () => {
    resetLocalState()
    protocolStore.reset()
    void loadAll()
  },
)

onBeforeUnmount(() => {
  detachAgUiStream()
  detachSseResume()
})
</script>

<template>
  <section class="console-panel protocol-panel">
    <header class="view-header">
      <div>
        <h2>协议适配</h2>
        <p>
          协议总览与 SSE 连接统计、MCP 工具发现与调用（支持单帧 SSE）、A2A Agent 卡片/任务与链式协同、
          AG-UI 运行与事件流审批，以及通用 SSE 断线续传演示。
        </p>
      </div>
      <div class="view-actions">
        <button type="button" class="btn" :disabled="protocolStore.loading" @click="loadAll">
          {{ protocolStore.loading ? '刷新中…' : '刷新全部' }}
        </button>
      </div>
    </header>

    <!-- 协议总览与 SSE 连接统计 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>协议总览与 SSE 连接统计</h3>
          <span class="panel-hint">
            当前租户 {{ contextStore.tenantId }} · 点击“刷新全部”更新统计
          </span>
        </div>
      </header>
      <StatePanel
        :loading="protocolStore.overviewLoading"
        :error="protocolStore.overviewError"
        :empty="!protocolStore.overview"
        loading-text="正在加载协议总览…"
        empty-text="暂无协议总览数据"
        compact
        @retry="protocolStore.loadOverview()"
      >
        <div class="metric-grid">
          <div v-for="card in overviewCards" :key="card.label" class="metric-card">
            <span class="metric-label">{{ card.label }}</span>
            <span class="metric-value">{{ card.value }}</span>
            <span class="metric-sub">{{ card.sub }}</span>
          </div>
        </div>
      </StatePanel>

      <div class="protocol-subsection">
        <h4 class="sub-title">SSE 连接统计（/api/protocol/sse/{executionId}）</h4>
        <StatePanel
          :loading="protocolStore.sseConnectionsLoading"
          :error="protocolStore.sseConnectionsError"
          :empty="!protocolStore.sseConnections"
          loading-text="正在加载 SSE 连接统计…"
          empty-text="暂无 SSE 连接统计"
          compact
          @retry="protocolStore.loadSseConnections()"
        >
          <KeyValueList :items="sseConnectionsItems" :columns="2" />
        </StatePanel>
      </div>
    </section>

    <!-- MCP 工具发现与调用 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>MCP 工具发现与调用</h3>
          <span class="panel-hint">POST {{ MCP_ENDPOINT }} · JSON-RPC 2.0 · 可切换单帧 SSE</span>
        </div>
        <div class="panel-actions">
          <button
            type="button"
            class="btn btn--sm"
            :disabled="protocolStore.overviewLoading"
            @click="protocolStore.loadOverview()"
          >
            刷新工具数
          </button>
        </div>
      </header>

      <div class="panel-grid panel-grid--even">
        <form class="protocol-form" @submit.prevent="handleInvokeMcp">
          <div class="field-grid">
            <label class="field">
              <span class="field-label">请求模式</span>
              <select v-model="mcpForm.mode" class="input">
                <option value="list">tools/list（工具发现）</option>
                <option value="call">tools/call（工具调用）</option>
                <option value="raw">原始 JSON-RPC</option>
              </select>
            </label>
            <label class="field">
              <span class="field-label">X-Agent-Id（可选）</span>
              <input
                v-model="mcpForm.agentId"
                class="input"
                type="text"
                placeholder="如 console-agent"
              />
            </label>
            <label class="field">
              <span class="field-label">X-Execution-Id（可选）</span>
              <input
                v-model="mcpForm.executionId"
                class="input"
                type="text"
                placeholder="执行标识"
              />
            </label>
          </div>

          <template v-if="mcpForm.mode === 'call'">
            <label class="field">
              <span class="field-label">工具名 name</span>
              <input
                v-model="mcpForm.toolName"
                class="input"
                type="text"
                placeholder="如 report.generate"
              />
            </label>
            <label class="field">
              <span class="field-label">arguments（JSON 对象）</span>
              <textarea
                v-model="mcpForm.argsJson"
                class="input textarea"
                rows="4"
                spellcheck="false"
              ></textarea>
            </label>
          </template>
          <label v-else-if="mcpForm.mode === 'raw'" class="field">
            <span class="field-label">原始 JSON-RPC 请求体</span>
            <textarea
              v-model="mcpForm.rawJson"
              class="input textarea"
              rows="7"
              spellcheck="false"
            ></textarea>
          </label>
          <p v-else class="field-hint">
            tools/list 将自动构造 {"jsonrpc":"2.0","id":"tools-list-…","method":"tools/list"} 请求体。
          </p>

          <label class="checkbox-field">
            <input v-model="mcpForm.sse" type="checkbox" />
            <span>单帧 SSE（Accept: text/event-stream，解析 event/data 帧）</span>
          </label>

          <div class="form-actions">
            <button type="submit" class="btn btn--primary" :disabled="protocolStore.mcpLoading">
              {{
                protocolStore.mcpLoading
                  ? '调用中…'
                  : mcpForm.mode === 'list'
                    ? '调用 tools/list'
                    : mcpForm.mode === 'call'
                      ? '调用 tools/call'
                      : '发送原始请求'
              }}
            </button>
            <span class="panel-hint">
              Accept: {{ mcpForm.sse ? 'text/event-stream' : 'application/json' }}
            </span>
          </div>
          <div v-if="mcpFormError" class="inline-warning">{{ mcpFormError }}</div>
          <JsonViewer :value="mcpRequestPreview" title="请求体预览" :max-height="180" compact />
        </form>

        <div class="protocol-result">
          <StatePanel
            :loading="protocolStore.mcpLoading"
            :error="protocolStore.mcpError"
            :empty="!protocolStore.mcpResult"
            loading-text="正在调用 MCP 端点…"
            empty-text="尚未发起 MCP 请求，点击左侧按钮调用 tools/list 或 tools/call"
            compact
            @retry="handleInvokeMcp"
          >
            <template v-if="protocolStore.mcpResult">
              <div class="chip-row">
                <span class="chip" :class="protocolStore.mcpResult.sse ? 'chip--success' : ''">
                  {{ protocolStore.mcpResult.sse ? '单帧 SSE 响应' : 'JSON 响应' }}
                </span>
                <span v-if="protocolStore.mcpResult.frame" class="chip chip--mono">
                  event={{ protocolStore.mcpResult.frame.event }}
                </span>
                <span v-if="protocolStore.mcpResult.frame" class="chip chip--mono">
                  id={{ protocolStore.mcpResult.frame.id || '—' }}
                </span>
                <span v-if="protocolStore.mcpResult.frame" class="chip chip--mono">
                  seq={{ protocolStore.mcpResult.frame.seq ?? '—' }}
                </span>
                <span
                  v-if="protocolStore.mcpResult.response?.error"
                  class="chip chip--danger"
                >
                  JSON-RPC 错误 {{ protocolStore.mcpResult.response?.error?.code }}
                </span>
              </div>
              <KeyValueList :items="mcpResponseItems" :columns="1" />
              <JsonViewer
                v-if="protocolStore.mcpResult.response"
                :value="protocolStore.mcpResult.response"
                title="JSON-RPC 响应"
                :max-height="260"
                compact
              />
              <JsonViewer
                v-if="protocolStore.mcpResult.frame"
                :value="mcpFramePayload"
                title="SSE 帧 data"
                :max-height="220"
                compact
              />
              <JsonViewer
                :value="protocolStore.mcpResult.raw"
                title="原始响应文本"
                :max-height="180"
                compact
              />
            </template>
          </StatePanel>
        </div>
      </div>
    </section>

    <!-- A2A Agent 卡片与任务列表 -->
    <div class="panel-grid panel-grid--even">
      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>A2A Agent 卡片</h3>
            <span class="panel-hint">
              GET /api/protocol/a2a/agents · 共 {{ protocolStore.agentCards.length }} 个
            </span>
          </div>
          <div class="panel-actions">
            <button
              type="button"
              class="btn btn--sm"
              :disabled="protocolStore.agentCardsLoading"
              @click="protocolStore.discoverA2AAgents()"
            >
              {{ protocolStore.agentCardsLoading ? '发现中…' : '发现 Agent' }}
            </button>
          </div>
        </header>
        <StatePanel
          :loading="protocolStore.agentCardsLoading"
          :error="protocolStore.agentCardsError"
          :empty="protocolStore.agentCards.length === 0"
          loading-text="正在发现 A2A Agent…"
          empty-text="暂无可用 A2A Agent 卡片"
          compact
          @retry="protocolStore.discoverA2AAgents()"
        >
          <div class="list-stack">
            <button
              v-for="card in protocolStore.agentCards"
              :key="card.agentId"
              type="button"
              class="list-item"
              :class="{ 'is-active': protocolStore.agentCard?.agentId === card.agentId }"
              @click="handleSelectAgentCard(card)"
            >
              <span class="list-item-head">
                <strong>{{ card.name || card.agentId }}</strong>
                <span class="chip chip--mono">{{ card.agentId }}</span>
                <span v-if="card.domain" class="chip">{{ card.domain }}</span>
              </span>
              <span class="list-item-sub">{{ card.description || '暂无描述' }}</span>
              <span class="list-item-sub mono">{{ card.endpoint }}</span>
              <span class="chip-row">
                <span
                  v-for="skill in card.skills"
                  :key="`skill-${card.agentId}-${skill}`"
                  class="chip"
                >
                  skill: {{ skill }}
                </span>
                <span
                  v-for="tool in card.tools"
                  :key="`tool-${card.agentId}-${tool}`"
                  class="chip chip--mono"
                >
                  tool: {{ tool }}
                </span>
              </span>
            </button>
          </div>
        </StatePanel>

        <div class="protocol-subsection">
          <h4 class="sub-title">选中 Agent 卡片详情</h4>
          <div v-if="protocolStore.agentCardError" class="inline-warning">
            {{ errorText(protocolStore.agentCardError) }}
          </div>
          <StatePanel
            :loading="protocolStore.agentCardLoading"
            :empty="!protocolStore.agentCard"
            empty-text="点击上方 Agent 卡片查看详情"
            compact
            :show-retry="false"
          >
            <KeyValueList :items="agentCardItems" :columns="1" />
            <JsonViewer
              v-if="agentCardCapabilities"
              :value="agentCardCapabilities"
              title="capabilities"
              :max-height="180"
              compact
            />
          </StatePanel>
        </div>
      </section>

      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>A2A 任务列表</h3>
            <span class="panel-hint">
              共 {{ protocolStore.a2aTasks.length }} 条 · 点击行查看任务详情
            </span>
          </div>
          <div class="panel-actions">
            <button
              type="button"
              class="btn btn--sm"
              :disabled="protocolStore.a2aTasksLoading"
              @click="protocolStore.loadA2ATasks()"
            >
              {{ protocolStore.a2aTasksLoading ? '刷新中…' : '刷新任务' }}
            </button>
          </div>
        </header>
        <StatePanel
          :loading="protocolStore.a2aTasksLoading"
          :error="protocolStore.a2aTasksError"
          :empty="protocolStore.a2aTasks.length === 0"
          loading-text="正在加载 A2A 任务…"
          empty-text="暂无 A2A 任务，可触发下方链式协同演示"
          compact
          @retry="protocolStore.loadA2ATasks()"
        >
          <div class="table-wrap scroll-box">
            <table class="data-table">
              <thead>
                <tr>
                  <th>taskId</th>
                  <th>来源 → 目标 Agent</th>
                  <th>状态</th>
                  <th>depth / budget</th>
                  <th>chainId</th>
                  <th>创建时间</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="task in protocolStore.a2aTasks"
                  :key="task.taskId"
                  class="is-clickable"
                  :class="{ 'is-active': selectedA2ATask?.taskId === task.taskId }"
                  @click="handleSelectA2ATask(task.taskId)"
                >
                  <td class="mono">{{ task.taskId }}</td>
                  <td class="mono">
                    {{ task.sourceAgentId ?? '—' }} → {{ task.targetAgentId ?? '—' }}
                  </td>
                  <td><StatusTag :status="task.status" size="sm" /></td>
                  <td class="mono">{{ task.depth }} / {{ task.budget }}</td>
                  <td class="mono">{{ task.chainId ?? '—' }}</td>
                  <td class="mono">{{ formatTimestamp(task.createdAtMillis) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </StatePanel>

        <div class="protocol-subsection">
          <h4 class="sub-title">任务详情</h4>
          <div v-if="protocolStore.a2aTaskError" class="inline-warning">
            {{ errorText(protocolStore.a2aTaskError) }}
          </div>
          <StatePanel
            :loading="protocolStore.a2aTaskLoading"
            :empty="!selectedA2ATask"
            empty-text="点击上方任务行查看详情"
            compact
            :show-retry="false"
          >
            <template v-if="selectedA2ATask">
              <KeyValueList :items="selectedA2ATaskItems" :columns="1" />
              <div v-if="selectedA2ATask.input" class="detail-block">
                <span class="field-label">input</span>
                <pre class="raw-block">{{ selectedA2ATask.input }}</pre>
              </div>
              <div v-if="selectedA2ATask.result" class="detail-block">
                <span class="field-label">result</span>
                <pre class="raw-block">{{ selectedA2ATask.result }}</pre>
              </div>
            </template>
          </StatePanel>
        </div>
      </section>
    </div>

    <!-- A2A 链式协同 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>A2A 链式协同</h3>
          <span class="panel-hint">
            触发多 Agent 链并展示子任务状态与来源/目标 Agent
          </span>
        </div>
      </header>

      <form class="protocol-form" @submit.prevent="handleTriggerDemoChain">
        <div class="field-grid">
          <label class="field field--wide">
            <span class="field-label">链路输入 input</span>
            <input
              v-model="chainForm.input"
              class="input"
              type="text"
              placeholder="A2A 链式协同演示输入"
            />
          </label>
          <label class="field">
            <span class="field-label">预算 budget</span>
            <input v-model="chainForm.budget" class="input" type="number" min="1" step="1" />
          </label>
        </div>
        <div class="form-actions">
          <button
            type="submit"
            class="btn btn--primary"
            :disabled="protocolStore.demoChainLoading"
          >
            {{ protocolStore.demoChainLoading ? '协同运行中…' : '触发链式协同演示' }}
          </button>
          <button
            type="button"
            class="btn"
            :disabled="protocolStore.a2aChainsLoading"
            @click="protocolStore.loadA2AChains()"
          >
            刷新链列表
          </button>
        </div>
        <div v-if="chainFormError" class="inline-warning">{{ chainFormError }}</div>
        <div v-if="protocolStore.demoChainError" class="inline-warning">
          触发失败：{{ errorText(protocolStore.demoChainError) }}
        </div>
      </form>

      <div class="panel-grid panel-grid--wide-left">
        <div class="protocol-column">
          <h4 class="sub-title">链路列表（{{ protocolStore.a2aChains.length }}）</h4>
          <StatePanel
            :loading="protocolStore.a2aChainsLoading"
            :error="protocolStore.a2aChainsError"
            :empty="protocolStore.a2aChains.length === 0"
            loading-text="正在加载 A2A 链…"
            empty-text="暂无 A2A 链，点击上方按钮触发链式协同演示"
            compact
            @retry="protocolStore.loadA2AChains()"
          >
            <div class="table-wrap scroll-box">
              <table class="data-table">
                <thead>
                  <tr>
                    <th>chainId</th>
                    <th>状态</th>
                    <th>子任务数</th>
                    <th>创建时间</th>
                  </tr>
                </thead>
                <tbody>
                  <tr
                    v-for="chain in protocolStore.a2aChains"
                    :key="chain.chainId"
                    class="is-clickable"
                    :class="{ 'is-active': selectedChain?.chainId === chain.chainId }"
                    @click="handleSelectChain(chain.chainId)"
                  >
                    <td class="mono">{{ chain.chainId }}</td>
                    <td><StatusTag :status="chain.status" size="sm" /></td>
                    <td class="mono">{{ chain.taskCount }}</td>
                    <td class="mono">{{ formatTimestamp(chain.createdAtMillis) }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </StatePanel>
        </div>

        <div class="protocol-column">
          <header class="chain-detail-head">
            <h4 class="sub-title">链路详情</h4>
            <button
              v-if="selectedChain"
              type="button"
              class="btn btn--sm"
              :disabled="protocolStore.a2aChainLoading"
              @click="handleSelectChain(selectedChain.chainId)"
            >
              {{ protocolStore.a2aChainLoading ? '刷新中…' : '刷新链详情' }}
            </button>
          </header>
          <div v-if="protocolStore.a2aChainError" class="inline-warning">
            {{ errorText(protocolStore.a2aChainError) }}
          </div>
          <StatePanel
            :loading="protocolStore.a2aChainLoading"
            :empty="!selectedChain"
            empty-text="选择左侧链路或触发链式协同演示后查看链详情"
            compact
            :show-retry="false"
          >
            <template v-if="selectedChain">
              <KeyValueList :items="selectedChainItems" :columns="1" />
              <div class="chip-row">
                <span class="chip chip--mono">chainId {{ selectedChain.chainId }}</span>
                <StatusTag :status="selectedChain.status" size="sm" />
                <span class="chip">子任务 {{ selectedChainTasks.length }}</span>
              </div>
              <div class="table-wrap scroll-box">
                <table class="data-table">
                  <thead>
                    <tr>
                      <th>depth</th>
                      <th>taskId</th>
                      <th>来源 → 目标 Agent</th>
                      <th>状态</th>
                      <th>budget</th>
                      <th>失败信息</th>
                      <th>创建 / 完成</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr
                      v-for="task in selectedChainTasks"
                      :key="task.taskId"
                      class="is-clickable"
                      :class="{ 'is-active': selectedA2ATask?.taskId === task.taskId }"
                      @click="handleSelectA2ATask(task.taskId)"
                    >
                      <td class="mono">{{ task.depth }}</td>
                      <td class="mono">{{ task.taskId }}</td>
                      <td class="mono">
                        {{ task.sourceAgentId ?? '—' }} → {{ task.targetAgentId ?? '—' }}
                      </td>
                      <td><StatusTag :status="task.status" size="sm" /></td>
                      <td class="mono">{{ task.budget }}</td>
                      <td>
                        <span
                          v-if="task.failureNode || task.failureReason || task.errorCode"
                          class="failure-text"
                        >
                          {{ task.failureNode ?? '' }} {{ task.failureReason ?? '' }}
                          {{ task.errorCode ?? '' }}
                        </span>
                        <span v-else>—</span>
                      </td>
                      <td class="mono">
                        {{ formatTimestamp(task.createdAtMillis) }}<br />
                        {{ task.finishedAtMillis > 0 ? formatTimestamp(task.finishedAtMillis) : '—' }}
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </template>
          </StatePanel>
        </div>
      </div>
    </section>

    <!-- AG-UI 运行列表与创建 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>AG-UI 运行清单与创建</h3>
          <span class="panel-hint">
            GET /api/protocol/agui/runs · POST /api/protocol/agui/runs · 共
            {{ protocolStore.aguiRuns.length }} 条
          </span>
        </div>
        <div class="panel-actions">
          <button
            type="button"
            class="btn btn--sm"
            :disabled="protocolStore.aguiRunsLoading"
            @click="protocolStore.loadAgUiRuns()"
          >
            {{ protocolStore.aguiRunsLoading ? '刷新中…' : '刷新运行列表' }}
          </button>
        </div>
      </header>

      <form class="protocol-form" @submit.prevent="handleStartAgUiRun">
        <div class="field-grid">
          <label class="field">
            <span class="field-label">agentId</span>
            <input
              v-model="aguiRunForm.agentId"
              class="input"
              type="text"
              placeholder="console-approval-agent"
            />
          </label>
          <label class="field">
            <span class="field-label">sessionId（可选）</span>
            <input v-model="aguiRunForm.sessionId" class="input" type="text" placeholder="会话标识" />
          </label>
          <label class="field">
            <span class="field-label">executionId（可选）</span>
            <input v-model="aguiRunForm.executionId" class="input" type="text" placeholder="执行标识" />
          </label>
          <label class="field">
            <span class="field-label">role（可选）</span>
            <input v-model="aguiRunForm.role" class="input" type="text" placeholder="TENANT_USER" />
          </label>
          <label class="field">
            <span class="field-label">maxIterations（可选）</span>
            <input v-model="aguiRunForm.maxIterations" class="input" type="number" min="1" step="1" />
          </label>
          <label class="field">
            <span class="field-label">tokenBudget（可选）</span>
            <input v-model="aguiRunForm.tokenBudget" class="input" type="number" min="1" step="1" />
          </label>
          <label class="field">
            <span class="field-label">timeoutMs（可选）</span>
            <input v-model="aguiRunForm.timeoutMs" class="input" type="number" min="1" step="1" />
          </label>
        </div>
        <label class="field">
          <span class="field-label">运行输入 input</span>
          <textarea
            v-model="aguiRunForm.input"
            class="input textarea"
            rows="2"
            spellcheck="false"
          ></textarea>
        </label>
        <div class="form-actions">
          <button type="submit" class="btn btn--primary" :disabled="protocolStore.aguiRunLoading">
            {{ protocolStore.aguiRunLoading ? '创建中…' : '创建 AG-UI 运行' }}
          </button>
          <button
            type="button"
            class="btn"
            :disabled="protocolStore.aguiApprovalLoading"
            @click="handleStartDemoApproval"
          >
            {{ protocolStore.aguiApprovalLoading ? '触发中…' : '一键触发审批演示' }}
          </button>
          <span class="panel-hint">创建成功后自动连接事件流；等待审批时在下方执行确认/拒绝/中断</span>
        </div>
        <div v-if="aguiRunFormError" class="inline-warning">{{ aguiRunFormError }}</div>
        <div v-if="protocolStore.aguiRunError" class="inline-warning">
          创建运行失败：{{ errorText(protocolStore.aguiRunError) }}
        </div>
        <div v-if="protocolStore.aguiApprovalError" class="inline-warning">
          审批演示触发失败：{{ errorText(protocolStore.aguiApprovalError) }}
        </div>
      </form>

      <div class="panel-grid panel-grid--even">
        <div class="protocol-column">
          <h4 class="sub-title">运行列表</h4>
          <StatePanel
            :loading="protocolStore.aguiRunsLoading"
            :error="protocolStore.aguiRunsError"
            :empty="protocolStore.aguiRuns.length === 0"
            loading-text="正在加载 AG-UI 运行…"
            empty-text="暂无 AG-UI 运行，可创建运行或触发审批演示"
            compact
            @retry="protocolStore.loadAgUiRuns()"
          >
            <div class="table-wrap scroll-box">
              <table class="data-table">
                <thead>
                  <tr>
                    <th>executionId</th>
                    <th>agentId</th>
                    <th>status</th>
                    <th>事件 / lastSeq</th>
                    <th>标记</th>
                    <th>最近事件</th>
                  </tr>
                </thead>
                <tbody>
                  <tr
                    v-for="run in protocolStore.aguiRuns"
                    :key="run.executionId"
                    class="is-clickable"
                    :class="{ 'is-active': aguiTargetExecutionId === run.executionId }"
                    @click="handleSelectAgUiRun(run.executionId)"
                  >
                    <td class="mono">{{ run.executionId }}</td>
                    <td class="mono">{{ run.agentId ?? '—' }}</td>
                    <td><StatusTag :status="run.status" size="sm" /></td>
                    <td class="mono">{{ run.eventCount }} / {{ run.lastSeq }}</td>
                    <td>
                      <span class="chip-row">
                        <span v-if="run.active" class="chip chip--success">活跃</span>
                        <span v-if="run.terminal" class="chip">终态</span>
                        <span v-if="run.pendingApproval" class="chip chip--warning">待审批</span>
                      </span>
                    </td>
                    <td>
                      <span class="mono">{{ run.lastEventType ?? '—' }}</span>
                      <br />
                      <span class="mono">{{ formatTimestamp(run.lastEventTimestampMillis) }}</span>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </StatePanel>
        </div>

        <div class="protocol-column">
          <h4 class="sub-title">最近创建与审批演示结果</h4>
          <div v-if="aguiRunItems.length > 0" class="protocol-result">
            <span class="field-label">最近创建的运行</span>
            <KeyValueList :items="aguiRunItems" :columns="1" />
          </div>
          <div v-if="aguiApprovalItems.length > 0" class="protocol-result">
            <span class="field-label">审批演示起点</span>
            <KeyValueList :items="aguiApprovalItems" :columns="1" />
          </div>
          <p v-if="aguiRunItems.length === 0 && aguiApprovalItems.length === 0" class="empty-hint">
            创建运行或触发审批演示后在此展示 executionId、traceId 与状态
          </p>
        </div>
      </div>
    </section>

    <!-- AG-UI 事件流与审批命令 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>AG-UI 事件流与审批命令</h3>
          <span class="panel-hint">
            事件流连接、Last-Event-ID 续传与等待审批时的确认/拒绝/中断命令
          </span>
        </div>
        <div class="panel-actions">
          <span
            class="chip"
            :class="
              aguiPhase === 'streaming'
                ? 'chip--success'
                : aguiPhase === 'error'
                  ? 'chip--danger'
                  : ''
            "
          >
            流状态：{{ phaseLabel(aguiPhase) }}
          </span>
          <button
            type="button"
            class="btn btn--sm"
            :disabled="!aguiTargetExecutionId || protocolStore.aguiEventsLoading"
            @click="handleSelectAgUiRun(aguiTargetExecutionId)"
          >
            重新加载历史事件
          </button>
        </div>
      </header>

      <div class="field-grid">
        <label class="field field--wide">
          <span class="field-label">目标 executionId</span>
          <input
            v-model="aguiTargetExecutionId"
            class="input"
            type="text"
            placeholder="选择上方运行或直接粘贴 executionId"
          />
        </label>
      </div>

      <div v-if="aguiEndpoints" class="endpoint-list">
        <div class="endpoint-row">
          <span class="field-label">历史事件</span>
          <code class="inline-code">GET {{ aguiEndpoints.events }}</code>
        </div>
        <div class="endpoint-row">
          <span class="field-label">事件流（SSE）</span>
          <code class="inline-code">GET {{ aguiEndpoints.stream }}</code>
        </div>
        <div class="endpoint-row">
          <span class="field-label">审批命令</span>
          <code class="inline-code">POST {{ aguiEndpoints.commands }}</code>
        </div>
      </div>

      <div class="stream-toolbar">
        <div class="form-actions">
          <button
            type="button"
            class="btn btn--primary"
            :disabled="
              !aguiTargetExecutionId || aguiPhase === 'connecting' || aguiPhase === 'streaming'
            "
            @click="handleConnectAgUiStream(false)"
          >
            从头连接事件流
          </button>
          <button
            type="button"
            class="btn"
            :disabled="!aguiTargetExecutionId || !aguiLastEventId"
            @click="handleConnectAgUiStream(true)"
          >
            以 Last-Event-ID 续传
          </button>
          <button
            type="button"
            class="btn btn--danger"
            :disabled="aguiPhase !== 'connecting' && aguiPhase !== 'streaming'"
            @click="handleDisconnectAgUiStream"
          >
            断开事件流
          </button>
        </div>
        <div class="chip-row">
          <span class="chip">阶段：{{ phaseLabel(aguiPhase) }}</span>
          <span class="chip">关闭原因：{{ closeReasonLabel(aguiCloseReason) }}</span>
          <span class="chip chip--mono">Last-Event-ID={{ aguiLastEventId || '—' }}</span>
          <span class="chip chip--mono">maxSeq={{ aguiMaxSeq }}</span>
          <span class="chip chip--mono">已接收 {{ aguiDeliveredCount }}</span>
          <span class="chip chip--mono">已追加 {{ aguiAppendedCount }}</span>
        </div>
        <div v-if="aguiStreamControlError" class="inline-warning">{{ aguiStreamControlError }}</div>
        <div v-if="aguiStreamError" class="inline-warning">
          事件流错误：{{ errorText(aguiStreamError) }}
        </div>
        <div v-if="protocolStore.aguiEventsError" class="inline-warning">
          历史事件加载失败：{{ errorText(protocolStore.aguiEventsError) }}
        </div>
      </div>

      <div class="panel-grid">
        <div class="protocol-column">
          <KeyValueList
            v-if="aguiEventsMetaItems.length > 0"
            :items="aguiEventsMetaItems"
            :columns="2"
          />
          <EventTimeline
            :entries="aguiTimelineEntries"
            title="AG-UI 事件时间线"
            :loading="protocolStore.aguiEventsLoading && aguiStreamEvents.length === 0"
            empty-text="尚未加载事件：选择运行、创建运行或连接事件流"
            :max-height="420"
          >
            <template #header>
              <span class="chip">历史事件 {{ protocolStore.aguiEvents?.events.length ?? 0 }}</span>
              <span class="chip">流式事件 {{ aguiStreamEvents.length }}</span>
            </template>
          </EventTimeline>
        </div>

        <div class="protocol-column">
          <div class="approval-box">
            <h4 class="sub-title">等待处理的人工审批</h4>
            <template v-if="pendingApprovalInfo">
              <div class="chip-row">
                <span class="chip chip--warning">等待审批</span>
                <span class="chip chip--mono">seq #{{ pendingApprovalInfo.seq }}</span>
              </div>
              <KeyValueList :items="pendingApprovalItems" :columns="1" />
            </template>
            <p v-else class="empty-hint">当前没有待处理的审批节点</p>

            <div class="field-grid">
              <label class="field">
                <span class="field-label">审批人 approver</span>
                <input v-model="aguiApprover" class="input" type="text" placeholder="agui-operator" />
              </label>
              <label class="field">
                <span class="field-label">原因 reason（可选）</span>
                <input v-model="aguiReason" class="input" type="text" placeholder="审批意见或拒绝理由" />
              </label>
            </div>
            <div class="form-actions">
              <button
                type="button"
                class="btn btn--primary"
                :disabled="!pendingApprovalInfo || protocolStore.aguiCommandLoading"
                @click="handleAgUiCommand('confirm-approval')"
              >
                确认审批
              </button>
              <button
                type="button"
                class="btn btn--danger"
                :disabled="!pendingApprovalInfo || protocolStore.aguiCommandLoading"
                @click="handleAgUiCommand('reject-approval')"
              >
                拒绝审批
              </button>
              <button
                type="button"
                class="btn"
                :disabled="!aguiTargetExecutionId || protocolStore.aguiCommandLoading"
                @click="handleAgUiCommand('interrupt')"
              >
                中断运行
              </button>
            </div>
            <div v-if="aguiCommandFormError" class="inline-warning">{{ aguiCommandFormError }}</div>
            <div v-if="protocolStore.aguiCommandError" class="inline-warning">
              命令失败：{{ errorText(protocolStore.aguiCommandError) }}
            </div>
          </div>

          <div v-if="aguiCommandResultItems.length > 0" class="protocol-result">
            <h4 class="sub-title">最近一次命令结果</h4>
            <KeyValueList :items="aguiCommandResultItems" :columns="1" />
          </div>
        </div>
      </div>
    </section>

    <!-- 通用 SSE 断线续传演示 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>通用 SSE 断线续传演示</h3>
          <span class="panel-hint">
            连接 /api/protocol/sse/{executionId}，中途主动断开后以 Last-Event-ID 重连，仅追加断点之后的事件并校验 seq 连续性
          </span>
        </div>
        <div class="panel-actions">
          <button
            type="button"
            class="btn btn--sm"
            :disabled="executionsLoading"
            @click="loadExecutionHistory"
          >
            {{ executionsLoading ? '刷新中…' : '刷新历史执行' }}
          </button>
        </div>
      </header>

      <div class="protocol-subsection">
        <h4 class="sub-title">预置场景 sse-resume</h4>
        <div class="form-actions">
          <button
            type="button"
            class="btn btn--primary"
            :disabled="sseScenarioRunning"
            @click="handleRunSseResumeScenario"
          >
            {{ sseScenarioRunning ? '场景运行中…' : '运行 sse-resume 场景' }}
          </button>
          <span class="panel-hint">
            场景会生成带事件历史与 SSE 端点的执行，并自动回填 executionId
          </span>
        </div>
        <div v-if="sseScenarioError" class="inline-warning">
          场景执行失败：{{ errorText(sseScenarioError) }}
        </div>
        <KeyValueList v-if="sseScenarioItems.length > 0" :items="sseScenarioItems" :columns="2" />
      </div>

      <form class="protocol-form" @submit.prevent="handleSseResumeConnect">
        <div class="field-grid">
          <label class="field field--wide">
            <span class="field-label">executionId</span>
            <input
              v-model="sseResumeForm.executionId"
              class="input"
              type="text"
              placeholder="运行 sse-resume 场景、选择下方历史执行或手动输入"
            />
          </label>
          <label class="field">
            <span class="field-label">Last-Event-ID（可选）</span>
            <input
              v-model="sseResumeForm.lastEventId"
              class="input"
              type="text"
              placeholder="如 executionId:3"
            />
          </label>
          <label class="field">
            <span class="field-label">自动断开条数（0 = 不自动断开）</span>
            <input
              v-model="sseResumeForm.autoDisconnectAfter"
              class="input"
              type="number"
              min="0"
              step="1"
            />
          </label>
        </div>
        <div class="form-actions">
          <button type="submit" class="btn btn--primary" :disabled="sseResumeIsActive">
            {{ sseResumeIsActive ? '连接中…' : '连接 SSE 流' }}
          </button>
          <button
            type="button"
            class="btn"
            :disabled="!sseResumeLastEventId || sseResumeIsActive"
            @click="handleSseResumeResume"
          >
            以 Last-Event-ID 续传
          </button>
          <button
            type="button"
            class="btn btn--danger"
            :disabled="!sseResumeIsActive"
            @click="handleSseResumeDisconnect"
          >
            主动断开连接
          </button>
          <span class="panel-hint">
            步骤：连接 → 达到自动断开条数后中断 → 点击“以 Last-Event-ID 续传”
          </span>
        </div>
        <div v-if="sseResumeFormError" class="inline-warning">{{ sseResumeFormError }}</div>
      </form>

      <div class="stream-toolbar">
        <div class="chip-row">
          <span
            class="chip"
            :class="
              sseResumePhase === 'streaming'
                ? 'chip--success'
                : sseResumePhase === 'error'
                  ? 'chip--danger'
                  : ''
            "
          >
            流状态：{{ phaseLabel(sseResumePhase) }}
          </span>
          <span class="chip">关闭原因：{{ closeReasonLabel(sseResumeCloseReason) }}</span>
          <span class="chip chip--mono">端点 {{ sseResumeEndpoint }}</span>
          <span class="chip chip--mono">轮次 {{ sseResumeRounds }}</span>
          <span class="chip chip--mono">Last-Event-ID={{ sseResumeLastEventId || '—' }}</span>
          <span class="chip chip--mono">maxSeq={{ sseResumeMaxSeq }}</span>
          <span class="chip chip--mono">已接收 {{ sseResumeDelivered }}</span>
          <span class="chip chip--mono">已追加 {{ sseResumeAppended }}</span>
          <span class="chip chip--mono">跳过重复 {{ sseResumeSkipped }}</span>
          <span
            class="chip"
            :class="{
              'chip--success': sseResumeSeqSummary.tone === 'success',
              'chip--warning': sseResumeSeqSummary.tone === 'warning',
              'chip--danger': sseResumeSeqSummary.tone === 'danger',
            }"
          >
            {{ sseResumeSeqSummary.label }}
          </span>
        </div>
        <div v-if="sseResumeDisconnectReason" class="inline-success">
          {{ sseResumeDisconnectReason }}
        </div>
        <div v-if="sseResumeError" class="inline-warning">
          连接失败：{{ errorText(sseResumeError) }}
        </div>
        <div v-if="sseResumeSeqChips.length > 0" class="chip-row">
          <span
            v-for="chip in sseResumeSeqChips"
            :key="chip.key"
            class="chip"
            :class="{
              'chip--mono': chip.tone === 'success',
              'chip--warning': chip.tone === 'warning',
              'chip--danger': chip.tone === 'danger',
            }"
            :title="chip.title"
          >
            {{ chip.label }}
          </span>
        </div>
      </div>

      <div class="panel-grid panel-grid--wide-left">
        <div class="protocol-column">
          <h4 class="sub-title">历史执行（{{ executions.length }}）</h4>
          <StatePanel
            :loading="executionsLoading"
            :error="executionsError"
            :empty="executions.length === 0"
            loading-text="正在加载历史执行…"
            empty-text="暂无历史执行，可先运行 sse-resume 场景或前往 Agent 面板发起执行"
            compact
            @retry="loadExecutionHistory"
          >
            <div class="list-stack">
              <button
                v-for="execution in executions"
                :key="execution.executionId"
                type="button"
                class="list-item"
                :class="{ 'is-active': sseResumeTargetId === execution.executionId }"
                @click="handleSelectExecutionForSse(execution.executionId)"
              >
                <span class="list-item-head">
                  <span class="mono">{{ execution.executionId }}</span>
                  <StatusTag :status="execution.status" size="sm" />
                  <span class="chip">{{ execution.agentId }}</span>
                </span>
                <span class="list-item-sub">
                  {{
                    execution.conclusion ||
                    execution.terminationReason ||
                    execution.errorCode ||
                    '（无结论摘要）'
                  }}
                </span>
                <span class="list-item-sub mono">
                  {{ formatTimestamp(execution.startedAt) || '—' }} · 耗时
                  {{ execution.elapsedMs }}ms · 事件 {{ execution.eventCount }}
                </span>
              </button>
            </div>
          </StatePanel>
        </div>

        <div class="protocol-column">
          <h4 class="sub-title">续传事件时间线</h4>
          <EventTimeline
            :entries="sseResumeTimelineEntries"
            title="SSE 续传事件"
            empty-text="连接 SSE 流后在此查看事件；断线续传时仅追加新事件并校验 seq 连续性"
            :max-height="420"
          />
        </div>
      </div>
    </section>
  </section>
</template>

<style scoped>
.protocol-panel {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.protocol-subsection {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding-top: 10px;
  border-top: 1px dashed var(--harness-border);
}

.protocol-form {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.protocol-result {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
}

.protocol-column {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-width: 0;
}

.field--wide {
  grid-column: span 2;
}

.chain-detail-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.detail-block {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.raw-block {
  margin: 0;
  padding: 8px 10px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #f8fafc;
  color: var(--harness-text);
  font-family: var(--harness-font-mono);
  font-size: 12px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 200px;
  overflow: auto;
}

.failure-text {
  color: var(--harness-danger);
  font-size: 12px;
  word-break: break-word;
}

.endpoint-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px 12px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #f8fafc;
}

.endpoint-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  min-width: 0;
}

.stream-toolbar {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-width: 0;
}

.approval-box {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px;
  border: 1px solid var(--harness-border);
  border-radius: var(--harness-radius);
  background: #ffffff;
  min-width: 0;
}

.approval-box .sub-title {
  margin: 0;
}

@media (max-width: 720px) {
  .field--wide {
    grid-column: auto;
  }
}
</style>
