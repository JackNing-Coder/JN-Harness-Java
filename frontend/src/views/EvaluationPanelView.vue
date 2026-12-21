<script setup lang="ts">
/**
 * 质量评测面板：
 * - 概览：数据集/任务计数、分层与状态分布、最近门禁 latestGate 与回归映射数量。
 * - 数据集：列表与创建（名称/层/目标 Agent/用例 JSON/备注）。
 * - 任务：筛选（layer/datasetId/agentId）、创建与重跑、RUNNING 轮询（1.5s，刷新列表与选中任务直至终态）。
 * - 报告：passed/blocksRelease/baselineUpdated/regressed 徽标、分层指标、基线对比 metricDeltas 与用例结果。
 * - 回归：映射管理、触发变更回归（自动生成任务/报告/isReleaseBlocked）与变更详情查询。
 * - 基线：按 layer+datasetId(+agentId) 查询；404 视为暂无基线。
 * - 趋势：ECharts 折线图按时间展示指标变化。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import type { EChartsCoreOption } from 'echarts/core'
import EChart from '../components/common/EChart.vue'
import JsonViewer from '../components/common/JsonViewer.vue'
import KeyValueList from '../components/common/KeyValueList.vue'
import StatePanel from '../components/common/StatePanel.vue'
import StatusTag from '../components/common/StatusTag.vue'
import { formatTimestamp, type KeyValueItem } from '../components/common/types'
import type { EvaluationTaskQuery } from '../api/console'
import type {
  EvaluationCaseRequest,
  EvaluationDatasetCreateRequest,
  EvaluationDatasetDto,
  EvaluationGateDto,
  EvaluationReportDto,
  EvaluationTaskCreateRequest,
  RegressionMappingCreateRequest,
  RegressionTriggerRequest,
} from '../api/types'
import { useEvaluationStore } from '../stores/evaluation'
import { useContextStore } from '../stores/context'

const evaluationStore = useEvaluationStore()
const contextStore = useContextStore()

const LAYER_OPTIONS: ReadonlyArray<string> = ['RAG', 'AGENT']
const POLL_INTERVAL_MS = 1500
const POLL_MAX_ATTEMPTS = 40

interface ChangeTypeOption {
  value: string
  label: string
  layer: string
}

const CHANGE_TYPE_OPTIONS: ReadonlyArray<ChangeTypeOption> = [
  { value: 'RAG_CONFIG', label: 'RAG_CONFIG（检索配置 · RAG 层）', layer: 'RAG' },
  { value: 'PROMPT', label: 'PROMPT（提示词 · Agent 层）', layer: 'AGENT' },
  { value: 'MODEL_ROUTE', label: 'MODEL_ROUTE（模型路由 · Agent 层）', layer: 'AGENT' },
  { value: 'TOOL_DEFINITION', label: 'TOOL_DEFINITION（工具定义 · Agent 层）', layer: 'AGENT' },
]

// ---------------------------------------------------------------------------
// 通用辅助
// ---------------------------------------------------------------------------

function formatNumber(value: number | undefined | null): string {
  if (value === undefined || value === null || Number.isNaN(value)) {
    return '-'
  }
  return new Intl.NumberFormat('zh-CN').format(value)
}

function formatMetric(value: number | null | undefined): string {
  if (value === null || value === undefined || Number.isNaN(value)) {
    return '-'
  }
  return Number.isInteger(value) ? String(value) : value.toFixed(4)
}

function formatDelta(value: number | null | undefined): string {
  if (value === null || value === undefined || Number.isNaN(value)) {
    return '-'
  }
  if (value === 0) {
    return '0'
  }
  const text = formatMetric(value)
  return value > 0 ? `+${text}` : text
}

function nonEmpty(value: string): string | undefined {
  const trimmed = value.trim()
  return trimmed ? trimmed : undefined
}

function truncate(text: string, max = 80): string {
  if (text.length <= max) {
    return text
  }
  return `${text.slice(0, max)}…`
}

function isPendingStatus(status: string | undefined): boolean {
  return status === 'PENDING' || status === 'RUNNING'
}

function layerOfChangeType(changeType: string): string {
  return CHANGE_TYPE_OPTIONS.find((item) => item.value === changeType)?.layer ?? ''
}

function toNumber(value: unknown): number | null {
  return typeof value === 'number' && Number.isFinite(value) ? value : null
}

function parseOptionalPositiveInt(text: string, fieldName: string): { value?: number; error?: string } {
  const trimmed = text.trim()
  if (!trimmed) {
    return {}
  }
  const parsed = Number(trimmed)
  if (!Number.isInteger(parsed) || parsed <= 0) {
    return { error: `${fieldName} 必须是正整数` }
  }
  return { value: parsed }
}

// ---------------------------------------------------------------------------
// 概览
// ---------------------------------------------------------------------------

const overview = computed(() => evaluationStore.overview)
const latestGate = computed<EvaluationGateDto | null>(() => overview.value?.latestGate ?? null)
const tasksByLayerEntries = computed(() => Object.entries(overview.value?.tasksByLayer ?? {}))
const tasksByStatusEntries = computed(() => Object.entries(overview.value?.tasksByStatus ?? {}))
const latestGateItems = computed<KeyValueItem[]>(() => {
  const gate = latestGate.value
  if (!gate) {
    return []
  }
  return [
    { label: 'reportId', value: gate.reportId, mono: true },
    { label: 'taskId', value: gate.taskId, mono: true },
    { label: 'layer / datasetId', value: `${gate.layer} / ${gate.datasetId}`, mono: true },
    { label: 'agentId', value: gate.agentId ?? '-', mono: true },
    { label: 'generatedAt', value: formatTimestamp(gate.generatedAtMillis) },
    { label: 'conclusion', value: gate.conclusion ?? '-' },
  ]
})

// ---------------------------------------------------------------------------
// 数据集
// ---------------------------------------------------------------------------

const datasetForm = reactive({
  name: '',
  layer: 'RAG',
  description: '',
  targetAgentId: '',
  casesText: '',
  note: '',
})
const datasetFormError = ref('')
const datasetFeedback = ref('')

function resetDatasetForm(): void {
  datasetForm.name = ''
  datasetForm.description = ''
  datasetForm.targetAgentId = ''
  datasetForm.casesText = ''
  datasetForm.note = ''
}

function parseCasesText(text: string): EvaluationCaseRequest[] | undefined {
  const trimmed = text.trim()
  if (!trimmed) {
    return undefined
  }
  let parsed: unknown
  try {
    parsed = JSON.parse(trimmed)
  } catch {
    throw new Error('用例 JSON 解析失败，请检查格式')
  }
  if (!Array.isArray(parsed)) {
    throw new Error('用例 JSON 必须是数组，例如 [{"input":"问题"}]')
  }
  return parsed.map((item, index) => {
    if (typeof item !== 'object' || item === null || Array.isArray(item)) {
      throw new Error(`第 ${index + 1} 条用例必须是对象`)
    }
    const record = item as Record<string, unknown>
    if (typeof record.input !== 'string' || record.input.trim() === '') {
      throw new Error(`第 ${index + 1} 条用例缺少非空字符串 input`)
    }
    const request: EvaluationCaseRequest = { input: record.input }
    if (typeof record.caseId === 'string' && record.caseId.trim() !== '') {
      request.caseId = record.caseId.trim()
    }
    if (Array.isArray(record.expectedEvidenceIds)) {
      request.expectedEvidenceIds = record.expectedEvidenceIds.filter(
        (entry): entry is string => typeof entry === 'string',
      )
    }
    if (Array.isArray(record.expectedKeywords)) {
      request.expectedKeywords = record.expectedKeywords.filter(
        (entry): entry is string => typeof entry === 'string',
      )
    }
    if (Array.isArray(record.expectedTools)) {
      request.expectedTools = record.expectedTools.filter(
        (entry): entry is string => typeof entry === 'string',
      )
    }
    if (typeof record.enabled === 'boolean') {
      request.enabled = record.enabled
    }
    return request
  })
}

function fillFormsFromDataset(dataset: EvaluationDatasetDto): void {
  taskForm.layer = dataset.layer
  taskForm.datasetId = dataset.datasetId
  baselineForm.layer = dataset.layer
  baselineForm.datasetId = dataset.datasetId
  mappingForm.layer = dataset.layer
  mappingForm.datasetId = dataset.datasetId
  if (dataset.targetAgentId) {
    mappingForm.targetAgentId = dataset.targetAgentId
  }
}

async function handleCreateDataset(): Promise<void> {
  datasetFormError.value = ''
  datasetFeedback.value = ''
  const name = datasetForm.name.trim()
  if (!name) {
    datasetFormError.value = '请填写数据集名称 name'
    return
  }
  if (!datasetForm.layer) {
    datasetFormError.value = '请选择评测层 layer'
    return
  }
  let cases: EvaluationCaseRequest[] | undefined
  try {
    cases = parseCasesText(datasetForm.casesText)
  } catch (caught) {
    datasetFormError.value = caught instanceof Error ? caught.message : '用例 JSON 格式错误'
    return
  }
  const request: EvaluationDatasetCreateRequest = {
    name,
    layer: datasetForm.layer,
    ...(nonEmpty(datasetForm.description) ? { description: datasetForm.description.trim() } : {}),
    ...(nonEmpty(datasetForm.targetAgentId) ? { targetAgentId: datasetForm.targetAgentId.trim() } : {}),
    ...(cases ? { cases } : {}),
    ...(nonEmpty(datasetForm.note) ? { note: datasetForm.note.trim() } : {}),
  }
  const created = await evaluationStore.createDataset(request)
  if (created) {
    datasetFeedback.value = `数据集已创建：${created.datasetId}（${created.layer} · v${created.latestVersion} · ${created.caseCount} 条用例）`
    resetDatasetForm()
    fillFormsFromDataset(created)
  }
}

// ---------------------------------------------------------------------------
// 任务筛选、创建、重跑与 RUNNING 轮询
// ---------------------------------------------------------------------------

const filterForm = reactive({ layer: '', datasetId: '', agentId: '' })

const taskForm = reactive({ layer: 'RAG', datasetId: '', datasetVersion: '', agentId: '' })
const taskFormError = ref('')
const taskFeedback = ref('')
const rerunFeedback = ref('')
const pollWarning = ref('')
const polling = ref(false)
const pollAttempts = ref(0)
let pollTimer: number | null = null
let disposed = false

const taskDatasetOptions = computed<EvaluationDatasetDto[]>(() =>
  evaluationStore.datasets.filter((dataset) => !taskForm.layer || dataset.layer === taskForm.layer),
)

watch(
  () => taskForm.layer,
  (layer) => {
    const selected = evaluationStore.datasets.find((item) => item.datasetId === taskForm.datasetId)
    if (selected && layer && selected.layer !== layer) {
      taskForm.datasetId = ''
    }
  },
)

function buildTaskFilter(): EvaluationTaskQuery {
  return {
    ...(nonEmpty(filterForm.layer) ? { layer: filterForm.layer.trim() } : {}),
    ...(nonEmpty(filterForm.datasetId) ? { datasetId: filterForm.datasetId.trim() } : {}),
    ...(nonEmpty(filterForm.agentId) ? { agentId: filterForm.agentId.trim() } : {}),
  }
}

function hasPendingTask(): boolean {
  if (evaluationStore.selectedTask && isPendingStatus(evaluationStore.selectedTask.status)) {
    return true
  }
  return evaluationStore.tasks.some((task) => isPendingStatus(task.status))
}

function stopPolling(): void {
  if (pollTimer !== null) {
    window.clearInterval(pollTimer)
    pollTimer = null
  }
  polling.value = false
}

async function pollOnce(): Promise<boolean> {
  await evaluationStore.loadTasks()
  const current = evaluationStore.selectedTask
  if (current && isPendingStatus(current.status)) {
    const updated = await evaluationStore.loadTask(current.taskId)
    if (updated && !isPendingStatus(updated.status) && updated.reportId) {
      await evaluationStore.loadTaskReport(updated.taskId)
    }
  }
  return hasPendingTask()
}

async function pollTick(): Promise<void> {
  pollAttempts.value += 1
  const stillPending = await pollOnce()
  if (!stillPending) {
    stopPolling()
    void evaluationStore.loadOverview()
    void evaluationStore.loadTrends()
    return
  }
  if (pollAttempts.value >= POLL_MAX_ATTEMPTS) {
    stopPolling()
    pollWarning.value = `已轮询 ${POLL_MAX_ATTEMPTS} 次，仍有任务处于 RUNNING/PENDING；可稍后点击「刷新任务」继续查看。`
    void evaluationStore.loadOverview()
    void evaluationStore.loadTrends()
  }
}

function startPollingIfPending(): void {
  if (disposed || !hasPendingTask()) {
    stopPolling()
    return
  }
  if (pollTimer !== null) {
    return
  }
  pollWarning.value = ''
  pollAttempts.value = 0
  polling.value = true
  pollTimer = window.setInterval(() => {
    void pollTick()
  }, POLL_INTERVAL_MS)
}

async function handleApplyFilter(): Promise<void> {
  const query = buildTaskFilter()
  await evaluationStore.loadTasks(query)
  await evaluationStore.loadTrends({
    ...(query.layer ? { layer: query.layer } : {}),
    ...(query.datasetId ? { datasetId: query.datasetId } : {}),
    ...(query.agentId ? { agentId: query.agentId } : {}),
  })
  startPollingIfPending()
}

async function handleResetFilter(): Promise<void> {
  filterForm.layer = ''
  filterForm.datasetId = ''
  filterForm.agentId = ''
  await evaluationStore.loadTasks({})
  await evaluationStore.loadTrends({})
  startPollingIfPending()
}

async function handleCreateTask(): Promise<void> {
  taskFormError.value = ''
  taskFeedback.value = ''
  pollWarning.value = ''
  const datasetId = taskForm.datasetId.trim()
  if (!taskForm.layer) {
    taskFormError.value = '请选择评测层 layer'
    return
  }
  if (!datasetId) {
    taskFormError.value = '请选择或填写数据集 datasetId'
    return
  }
  const versionParsed = parseOptionalPositiveInt(taskForm.datasetVersion, 'datasetVersion')
  if (versionParsed.error) {
    taskFormError.value = versionParsed.error
    return
  }
  const request: EvaluationTaskCreateRequest = {
    layer: taskForm.layer,
    datasetId,
    ...(versionParsed.value !== undefined ? { datasetVersion: versionParsed.value } : {}),
    ...(nonEmpty(taskForm.agentId) ? { agentId: taskForm.agentId.trim() } : {}),
  }
  stopPolling()
  evaluationStore.taskReport = null
  const created = await evaluationStore.createTask(request)
  if (created) {
    taskFeedback.value = `任务已创建：${created.taskId}（状态 ${created.status}）`
    if (isPendingStatus(created.status)) {
      startPollingIfPending()
    } else if (created.reportId) {
      await evaluationStore.loadTaskReport(created.taskId)
    }
  }
}

async function handleSelectTask(taskId: string): Promise<void> {
  const id = taskId.trim()
  if (!id) {
    return
  }
  stopPolling()
  pollWarning.value = ''
  evaluationStore.taskReport = null
  const detail = await evaluationStore.loadTask(id)
  if (!detail) {
    return
  }
  if (detail.reportId) {
    await evaluationStore.loadTaskReport(detail.taskId)
  }
  startPollingIfPending()
}

async function handleRerunTask(taskId: string): Promise<void> {
  rerunFeedback.value = ''
  pollWarning.value = ''
  stopPolling()
  evaluationStore.taskReport = null
  const result = await evaluationStore.rerunTask(taskId)
  if (result) {
    rerunFeedback.value = `已重跑任务：${result.taskId}（状态 ${result.status}）`
    if (isPendingStatus(result.status)) {
      startPollingIfPending()
    } else if (result.reportId) {
      await evaluationStore.loadTaskReport(result.taskId)
    }
  }
}

const selectedTask = computed(() => evaluationStore.selectedTask)
const selectedTaskItems = computed<KeyValueItem[]>(() => {
  const task = evaluationStore.selectedTask
  if (!task) {
    return []
  }
  return [
    { label: 'taskId', value: task.taskId, mono: true },
    { label: 'layer / datasetId', value: `${task.layer} / ${task.datasetId}`, mono: true },
    { label: 'datasetVersion', value: `v${task.datasetVersion}` },
    { label: 'agentId', value: task.agentId ?? '-', mono: true },
    { label: 'trigger', value: task.trigger ?? '-' },
    { label: 'changeId', value: task.changeId ?? '-', mono: true },
    { label: 'status', value: task.status },
    { label: 'reportId', value: task.reportId ?? '-', mono: true },
    { label: 'createdAt', value: formatTimestamp(task.createdAtMillis) },
    { label: 'finishedAt', value: task.finishedAtMillis ? formatTimestamp(task.finishedAtMillis) : '-' },
    { label: 'durationMillis', value: task.durationMillis !== undefined ? String(task.durationMillis) : '-' },
    { label: 'failureStage / failureReason', value: [task.failureStage, task.failureReason].filter(Boolean).join(' / ') || '-' },
  ]
})

// ---------------------------------------------------------------------------
// 任务报告
// ---------------------------------------------------------------------------

const taskReport = computed<EvaluationReportDto | null>(() => evaluationStore.taskReport)

interface MetricCompareRow {
  metric: string
  current: number | null
  baseline: number | null
  delta: number | null
}

const reportMetricRows = computed<MetricCompareRow[]>(() => {
  const report = taskReport.value
  if (!report) {
    return []
  }
  const keys = new Set<string>(Object.keys(report.metrics ?? {}))
  Object.keys(report.baselineMetrics ?? {}).forEach((key) => keys.add(key))
  Object.keys(report.metricDeltas ?? {}).forEach((key) => keys.add(key))
  return Array.from(keys).map((metric) => ({
    metric,
    current: toNumber(report.metrics?.[metric]),
    baseline: toNumber(report.baselineMetrics?.[metric]),
    delta: toNumber(report.metricDeltas?.[metric]),
  }))
})

const reportInfoItems = computed<KeyValueItem[]>(() => {
  const report = taskReport.value
  if (!report) {
    return []
  }
  return [
    { label: 'reportId', value: report.reportId, mono: true },
    { label: 'taskId', value: report.taskId, mono: true },
    { label: 'layer / datasetId', value: `${report.layer} / ${report.datasetId}`, mono: true },
    { label: 'datasetVersion', value: `v${report.datasetVersion}` },
    { label: 'agentId', value: report.agentId ?? '-', mono: true },
    { label: 'changeId', value: report.changeId ?? '-', mono: true },
    { label: 'baselineTaskId', value: report.baselineTaskId ?? '-', mono: true },
    { label: 'generatedAt', value: formatTimestamp(report.generatedAtMillis) },
    { label: 'conclusion', value: report.conclusion ?? '-' },
  ]
})

// ---------------------------------------------------------------------------
// 基线查询与历史趋势
// ---------------------------------------------------------------------------

const baselineForm = reactive({ layer: '', datasetId: '', agentId: '' })
const baselineFormError = ref('')

const baselineNotFound = computed(() => {
  const error = evaluationStore.baselineError
  return !!error && (error.status === 404 || error.errorCode === 'NOT_FOUND')
})
const baselineNotFoundText = computed(() => evaluationStore.baselineError?.toDisplayText() ?? '')

const baselineItems = computed<KeyValueItem[]>(() => {
  const baseline = evaluationStore.baseline
  if (!baseline) {
    return []
  }
  return [
    { label: 'baselineId', value: baseline.baselineId, mono: true },
    { label: 'taskId', value: baseline.taskId, mono: true },
    { label: 'layer / datasetId', value: `${baseline.layer} / ${baseline.datasetId}`, mono: true },
    { label: 'agentId', value: baseline.agentId ?? '-', mono: true },
    { label: 'datasetVersion', value: `v${baseline.datasetVersion}` },
    { label: 'createdAt', value: formatTimestamp(baseline.createdAtMillis) },
  ]
})
const baselineMetricItems = computed<KeyValueItem[]>(() =>
  Object.entries(evaluationStore.baseline?.metrics ?? {}).map(([metric, value]) => ({
    label: metric,
    value: formatMetric(value),
    mono: true,
  })),
)

async function handleLoadBaseline(): Promise<void> {
  baselineFormError.value = ''
  const layer = baselineForm.layer.trim()
  const datasetId = baselineForm.datasetId.trim()
  if (!layer) {
    baselineFormError.value = '基线查询需要选择评测层 layer'
    return
  }
  if (!datasetId) {
    baselineFormError.value = '基线查询需要填写数据集标识 datasetId'
    return
  }
  evaluationStore.baseline = null
  await evaluationStore.loadBaseline({
    layer,
    datasetId,
    ...(nonEmpty(baselineForm.agentId) ? { agentId: baselineForm.agentId.trim() } : {}),
  })
}

const trendEntries = computed(() =>
  Object.entries(evaluationStore.trends?.trends ?? {}).filter(
    ([, points]) => Array.isArray(points) && points.length > 0,
  ),
)
const trendSeriesCount = computed(() => trendEntries.value.length)
const trendTaskCount = computed(() => evaluationStore.trends?.tasks?.length ?? 0)

const trendOption = computed<EChartsCoreOption>(() => {
  const palette = ['#2563eb', '#16a34a', '#d97706', '#dc2626', '#7c3aed', '#0891b2', '#db2777', '#4b5563']
  const series = trendEntries.value.map(([metric, points], index) => ({
    name: metric,
    type: 'line',
    smooth: true,
    showSymbol: true,
    symbolSize: 6,
    connectNulls: true,
    lineStyle: { width: 2, color: palette[index % palette.length] },
    itemStyle: { color: palette[index % palette.length] },
    data: [...points]
      .sort((a, b) => a.timestampMillis - b.timestampMillis)
      .map((point) => [point.timestampMillis, point.value]),
  }))
  return {
    color: palette,
    tooltip: { trigger: 'axis' },
    legend: { type: 'scroll', top: 0, data: series.map((item) => item.name) },
    grid: { left: 48, right: 24, top: 44, bottom: 32 },
    xAxis: { type: 'time', axisLabel: { color: '#64748b', fontSize: 11 } },
    yAxis: {
      type: 'value',
      axisLabel: { color: '#64748b', fontSize: 11 },
      splitLine: { lineStyle: { color: '#e2e8f0' } },
    },
    series,
  }
})

// ---------------------------------------------------------------------------
// 回归映射、变更回归触发与变更查询
// ---------------------------------------------------------------------------

const mappingForm = reactive({
  changeType: 'RAG_CONFIG',
  layer: 'RAG',
  datasetId: '',
  targetAgentId: '',
  datasetVersion: '',
})
const mappingFormError = ref('')
const mappingFeedback = ref('')

watch(
  () => mappingForm.changeType,
  (changeType) => {
    const layer = layerOfChangeType(changeType)
    if (layer) {
      mappingForm.layer = layer
    }
  },
)

async function handleCreateMapping(): Promise<void> {
  mappingFormError.value = ''
  mappingFeedback.value = ''
  if (!mappingForm.changeType) {
    mappingFormError.value = '请选择变更类型 changeType'
    return
  }
  if (!mappingForm.layer) {
    mappingFormError.value = '请选择评测层 layer'
    return
  }
  const datasetId = mappingForm.datasetId.trim()
  if (!datasetId) {
    mappingFormError.value = '回归映射缺少数据集标识 datasetId'
    return
  }
  const versionParsed = parseOptionalPositiveInt(mappingForm.datasetVersion, 'datasetVersion')
  if (versionParsed.error) {
    mappingFormError.value = versionParsed.error
    return
  }
  const request: RegressionMappingCreateRequest = {
    changeType: mappingForm.changeType,
    layer: mappingForm.layer,
    datasetId,
    ...(nonEmpty(mappingForm.targetAgentId) ? { targetAgentId: mappingForm.targetAgentId.trim() } : {}),
    ...(versionParsed.value !== undefined ? { datasetVersion: versionParsed.value } : {}),
  }
  const created = await evaluationStore.createMapping(request)
  if (created) {
    mappingFeedback.value = `映射已注册：${created.mappingId}（${created.changeType} → ${created.layer} · 数据集 ${created.datasetId}）`
  }
}

const regressionForm = reactive({ changeId: '', changeType: 'RAG_CONFIG', agentId: '', summary: '' })
const regressionFormError = ref('')
const regressionFeedback = ref('')

const regressionNeedsAgent = computed(() => layerOfChangeType(regressionForm.changeType) === 'AGENT')

async function handleTriggerRegression(): Promise<void> {
  regressionFormError.value = ''
  regressionFeedback.value = ''
  pollWarning.value = ''
  if (!regressionForm.changeType) {
    regressionFormError.value = '请选择变更类型 changeType'
    return
  }
  const agentId = regressionForm.agentId.trim()
  if (regressionNeedsAgent.value && !agentId) {
    regressionFormError.value = 'Agent 层变更（PROMPT / MODEL_ROUTE / TOOL_DEFINITION）触发回归需要提供 agentId'
    return
  }
  const request: RegressionTriggerRequest = {
    changeType: regressionForm.changeType,
    ...(nonEmpty(regressionForm.changeId) ? { changeId: regressionForm.changeId.trim() } : {}),
    ...(agentId ? { agentId } : {}),
    ...(nonEmpty(regressionForm.summary) ? { summary: regressionForm.summary.trim() } : {}),
  }
  const result = await evaluationStore.triggerRegression(request)
  if (result) {
    const tasks = result.tasks ?? []
    const reports = result.reports ?? []
    regressionFeedback.value = `已触发变更回归：${result.changeId}（生成 ${tasks.length} 个任务、${reports.length} 份报告，${result.isReleaseBlocked ? '阻断发布' : '允许发布'}）`
    if (tasks.some((task) => isPendingStatus(task.status))) {
      startPollingIfPending()
    }
  }
}

const lastRegression = computed(() => evaluationStore.lastRegression)
const lastChange = computed(() => evaluationStore.lastChange)

const changeLookupId = ref('')
const changeLookupError = ref('')

async function handleLoadChange(): Promise<void> {
  changeLookupError.value = ''
  const id = changeLookupId.value.trim()
  if (!id) {
    changeLookupError.value = '请输入变更标识 changeId'
    return
  }
  evaluationStore.lastChange = null
  const result = await evaluationStore.loadChange(id)
  if (result) {
    changeLookupId.value = result.changeId
  }
}

// ---------------------------------------------------------------------------
// 生命周期与上下文切换
// ---------------------------------------------------------------------------

function loadAll(): void {
  void evaluationStore.loadOverview()
  void evaluationStore.loadDatasets()
  void evaluationStore.loadTasks().then(() => {
    if (!disposed) {
      startPollingIfPending()
    }
  })
  void evaluationStore.loadRegressionMappings()
  void evaluationStore.loadTrends()
}

function resetLocalState(): void {
  datasetFormError.value = ''
  datasetFeedback.value = ''
  taskFormError.value = ''
  taskFeedback.value = ''
  rerunFeedback.value = ''
  pollWarning.value = ''
  baselineFormError.value = ''
  mappingFormError.value = ''
  mappingFeedback.value = ''
  regressionFormError.value = ''
  regressionFeedback.value = ''
  changeLookupError.value = ''
  changeLookupId.value = ''
  resetDatasetForm()
  taskForm.layer = 'RAG'
  taskForm.datasetId = ''
  taskForm.datasetVersion = ''
  taskForm.agentId = ''
  filterForm.layer = ''
  filterForm.datasetId = ''
  filterForm.agentId = ''
  baselineForm.layer = ''
  baselineForm.datasetId = ''
  baselineForm.agentId = ''
  mappingForm.changeType = 'RAG_CONFIG'
  mappingForm.layer = 'RAG'
  mappingForm.datasetId = ''
  mappingForm.targetAgentId = ''
  mappingForm.datasetVersion = ''
  regressionForm.changeId = ''
  regressionForm.changeType = 'RAG_CONFIG'
  regressionForm.agentId = ''
  regressionForm.summary = ''
}

onMounted(() => {
  loadAll()
})

watch(
  () => contextStore.version,
  () => {
    stopPolling()
    resetLocalState()
    evaluationStore.reset()
    loadAll()
  },
)

onBeforeUnmount(() => {
  disposed = true
  stopPolling()
})
</script>

<template>
  <section class="console-panel evaluation-panel">
    <header class="view-header">
      <div>
        <h2>质量评测</h2>
        <p>
          管理评测数据集与 RAG/Agent 任务，查看任务报告的 passed/blocksRelease/baselineUpdated/regressed 门禁结果、
          分层指标与基线对比；支持回归映射、触发变更回归、查询基线与观察历史趋势。
        </p>
      </div>
      <div class="view-actions">
        <span v-if="polling" class="chip chip--warning">
          RUNNING 轮询中（第 {{ pollAttempts }} 次）
        </span>
        <button type="button" class="btn" :disabled="evaluationStore.loading" @click="loadAll">
          {{ evaluationStore.loading ? '刷新中…' : '刷新评测数据' }}
        </button>
      </div>
    </header>

    <!-- 概览 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>评测概览</h3>
          <span v-if="overview" class="panel-hint">租户 {{ overview.tenantId }}</span>
        </div>
        <button type="button" class="btn btn--sm" :disabled="evaluationStore.overviewLoading" @click="evaluationStore.loadOverview()">
          刷新概览
        </button>
      </header>
      <StatePanel
        :loading="evaluationStore.overviewLoading"
        :error="evaluationStore.overviewError"
        :empty="!overview"
        loading-text="正在加载评测概览…"
        empty-text="暂无评测概览数据"
        @retry="evaluationStore.loadOverview()"
      >
        <template v-if="overview">
          <div class="metric-grid">
            <div class="metric-card">
              <span class="metric-label">评测数据集</span>
              <span class="metric-value">{{ formatNumber(overview.datasetCount) }}</span>
              <span class="metric-sub">启用中 {{ overview.enabledDatasetCount }} 个</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">评测任务</span>
              <span class="metric-value">{{ formatNumber(overview.taskCount) }}</span>
              <span class="metric-sub">
                RAG {{ overview.tasksByLayer?.RAG ?? 0 }} · AGENT {{ overview.tasksByLayer?.AGENT ?? 0 }}
              </span>
            </div>
            <div class="metric-card">
              <span class="metric-label">回归映射</span>
              <span class="metric-value">{{ formatNumber(overview.regressionMappingCount) }}</span>
              <span class="metric-sub">变更类型到评测数据集/层</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">最近门禁</span>
              <span class="metric-value">
                {{ latestGate ? (latestGate.passed ? '通过' : '未通过') : '-' }}
              </span>
              <span class="metric-sub">
                {{ latestGate ? (latestGate.blocksRelease ? '阻断发布' : '不阻断发布') : '暂无门禁记录' }}
              </span>
            </div>
          </div>
          <div v-if="tasksByStatusEntries.length > 0 || tasksByLayerEntries.length > 0" class="chip-row">
            <span v-for="[status, count] in tasksByStatusEntries" :key="`status-${status}`" class="chip">
              状态 {{ status }}：{{ count }}
            </span>
            <span v-for="[layer, count] in tasksByLayerEntries" :key="`layer-${layer}`" class="chip">
              层 {{ layer }}：{{ count }}
            </span>
          </div>
          <template v-if="latestGate">
            <div class="gate-badges">
              <StatusTag
                :status="latestGate.passed ? 'PASSED' : 'FAILED'"
                :label="latestGate.passed ? 'passed · 通过' : 'passed · 未通过'"
                :tone="latestGate.passed ? 'success' : 'danger'"
                size="sm"
              />
              <StatusTag
                :status="latestGate.blocksRelease ? 'BLOCKED' : 'OK'"
                :label="latestGate.blocksRelease ? 'blocksRelease · 阻断发布' : 'blocksRelease · 不阻断'"
                :tone="latestGate.blocksRelease ? 'danger' : 'success'"
                size="sm"
              />
              <StatusTag
                :status="latestGate.regressed ? 'FAILED' : 'PASSED'"
                :label="latestGate.regressed ? 'regressed · 出现回归' : 'regressed · 无回归'"
                :tone="latestGate.regressed ? 'danger' : 'success'"
                size="sm"
              />
              <StatusTag
                :status="latestGate.baselineUpdated ? 'UPDATED' : 'UNCHANGED'"
                :label="latestGate.baselineUpdated ? 'baselineUpdated · 基线已更新' : 'baselineUpdated · 基线未更新'"
                :tone="latestGate.baselineUpdated ? 'info' : 'neutral'"
                size="sm"
              />
            </div>
            <KeyValueList :items="latestGateItems" :columns="2" />
          </template>
        </template>
      </StatePanel>
    </section>

    <datalist id="eval-dataset-options">
      <option v-for="dataset in evaluationStore.datasets" :key="dataset.datasetId" :value="dataset.datasetId">
        {{ dataset.name }}（{{ dataset.layer }}）
      </option>
    </datalist>

    <!-- 数据集列表与创建 -->
    <div class="panel-grid">
      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>评测数据集</h3>
            <span class="panel-hint">共 {{ evaluationStore.datasets.length }} 个；点击「填入任务/基线」复用数据集</span>
          </div>
          <button
            type="button"
            class="btn btn--sm"
            :disabled="evaluationStore.datasetsLoading"
            @click="evaluationStore.loadDatasets()"
          >
            刷新数据集
          </button>
        </header>
        <StatePanel
          :loading="evaluationStore.datasetsLoading"
          :error="evaluationStore.datasetsError"
          :empty="evaluationStore.datasets.length === 0"
          loading-text="正在加载数据集…"
          empty-text="当前租户暂无评测数据集，可在右侧创建"
          @retry="evaluationStore.loadDatasets()"
        >
          <div class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>datasetId</th>
                  <th>名称</th>
                  <th>层</th>
                  <th>目标 Agent</th>
                  <th>状态 / 版本</th>
                  <th>用例数</th>
                  <th>更新时间</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="dataset in evaluationStore.datasets" :key="dataset.datasetId">
                  <td class="mono">{{ dataset.datasetId }}</td>
                  <td>
                    <div>{{ dataset.name }}</div>
                    <div v-if="dataset.description" class="panel-hint">{{ dataset.description }}</div>
                  </td>
                  <td><span class="chip">{{ dataset.layer }}</span></td>
                  <td class="mono">{{ dataset.targetAgentId ?? '-' }}</td>
                  <td>
                    <StatusTag :status="dataset.status" :label="dataset.status" size="sm" />
                    <span class="chip chip--mono">v{{ dataset.latestVersion }}</span>
                  </td>
                  <td>{{ dataset.caseCount }}</td>
                  <td>{{ formatTimestamp(dataset.updatedAtMillis) }}</td>
                  <td>
                    <button type="button" class="btn btn--sm" @click="fillFormsFromDataset(dataset)">
                      填入任务/基线
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </StatePanel>
      </section>

      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>新建评测数据集</h3>
            <span class="panel-hint">POST /api/console/evaluation/datasets</span>
          </div>
        </header>
        <form class="form-stack" @submit.prevent="handleCreateDataset">
          <div class="field-grid">
            <label class="field">
              <span class="field-label">名称 name（必填）</span>
              <input v-model="datasetForm.name" class="input" spellcheck="false" placeholder="如 RAG 演示数据集" />
            </label>
            <label class="field">
              <span class="field-label">评测层 layer（必填）</span>
              <select v-model="datasetForm.layer" class="input">
                <option v-for="layer in LAYER_OPTIONS" :key="layer" :value="layer">{{ layer }}</option>
              </select>
            </label>
          </div>
          <div class="field-grid">
            <label class="field">
              <span class="field-label">目标 Agent targetAgentId（可选）</span>
              <input v-model="datasetForm.targetAgentId" class="input" spellcheck="false" placeholder="AGENT 层可指定" />
            </label>
            <label class="field">
              <span class="field-label">备注 note（可选）</span>
              <input v-model="datasetForm.note" class="input" spellcheck="false" placeholder="创建说明" />
            </label>
          </div>
          <label class="field">
            <span class="field-label">描述 description（可选）</span>
            <input v-model="datasetForm.description" class="input" spellcheck="false" placeholder="数据集用途说明" />
          </label>
          <label class="field">
            <span class="field-label">用例 cases（JSON 数组，可选）</span>
            <textarea
              v-model="datasetForm.casesText"
              class="input textarea"
              rows="4"
              spellcheck="false"
              placeholder='[{"input":"季度营收是多少","expectedKeywords":["营收"],"expectedEvidenceIds":[],"expectedTools":[]}]'
            ></textarea>
            <span class="field-hint">留空表示不携带用例；每条用例至少包含 input 字符串。</span>
          </label>
          <div v-if="datasetFormError" class="inline-warning">{{ datasetFormError }}</div>
          <div v-if="datasetFeedback" class="inline-success">{{ datasetFeedback }}</div>
          <StatePanel
            v-if="evaluationStore.createDatasetError"
            compact
            :error="evaluationStore.createDatasetError"
            error-title="创建数据集失败"
            :show-retry="false"
          />
          <div class="form-actions">
            <button type="submit" class="btn btn--primary" :disabled="evaluationStore.createDatasetLoading">
              {{ evaluationStore.createDatasetLoading ? '创建中…' : '创建数据集' }}
            </button>
            <button type="button" class="btn" @click="resetDatasetForm">清空表单</button>
          </div>
        </form>
      </section>
    </div>

    <!-- 任务列表与创建 -->
    <div class="panel-grid">
      <div class="panel-column">
        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>RAG / Agent 评测任务</h3>
              <span class="panel-hint">
                共 {{ evaluationStore.tasks.length }} 个任务；点击行查看详情与报告
              </span>
            </div>
            <div class="panel-actions">
              <button
                type="button"
                class="btn btn--sm"
                :disabled="evaluationStore.tasksLoading"
                @click="evaluationStore.loadTasks().then(() => startPollingIfPending())"
              >
                {{ evaluationStore.tasksLoading ? '刷新中…' : '刷新任务' }}
              </button>
            </div>
          </header>

          <form class="toolbar" @submit.prevent="handleApplyFilter">
            <label class="field">
              <span class="field-label">评测层 layer</span>
              <select v-model="filterForm.layer" class="input">
                <option value="">全部层</option>
                <option v-for="layer in LAYER_OPTIONS" :key="layer" :value="layer">{{ layer }}</option>
              </select>
            </label>
            <label class="field">
              <span class="field-label">数据集 datasetId</span>
              <input
                v-model="filterForm.datasetId"
                class="input"
                list="eval-dataset-options"
                spellcheck="false"
                placeholder="留空查询全部"
              />
            </label>
            <label class="field">
              <span class="field-label">Agent agentId</span>
              <input v-model="filterForm.agentId" class="input" spellcheck="false" placeholder="留空查询全部" />
            </label>
            <div class="form-actions">
              <button type="submit" class="btn btn--primary" :disabled="evaluationStore.tasksLoading">查询任务</button>
              <button type="button" class="btn" :disabled="evaluationStore.tasksLoading" @click="handleResetFilter">
                重置
              </button>
            </div>
          </form>

          <div v-if="pollWarning" class="inline-warning">{{ pollWarning }}</div>

          <StatePanel
            :loading="evaluationStore.tasksLoading"
            :error="evaluationStore.tasksError"
            :empty="evaluationStore.tasks.length === 0"
            loading-text="正在加载评测任务…"
            empty-text="当前筛选条件下暂无评测任务，可在右侧创建任务"
            @retry="evaluationStore.loadTasks()"
          >
            <div class="table-wrap">
              <table class="data-table">
                <thead>
                  <tr>
                    <th>taskId</th>
                    <th>层 / 数据集</th>
                    <th>Agent</th>
                    <th>触发</th>
                    <th>状态</th>
                    <th>报告</th>
                    <th>创建时间</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr
                    v-for="task in evaluationStore.tasks"
                    :key="task.taskId"
                    class="is-clickable"
                    :class="{ 'is-active': evaluationStore.selectedTaskId === task.taskId }"
                    @click="handleSelectTask(task.taskId)"
                  >
                    <td class="mono">{{ task.taskId }}</td>
                    <td>
                      <span class="chip">{{ task.layer }}</span>
                      <span class="mono">{{ task.datasetId }}</span>
                      <span class="chip chip--mono">v{{ task.datasetVersion }}</span>
                    </td>
                    <td class="mono">{{ task.agentId ?? '-' }}</td>
                    <td>
                      <span class="chip">{{ task.trigger ?? '-' }}</span>
                      <span v-if="task.changeId" class="mono">{{ truncate(task.changeId, 24) }}</span>
                    </td>
                    <td><StatusTag :status="task.status" :label="task.status" size="sm" /></td>
                    <td class="mono">{{ task.reportId ? truncate(task.reportId, 24) : '-' }}</td>
                    <td>{{ formatTimestamp(task.createdAtMillis) }}</td>
                    <td>
                      <button
                        type="button"
                        class="btn btn--sm"
                        :disabled="evaluationStore.rerunLoading"
                        @click.stop="handleRerunTask(task.taskId)"
                      >
                        重跑
                      </button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </StatePanel>
        </section>
      </div>

      <div class="panel-column">
        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>创建评测任务</h3>
              <span class="panel-hint">POST /api/console/evaluation/tasks</span>
            </div>
          </header>
          <form class="form-stack" @submit.prevent="handleCreateTask">
            <div class="field-grid">
              <label class="field">
                <span class="field-label">评测层 layer（必填）</span>
                <select v-model="taskForm.layer" class="input">
                  <option v-for="layer in LAYER_OPTIONS" :key="layer" :value="layer">{{ layer }}</option>
                </select>
              </label>
              <label class="field">
                <span class="field-label">数据集 datasetId（必填）</span>
                <select v-model="taskForm.datasetId" class="input">
                  <option value="" disabled>
                    {{ taskDatasetOptions.length === 0 ? '当前层暂无数据集' : '请选择数据集' }}
                  </option>
                  <option
                    v-for="dataset in taskDatasetOptions"
                    :key="dataset.datasetId"
                    :value="dataset.datasetId"
                  >
                    {{ dataset.name }}（{{ dataset.datasetId }} · v{{ dataset.latestVersion }}）
                  </option>
                </select>
              </label>
            </div>
            <div class="field-grid">
              <label class="field">
                <span class="field-label">数据集版本 datasetVersion（可选）</span>
                <input
                  v-model="taskForm.datasetVersion"
                  class="input"
                  inputmode="numeric"
                  placeholder="留空使用最新版本"
                />
              </label>
              <label class="field">
                <span class="field-label">Agent agentId（AGENT 层可选）</span>
                <input v-model="taskForm.agentId" class="input" spellcheck="false" placeholder="如 console-agent" />
              </label>
            </div>
            <div v-if="taskFormError" class="inline-warning">{{ taskFormError }}</div>
            <div v-if="taskFeedback" class="inline-success">{{ taskFeedback }}</div>
            <StatePanel
              v-if="evaluationStore.createTaskError"
              compact
              :error="evaluationStore.createTaskError"
              error-title="创建任务失败"
              :show-retry="false"
            />
            <div class="form-actions">
              <button type="submit" class="btn btn--primary" :disabled="evaluationStore.createTaskLoading">
                {{ evaluationStore.createTaskLoading ? '执行中…' : '创建并执行任务' }}
              </button>
              <span class="panel-hint">创建后最多等待 5 秒；若仍为 RUNNING 将自动轮询刷新。</span>
            </div>
          </form>
        </section>

        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>选中的任务</h3>
              <span v-if="selectedTask" class="panel-hint">{{ selectedTask.taskId }}</span>
            </div>
            <div v-if="selectedTask" class="panel-actions">
              <button
                type="button"
                class="btn btn--sm"
                :disabled="evaluationStore.rerunLoading"
                @click="handleRerunTask(selectedTask.taskId)"
              >
                {{ evaluationStore.rerunLoading ? '重跑中…' : '重跑选中任务' }}
              </button>
            </div>
          </header>
          <div v-if="rerunFeedback" class="inline-success">{{ rerunFeedback }}</div>
          <StatePanel
            v-if="evaluationStore.rerunError"
            compact
            :error="evaluationStore.rerunError"
            error-title="重跑失败"
            :show-retry="false"
          />
          <StatePanel
            :loading="evaluationStore.taskLoading"
            :error="evaluationStore.taskError"
            :empty="!selectedTask"
            loading-text="正在加载任务详情…"
            empty-text="在上方任务列表点击某一行查看详情"
          >
            <template v-if="selectedTask">
              <div class="gate-badges">
                <StatusTag :status="selectedTask.status" :label="selectedTask.status" size="sm" />
                <span v-if="selectedTask.reportId" class="chip chip--mono">reportId {{ selectedTask.reportId }}</span>
                <span v-if="selectedTask.changeId" class="chip chip--mono">changeId {{ selectedTask.changeId }}</span>
                <span v-if="selectedTask.durationMillis !== undefined" class="chip">
                  耗时 {{ selectedTask.durationMillis }} ms
                </span>
              </div>
              <KeyValueList :items="selectedTaskItems" :columns="1" />
            </template>
          </StatePanel>
        </section>
      </div>
    </div>

    <!-- 任务报告 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>任务报告与门禁</h3>
          <span class="panel-hint">
            {{ taskReport ? `报告 ${taskReport.reportId}` : '选择已完成任务查看报告' }}
          </span>
        </div>
        <div v-if="selectedTask?.reportId" class="panel-actions">
          <button
            type="button"
            class="btn btn--sm"
            :disabled="evaluationStore.reportLoading"
            @click="evaluationStore.loadTaskReport(selectedTask.taskId)"
          >
            刷新报告
          </button>
        </div>
      </header>
      <StatePanel
        :loading="evaluationStore.reportLoading"
        :error="evaluationStore.reportError"
        :empty="!taskReport"
        loading-text="正在加载任务报告…"
        empty-text="当前任务暂无报告：请选择已完成（COMPLETED）且带 reportId 的任务，或等待 RUNNING 任务轮询完成"
      >
        <template v-if="taskReport">
          <div class="gate-badges">
            <StatusTag
              :status="taskReport.passed ? 'PASSED' : 'FAILED'"
              :label="taskReport.passed ? 'passed · 通过' : 'passed · 未通过'"
              :tone="taskReport.passed ? 'success' : 'danger'"
            />
            <StatusTag
              :status="taskReport.blocksRelease ? 'BLOCKED' : 'OK'"
              :label="taskReport.blocksRelease ? 'blocksRelease · 阻断发布' : 'blocksRelease · 不阻断'"
              :tone="taskReport.blocksRelease ? 'danger' : 'success'"
            />
            <StatusTag
              :status="taskReport.baselineUpdated ? 'UPDATED' : 'UNCHANGED'"
              :label="taskReport.baselineUpdated ? 'baselineUpdated · 基线已更新' : 'baselineUpdated · 基线未更新'"
              :tone="taskReport.baselineUpdated ? 'info' : 'neutral'"
            />
            <StatusTag
              :status="taskReport.regressed ? 'FAILED' : 'PASSED'"
              :label="taskReport.regressed ? 'regressed · 出现回归' : 'regressed · 无回归'"
              :tone="taskReport.regressed ? 'danger' : 'success'"
            />
          </div>

          <KeyValueList :items="reportInfoItems" :columns="3" />

          <div class="sub-title">分层指标与基线对比（metrics / baselineMetrics / metricDeltas）</div>
          <div v-if="reportMetricRows.length > 0" class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>指标 metric</th>
                  <th>本次值 metrics</th>
                  <th>基线值 baselineMetrics</th>
                  <th>差值 metricDeltas</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in reportMetricRows" :key="row.metric">
                  <td class="mono">{{ row.metric }}</td>
                  <td class="mono">{{ formatMetric(row.current) }}</td>
                  <td class="mono">{{ formatMetric(row.baseline) }}</td>
                  <td class="mono">{{ formatDelta(row.delta) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="empty-hint">报告未返回指标数据。</p>

          <div class="sub-title">用例结果（{{ taskReport.caseResults?.length ?? 0 }} 条）</div>
          <div v-if="(taskReport.caseResults?.length ?? 0) > 0" class="case-list">
            <article v-for="caseResult in taskReport.caseResults" :key="caseResult.caseId" class="case-card">
              <div class="case-head">
                <strong class="mono">{{ caseResult.caseId }}</strong>
                <StatusTag
                  :status="caseResult.passed ? 'PASSED' : 'FAILED'"
                  :label="caseResult.passed ? '用例通过' : '用例未通过'"
                  :tone="caseResult.passed ? 'success' : 'danger'"
                  size="sm"
                />
                <span v-if="caseResult.decisionBasis" class="chip">{{ caseResult.decisionBasis }}</span>
                <span v-if="caseResult.executionId" class="chip chip--mono">executionId {{ caseResult.executionId }}</span>
                <span v-if="caseResult.traceId" class="chip chip--mono">traceId {{ caseResult.traceId }}</span>
              </div>
              <p v-if="caseResult.input" class="field-hint">输入：{{ caseResult.input }}</p>
              <p v-if="caseResult.failureReason" class="inline-warning">失败原因：{{ caseResult.failureReason }}</p>
              <div v-if="(caseResult.toolsInvoked?.length ?? 0) > 0" class="chip-row">
                <span class="field-label">调用工具：</span>
                <span v-for="tool in caseResult.toolsInvoked" :key="`${caseResult.caseId}-${tool}`" class="chip chip--mono">
                  {{ tool }}
                </span>
              </div>
              <div v-if="Object.keys(caseResult.metrics ?? {}).length > 0" class="chip-row">
                <span
                  v-for="[metric, value] in Object.entries(caseResult.metrics ?? {})"
                  :key="`${caseResult.caseId}-metric-${metric}`"
                  class="chip chip--mono"
                >
                  {{ metric }}={{ formatMetric(value) }}
                </span>
              </div>
              <details class="case-details">
                <summary>查看 expected / actual 详情</summary>
                <div class="panel-grid panel-grid--even">
                  <JsonViewer :value="caseResult.expected" title="expected" :max-height="200" />
                  <JsonViewer :value="caseResult.actual" title="actual" :max-height="200" />
                </div>
              </details>
            </article>
          </div>
          <p v-else class="empty-hint">报告未包含用例结果。</p>
        </template>
      </StatePanel>
    </section>

    <!-- 基线与历史趋势 -->
    <div class="panel-grid panel-grid--wide-left">
      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>基线查询</h3>
            <span class="panel-hint">GET /api/console/evaluation/baselines（layer 与 datasetId 必填）</span>
          </div>
        </header>
        <form class="form-stack" @submit.prevent="handleLoadBaseline">
          <label class="field">
            <span class="field-label">评测层 layer（必填）</span>
            <select v-model="baselineForm.layer" class="input">
              <option value="" disabled>请选择评测层</option>
              <option v-for="layer in LAYER_OPTIONS" :key="`baseline-${layer}`" :value="layer">{{ layer }}</option>
            </select>
          </label>
          <label class="field">
            <span class="field-label">数据集 datasetId（必填）</span>
            <input
              v-model="baselineForm.datasetId"
              class="input"
              list="eval-dataset-options"
              spellcheck="false"
              placeholder="选择或输入数据集标识"
            />
          </label>
          <label class="field">
            <span class="field-label">Agent agentId（可选）</span>
            <input v-model="baselineForm.agentId" class="input" spellcheck="false" placeholder="留空查询层/数据集默认基线" />
          </label>
          <div v-if="baselineFormError" class="inline-warning">{{ baselineFormError }}</div>
          <div class="form-actions">
            <button type="submit" class="btn btn--primary" :disabled="evaluationStore.baselineLoading">
              {{ evaluationStore.baselineLoading ? '查询中…' : '查询基线' }}
            </button>
          </div>
        </form>

        <hr class="divider" />
        <template v-if="evaluationStore.baseline">
          <div class="gate-badges">
            <span class="chip chip--success">基线 baselineId {{ evaluationStore.baseline.baselineId }}</span>
          </div>
          <KeyValueList :items="baselineItems" :columns="1" />
          <div class="sub-title">基线指标</div>
          <KeyValueList
            v-if="baselineMetricItems.length > 0"
            :items="baselineMetricItems"
            :columns="2"
            empty-text="基线未返回指标"
          />
          <p v-else class="empty-hint">基线未返回指标数据。</p>
        </template>
        <div v-else-if="baselineNotFound" class="inline-warning">
          暂无基线（{{ baselineNotFoundText || 'NOT_FOUND' }}）：该层/数据集/Agent 尚未生成基线报告。
        </div>
        <StatePanel
          v-else-if="evaluationStore.baselineError"
          compact
          :error="evaluationStore.baselineError"
          error-title="基线查询失败"
          :show-retry="false"
        />
        <p v-else class="empty-hint">填写 layer、datasetId 与可选 agentId 后查询最近基线。</p>
      </section>

      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>历史趋势</h3>
            <span class="panel-hint">
              任务 {{ trendTaskCount }} 个 · 指标系列 {{ trendSeriesCount }} 条；与上方任务筛选联动
            </span>
          </div>
          <button
            type="button"
            class="btn btn--sm"
            :disabled="evaluationStore.trendsLoading"
            @click="evaluationStore.loadTrends()"
          >
            {{ evaluationStore.trendsLoading ? '刷新中…' : '刷新趋势' }}
          </button>
        </header>
        <StatePanel
          v-if="evaluationStore.trendsError"
          compact
          :error="evaluationStore.trendsError"
          error-title="趋势查询失败"
          :show-retry="false"
        />
        <EChart
          :option="trendOption"
          :height="320"
          :loading="evaluationStore.trendsLoading"
          :empty="trendSeriesCount === 0"
          loading-text="正在加载历史趋势…"
          empty-text="暂无评测历史趋势数据：创建或重跑任务后自动刷新"
        />
        <p class="panel-hint">
          折线图按时间展示各指标点（taskId 对应历史任务）；最近基线可在左侧「基线查询」中查看并与报告 metricDeltas 对照。
        </p>
      </section>
    </div>

    <!-- 回归映射管理 -->
    <div class="panel-grid panel-grid--even">
      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>回归映射</h3>
            <span class="panel-hint">共 {{ evaluationStore.regressionMappings.length }} 条</span>
          </div>
          <button
            type="button"
            class="btn btn--sm"
            :disabled="evaluationStore.mappingsLoading"
            @click="evaluationStore.loadRegressionMappings()"
          >
            刷新映射
          </button>
        </header>
        <StatePanel
          :loading="evaluationStore.mappingsLoading"
          :error="evaluationStore.mappingsError"
          :empty="evaluationStore.regressionMappings.length === 0"
          loading-text="正在加载回归映射…"
          empty-text="当前租户暂无回归映射，可在右侧注册"
          @retry="evaluationStore.loadRegressionMappings()"
        >
          <div class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>mappingId</th>
                  <th>变更类型 changeType</th>
                  <th>评测层 layer</th>
                  <th>目标 Agent</th>
                  <th>数据集 datasetId</th>
                  <th>版本</th>
                  <th>启用</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="mapping in evaluationStore.regressionMappings" :key="mapping.mappingId">
                  <td class="mono">{{ mapping.mappingId }}</td>
                  <td><span class="chip chip--mono">{{ mapping.changeType }}</span></td>
                  <td><span class="chip">{{ mapping.layer }}</span></td>
                  <td class="mono">{{ mapping.targetAgentId ?? '-' }}</td>
                  <td class="mono">{{ mapping.datasetId }}</td>
                  <td>{{ mapping.datasetVersion !== undefined ? `v${mapping.datasetVersion}` : '最新' }}</td>
                  <td>
                    <StatusTag
                      :status="mapping.enabled ? 'ENABLED' : 'DISABLED'"
                      :label="mapping.enabled ? '启用' : '停用'"
                      :tone="mapping.enabled ? 'success' : 'neutral'"
                      size="sm"
                    />
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </StatePanel>
      </section>

      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>注册回归映射</h3>
            <span class="panel-hint">POST /api/console/evaluation/regression/mappings</span>
          </div>
        </header>
        <form class="form-stack" @submit.prevent="handleCreateMapping">
          <div class="field-grid">
            <label class="field">
              <span class="field-label">变更类型 changeType（必填）</span>
              <select v-model="mappingForm.changeType" class="input">
                <option v-for="option in CHANGE_TYPE_OPTIONS" :key="option.value" :value="option.value">
                  {{ option.label }}
                </option>
              </select>
            </label>
            <label class="field">
              <span class="field-label">评测层 layer（必填）</span>
              <select v-model="mappingForm.layer" class="input">
                <option v-for="layer in LAYER_OPTIONS" :key="`mapping-${layer}`" :value="layer">{{ layer }}</option>
              </select>
            </label>
          </div>
          <div class="field-grid">
            <label class="field">
              <span class="field-label">数据集 datasetId（必填）</span>
              <input
                v-model="mappingForm.datasetId"
                class="input"
                list="eval-dataset-options"
                spellcheck="false"
                placeholder="选择或输入数据集标识"
              />
            </label>
            <label class="field">
              <span class="field-label">目标 Agent targetAgentId（可选）</span>
              <input v-model="mappingForm.targetAgentId" class="input" spellcheck="false" placeholder="AGENT 映射可指定" />
            </label>
            <label class="field">
              <span class="field-label">数据集版本 datasetVersion（可选）</span>
              <input
                v-model="mappingForm.datasetVersion"
                class="input"
                inputmode="numeric"
                placeholder="留空使用最新版本"
              />
            </label>
          </div>
          <div v-if="mappingFormError" class="inline-warning">{{ mappingFormError }}</div>
          <div v-if="mappingFeedback" class="inline-success">{{ mappingFeedback }}</div>
          <StatePanel
            v-if="evaluationStore.createMappingError"
            compact
            :error="evaluationStore.createMappingError"
            error-title="注册映射失败"
            :show-retry="false"
          />
          <div class="form-actions">
            <button type="submit" class="btn btn--primary" :disabled="evaluationStore.createMappingLoading">
              {{ evaluationStore.createMappingLoading ? '注册中…' : '注册映射' }}
            </button>
            <span class="panel-hint">changeType 已自动联动对应评测层，可手动调整。</span>
          </div>
        </form>
      </section>
    </div>

    <!-- 触发变更回归 / 变更详情查询 -->
    <div class="panel-grid panel-grid--even">
      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>触发变更回归</h3>
            <span class="panel-hint">POST /api/console/evaluation/regression/trigger</span>
          </div>
        </header>
        <form class="form-stack" @submit.prevent="handleTriggerRegression">
          <div class="field-grid">
            <label class="field">
              <span class="field-label">变更类型 changeType（必填）</span>
              <select v-model="regressionForm.changeType" class="input">
                <option v-for="option in CHANGE_TYPE_OPTIONS" :key="`reg-${option.value}`" :value="option.value">
                  {{ option.label }}
                </option>
              </select>
            </label>
            <label class="field">
              <span class="field-label">变更标识 changeId（可选）</span>
              <input v-model="regressionForm.changeId" class="input" spellcheck="false" placeholder="留空自动生成 console-change-*" />
            </label>
          </div>
          <div class="field-grid">
            <label class="field">
              <span class="field-label">
                Agent agentId{{ regressionNeedsAgent ? '（Agent 层变更必填）' : '（RAG 层变更可选）' }}
              </span>
              <input
                v-model="regressionForm.agentId"
                class="input"
                spellcheck="false"
                :placeholder="regressionNeedsAgent ? '如 console-agent（必填）' : '可选'"
              />
            </label>
            <label class="field">
              <span class="field-label">变更摘要 summary（可选）</span>
              <input v-model="regressionForm.summary" class="input" spellcheck="false" placeholder="如 调整提示词" />
            </label>
          </div>
          <div v-if="regressionFormError" class="inline-warning">{{ regressionFormError }}</div>
          <div v-if="regressionFeedback" class="inline-success">{{ regressionFeedback }}</div>
          <StatePanel
            v-if="evaluationStore.triggerError"
            compact
            :error="evaluationStore.triggerError"
            error-title="触发变更回归失败"
            :show-retry="false"
          />
          <div class="form-actions">
            <button type="submit" class="btn btn--primary" :disabled="evaluationStore.triggerLoading">
              {{ evaluationStore.triggerLoading ? '触发中…' : '触发变更回归' }}
            </button>
            <span class="panel-hint">按租户已注册的回归映射自动生成评测任务与报告，并计算 isReleaseBlocked。</span>
          </div>
        </form>
      </section>

      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>变更回归详情查询</h3>
            <span class="panel-hint">GET /api/console/evaluation/changes/{changeId}</span>
          </div>
        </header>
        <form class="toolbar" @submit.prevent="handleLoadChange">
          <label class="field">
            <span class="field-label">变更标识 changeId（必填）</span>
            <input v-model="changeLookupId" class="input" spellcheck="false" placeholder="如 console-change-..." />
          </label>
          <div class="form-actions">
            <button type="submit" class="btn btn--primary" :disabled="evaluationStore.changeLoading">
              {{ evaluationStore.changeLoading ? '查询中…' : '查询变更' }}
            </button>
          </div>
        </form>
        <div v-if="changeLookupError" class="inline-warning">{{ changeLookupError }}</div>
        <StatePanel
          v-if="evaluationStore.changeError"
          compact
          :error="evaluationStore.changeError"
          error-title="查询变更失败"
          :show-retry="false"
        />
        <template v-if="lastChange">
          <div class="gate-badges">
            <span class="chip chip--mono">changeId {{ lastChange.changeId }}</span>
            <StatusTag
              :status="lastChange.isReleaseBlocked ? 'BLOCKED' : 'OK'"
              :label="lastChange.isReleaseBlocked ? 'isReleaseBlocked · 阻断发布' : 'isReleaseBlocked · 允许发布'"
              :tone="lastChange.isReleaseBlocked ? 'danger' : 'success'"
              size="sm"
            />
            <span class="chip">任务 {{ lastChange.tasks?.length ?? 0 }} 个</span>
            <span class="chip">报告 {{ lastChange.reports?.length ?? 0 }} 份</span>
          </div>
          <div v-if="(lastChange.reports?.length ?? 0) > 0" class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>reportId</th>
                  <th>taskId</th>
                  <th>层</th>
                  <th>passed</th>
                  <th>blocksRelease</th>
                  <th>regressed</th>
                  <th>baselineUpdated</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="report in lastChange.reports" :key="report.reportId">
                  <td class="mono">{{ report.reportId }}</td>
                  <td class="mono">{{ report.taskId }}</td>
                  <td><span class="chip">{{ report.layer }}</span></td>
                  <td>
                    <StatusTag
                      :status="report.passed ? 'PASSED' : 'FAILED'"
                      :label="report.passed ? '通过' : '未通过'"
                      :tone="report.passed ? 'success' : 'danger'"
                      size="sm"
                    />
                  </td>
                  <td>
                    <StatusTag
                      :status="report.blocksRelease ? 'BLOCKED' : 'OK'"
                      :label="report.blocksRelease ? '阻断' : '不阻断'"
                      :tone="report.blocksRelease ? 'danger' : 'success'"
                      size="sm"
                    />
                  </td>
                  <td>
                    <StatusTag
                      :status="report.regressed ? 'FAILED' : 'PASSED'"
                      :label="report.regressed ? '回归' : '无回归'"
                      :tone="report.regressed ? 'danger' : 'success'"
                      size="sm"
                    />
                  </td>
                  <td>
                    <StatusTag
                      :status="report.baselineUpdated ? 'UPDATED' : 'UNCHANGED'"
                      :label="report.baselineUpdated ? '已更新' : '未更新'"
                      :tone="report.baselineUpdated ? 'info' : 'neutral'"
                      size="sm"
                    />
                  </td>
                  <td>
                    <button type="button" class="btn btn--sm" @click="handleSelectTask(report.taskId)">
                      查看报告
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="empty-hint">该变更暂无评测报告。</p>
        </template>
        <p v-else class="empty-hint">输入 changeId 查询该变更关联的任务、报告与发布门禁。</p>
      </section>
    </div>

    <!-- 最近一次触发结果 -->
    <section v-if="lastRegression" class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>最近一次变更回归结果</h3>
          <span class="panel-hint">changeId {{ lastRegression.changeId }} · {{ lastRegression.changeType }}</span>
        </div>
        <div class="panel-actions">
          <StatusTag
            :status="lastRegression.isReleaseBlocked ? 'BLOCKED' : 'OK'"
            :label="lastRegression.isReleaseBlocked ? 'isReleaseBlocked · 阻断发布' : 'isReleaseBlocked · 允许发布'"
            :tone="lastRegression.isReleaseBlocked ? 'danger' : 'success'"
          />
        </div>
      </header>
      <div class="gate-badges">
        <span v-if="lastRegression.agentId" class="chip chip--mono">agentId {{ lastRegression.agentId }}</span>
        <span v-if="lastRegression.summary" class="chip">摘要 {{ lastRegression.summary }}</span>
        <span class="chip">任务 {{ lastRegression.tasks?.length ?? 0 }} 个</span>
        <span class="chip">报告 {{ lastRegression.reports?.length ?? 0 }} 份</span>
      </div>

      <div class="sub-title">自动生成的评测任务</div>
      <div v-if="(lastRegression.tasks?.length ?? 0) > 0" class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>taskId</th>
              <th>层</th>
              <th>数据集</th>
              <th>Agent</th>
              <th>触发</th>
              <th>状态</th>
              <th>reportId</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="task in lastRegression.tasks"
              :key="`reg-task-${task.taskId}`"
              class="is-clickable"
              @click="handleSelectTask(task.taskId)"
            >
              <td class="mono">{{ task.taskId }}</td>
              <td><span class="chip">{{ task.layer }}</span></td>
              <td class="mono">{{ task.datasetId }} · v{{ task.datasetVersion }}</td>
              <td class="mono">{{ task.agentId ?? '-' }}</td>
              <td><span class="chip">{{ task.trigger ?? '-' }}</span></td>
              <td><StatusTag :status="task.status" :label="task.status" size="sm" /></td>
              <td class="mono">{{ task.reportId ? truncate(task.reportId, 24) : '-' }}</td>
              <td>
                <button type="button" class="btn btn--sm" @click.stop="handleSelectTask(task.taskId)">
                  查看任务
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else class="empty-hint">本次变更未匹配到回归映射，未生成评测任务。</p>

      <div class="sub-title">自动生成的评测报告</div>
      <div v-if="(lastRegression.reports?.length ?? 0) > 0" class="case-list">
        <article v-for="report in lastRegression.reports" :key="`reg-report-${report.reportId}`" class="case-card">
          <div class="case-head">
            <strong class="mono">{{ report.reportId }}</strong>
            <span class="chip chip--mono">taskId {{ report.taskId }}</span>
            <span class="chip">{{ report.layer }}</span>
            <StatusTag
              :status="report.passed ? 'PASSED' : 'FAILED'"
              :label="report.passed ? 'passed · 通过' : 'passed · 未通过'"
              :tone="report.passed ? 'success' : 'danger'"
              size="sm"
            />
            <StatusTag
              :status="report.blocksRelease ? 'BLOCKED' : 'OK'"
              :label="report.blocksRelease ? 'blocksRelease · 阻断' : 'blocksRelease · 不阻断'"
              :tone="report.blocksRelease ? 'danger' : 'success'"
              size="sm"
            />
            <StatusTag
              :status="report.baselineUpdated ? 'UPDATED' : 'UNCHANGED'"
              :label="report.baselineUpdated ? '基线已更新' : '基线未更新'"
              :tone="report.baselineUpdated ? 'info' : 'neutral'"
              size="sm"
            />
            <StatusTag
              :status="report.regressed ? 'FAILED' : 'PASSED'"
              :label="report.regressed ? '出现回归' : '无回归'"
              :tone="report.regressed ? 'danger' : 'success'"
              size="sm"
            />
            <button type="button" class="btn btn--sm" @click="handleSelectTask(report.taskId)">查看完整报告</button>
          </div>
          <p v-if="report.conclusion" class="field-hint">结论：{{ report.conclusion }}</p>
          <div class="chip-row">
            <span
              v-for="[metric, value] in Object.entries(report.metrics ?? {})"
              :key="`${report.reportId}-${metric}`"
              class="chip chip--mono"
            >
              {{ metric }}={{ formatMetric(value) }}
            </span>
          </div>
        </article>
      </div>
      <p v-else class="empty-hint">本次变更暂无评测报告。</p>
    </section>
  </section>
</template>

<style scoped>
.evaluation-panel {
  min-width: 0;
}

.form-stack {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.gate-badges {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.case-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.case-card {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px 12px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #ffffff;
}

.case-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.case-details summary {
  cursor: pointer;
  font-size: 12px;
  color: var(--harness-text-muted);
}
</style>
