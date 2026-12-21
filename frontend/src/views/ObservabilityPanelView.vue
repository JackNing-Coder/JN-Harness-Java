<script setup lang="ts">
/**
 * 可观测面板：Trace 列表与链路树/瀑布视图、关联日志与审计抽屉、结构化日志筛选、
 * 指标快照卡片与 ECharts 趋势图、审计查询、告警规则/活动告警/通知记录与手动评估。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import type { EChartsCoreOption } from 'echarts/core'
import EChart from '../components/common/EChart.vue'
import JsonViewer from '../components/common/JsonViewer.vue'
import KeyValueList from '../components/common/KeyValueList.vue'
import StatePanel from '../components/common/StatePanel.vue'
import StatusTag from '../components/common/StatusTag.vue'
import {
  formatTimestamp,
  ringLabelOf,
  type KeyValueItem,
  type StatusTone,
} from '../components/common/types'
import type { MetricsTimeseriesQuery } from '../api/console'
import type {
  ObservabilityAuditDto,
  ObservabilityDimensionStatsDto,
  ObservabilitySpanDto,
} from '../api/types'
import { useContextStore } from '../stores/context'
import { useObservabilityStore } from '../stores/observability'

interface SpanRow {
  span: ObservabilitySpanDto
  depth: number
  offsetPercent: number
  widthPercent: number
}

interface MetricCard {
  label: string
  value: string
  sub: string
}

interface DimensionRow {
  key: string
  calls: number
  errors: number
  tokens: number
  avgLatencyMs: number
}

interface NotificationRow {
  key: string
  alertId: string
  ruleName: string
  status: string
  receiver: string
  message: string
  sentAtMillis: number
}

const observabilityStore = useObservabilityStore()
const contextStore = useContextStore()

const LOG_LEVEL_OPTIONS = [
  { value: '', label: '全部级别' },
  { value: 'TRACE', label: 'TRACE' },
  { value: 'DEBUG', label: 'DEBUG' },
  { value: 'INFO', label: 'INFO' },
  { value: 'WARN', label: 'WARN' },
  { value: 'ERROR', label: 'ERROR' },
]

const AUDIT_CATEGORY_OPTIONS = [
  'PLAN',
  'MODEL_CALL',
  'TOOL_DECISION',
  'TOOL_RESULT',
  'EVIDENCE',
  'APPROVAL',
  'CONCLUSION',
  'CONSOLE_ACTION',
  'CROSS_TENANT_ACCESS',
]

const QUICK_RANGE_BUCKET_MS: Record<number, number> = {
  15: 30000,
  30: 30000,
  60: 60000,
  360: 360000,
}

const ALERT_METRIC_LABELS: Record<string, string> = {
  MODEL_ERROR_RATE: '模型错误率',
  QUOTA_UTILIZATION: '配额利用率',
  TOOL_REJECTION_RATE: '工具拒绝率',
  HEARTBEAT_LOSS: '心跳丢失',
  QUEUE_BACKLOG: '队列积压',
}

const RATIO_ALERT_METRICS = new Set(['MODEL_ERROR_RATE', 'QUOTA_UTILIZATION', 'TOOL_REJECTION_RATE'])

// ---------------------------------------------------------------------------
// 表单与本地状态
// ---------------------------------------------------------------------------

const traceForm = reactive({ limit: '50', spanLimit: '20' })
const traceFormError = ref('')
const selectedSpanId = ref<string | null>(null)
const drawerOpen = ref(false)

const logForm = reactive({ traceId: '', level: '', component: '', limit: '100' })
const logFormError = ref('')

const metricForm = reactive({ from: '', to: '', bucketMs: '30000' })
const metricFormError = ref('')

const auditForm = reactive({ category: '', traceId: '', executionId: '', limit: '100' })
const auditFormError = ref('')
const expandedAuditId = ref<string | null>(null)

// ---------------------------------------------------------------------------
// 通用格式化与校验辅助
// ---------------------------------------------------------------------------

function nonEmpty(value: string | number | null | undefined): string | undefined {
  const trimmed = String(value ?? '').trim()
  return trimmed === '' ? undefined : trimmed
}

function validateIntegerInRange(
  text: string | number | null | undefined,
  field: string,
  min: number,
  max: number,
): { value?: number; error?: string } {
  const raw = String(text ?? '').trim()
  if (raw === '') {
    return { value: undefined }
  }
  const num = Number(raw)
  if (!Number.isInteger(num) || num < min || num > max) {
    return { error: `${field} 必须是 ${min}–${max} 之间的整数` }
  }
  return { value: num }
}

function parseDateTimeInput(
  value: string | number | null | undefined,
  field: string,
): { iso?: string; error?: string } {
  const raw = String(value ?? '').trim()
  if (raw === '') {
    return {}
  }
  const date = new Date(raw)
  if (Number.isNaN(date.getTime())) {
    return { error: `${field} 不是有效的时间` }
  }
  return { iso: date.toISOString() }
}

function toLocalInputValue(date: Date): string {
  const pad = (part: number) => String(part).padStart(2, '0')
  return [
    `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`,
    `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`,
  ].join('T')
}

function bucketLabel(millis: number): string {
  const date = new Date(millis)
  const pad = (part: number) => String(part).padStart(2, '0')
  return `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

function formatCount(value: number | null | undefined, digits = 2): string {
  if (value === null || value === undefined || !Number.isFinite(value)) {
    return '—'
  }
  if (Number.isInteger(value)) {
    return String(value)
  }
  return value.toFixed(digits)
}

function formatPercent(ratio: number | null | undefined, digits = 1): string {
  if (ratio === null || ratio === undefined || !Number.isFinite(ratio)) {
    return '—'
  }
  return `${(ratio * 100).toFixed(digits)}%`
}

function formatMs(value: number | null | undefined): string {
  if (value === null || value === undefined || !Number.isFinite(value)) {
    return '—'
  }
  if (Math.abs(value) < 1000) {
    return `${Math.round(value)} ms`
  }
  return `${(value / 1000).toFixed(2)} s`
}

function hasFields(fields: Record<string, unknown> | null | undefined): boolean {
  return !!fields && Object.keys(fields).length > 0
}

function levelTone(level: string): StatusTone {
  switch ((level ?? '').toUpperCase()) {
    case 'ERROR':
    case 'FATAL':
      return 'danger'
    case 'WARN':
    case 'WARNING':
      return 'warning'
    case 'INFO':
      return 'info'
    default:
      return 'neutral'
  }
}

function auditCategoryTone(category: string): StatusTone {
  switch ((category ?? '').toUpperCase()) {
    case 'CROSS_TENANT_ACCESS':
      return 'danger'
    case 'APPROVAL':
      return 'warning'
    case 'TOOL_DECISION':
    case 'CONCLUSION':
    case 'CONSOLE_ACTION':
      return 'info'
    default:
      return 'neutral'
  }
}

function alertStatusTone(status: string): StatusTone {
  const key = (status ?? '').toUpperCase()
  if (key === 'FIRING' || key === 'ACTIVE') {
    return 'danger'
  }
  if (key === 'RESOLVED') {
    return 'success'
  }
  return 'neutral'
}

function alertStatusLabel(status: string): string {
  const key = (status ?? '').toUpperCase()
  if (key === 'FIRING') {
    return '触发中'
  }
  if (key === 'RESOLVED') {
    return '已恢复'
  }
  return status || '—'
}

function severityTone(severity: string): StatusTone {
  const key = (severity ?? '').toUpperCase()
  if (key === 'CRITICAL') {
    return 'danger'
  }
  if (key === 'WARNING') {
    return 'warning'
  }
  if (key === 'INFO') {
    return 'info'
  }
  return 'neutral'
}

function metricLabel(metric: string | null | undefined): string {
  if (!metric) {
    return '—'
  }
  return ALERT_METRIC_LABELS[metric] ?? metric
}

function formatMetricValue(metric: string | null | undefined, value: number): string {
  if (!Number.isFinite(value)) {
    return '—'
  }
  if (metric && RATIO_ALERT_METRICS.has(metric)) {
    return formatPercent(value)
  }
  return formatCount(value)
}

// ---------------------------------------------------------------------------
// Trace 列表、链路树/瀑布与抽屉
// ---------------------------------------------------------------------------

const spanRows = computed<SpanRow[]>(() =>
  buildSpanRows(
    observabilityStore.traceDetail?.trace.spans ?? [],
    observabilityStore.traceDetail?.trace.rootSpanId,
  ),
)

function buildSpanRows(
  spans: ReadonlyArray<ObservabilitySpanDto>,
  rootSpanId?: string,
): SpanRow[] {
  if (spans.length === 0) {
    return []
  }
  const byId = new Map<string, ObservabilitySpanDto>()
  for (const span of spans) {
    if (span.spanId) {
      byId.set(span.spanId, span)
    }
  }
  const children = new Map<string, ObservabilitySpanDto[]>()
  const roots: ObservabilitySpanDto[] = []
  for (const span of spans) {
    const parentId = span.parentSpanId
    if (parentId && parentId !== span.spanId && byId.has(parentId)) {
      const list = children.get(parentId) ?? []
      list.push(span)
      children.set(parentId, list)
    } else {
      roots.push(span)
    }
  }
  const sortSpans = (a: ObservabilitySpanDto, b: ObservabilitySpanDto): number =>
    a.startMillis - b.startMillis || a.spanId.localeCompare(b.spanId)
  roots.sort(sortSpans)
  for (const list of children.values()) {
    list.sort(sortSpans)
  }

  const traceStart = Math.min(...spans.map((span) => span.startMillis))
  const traceEnd = Math.max(...spans.map((span) => span.endMillis))
  const total = Math.max(traceEnd - traceStart, 1)
  const rows: SpanRow[] = []
  const visited = new Set<string>()

  const walk = (span: ObservabilitySpanDto, depth: number): void => {
    if (visited.has(span.spanId)) {
      return
    }
    visited.add(span.spanId)
    const rawOffset = ((span.startMillis - traceStart) / total) * 100
    const offset = Math.min(Math.max(rawOffset, 0), 99)
    const spanLength = Math.max(span.endMillis - span.startMillis, span.durationMillis, 0)
    const rawWidth = (spanLength / total) * 100
    const width = Math.max(Math.min(rawWidth, 100 - offset), 1)
    rows.push({
      span,
      depth,
      offsetPercent: Number(offset.toFixed(2)),
      widthPercent: Number(width.toFixed(2)),
    })
    for (const child of children.get(span.spanId) ?? []) {
      walk(child, depth + 1)
    }
  }

  const preferredRoot = rootSpanId ? byId.get(rootSpanId) : undefined
  const orderedRoots = preferredRoot
    ? [preferredRoot, ...roots.filter((span) => span.spanId !== preferredRoot.spanId)]
    : roots
  for (const root of orderedRoots) {
    walk(root, 0)
  }
  for (const span of spans) {
    if (!visited.has(span.spanId)) {
      walk(span, 0)
    }
  }
  return rows
}

const selectedSpan = computed<ObservabilitySpanDto | null>(() => {
  const spans = observabilityStore.traceDetail?.trace.spans ?? []
  if (spans.length === 0) {
    return null
  }
  const chosenId = selectedSpanId.value
  if (chosenId) {
    const found = spans.find((span) => span.spanId === chosenId)
    if (found) {
      return found
    }
  }
  const rootId = observabilityStore.traceDetail?.trace.rootSpanId
  return (
    (rootId ? spans.find((span) => span.spanId === rootId) : undefined) ??
    spans.find((span) => !span.parentSpanId) ??
    spans[0] ??
    null
  )
})

const traceStatus = computed(() => {
  const span = selectedSpan.value
  if (span) {
    return span.status || (span.error ? 'ERROR' : 'OK')
  }
  const spans = observabilityStore.traceDetail?.trace.spans ?? []
  const root = spans[0]
  if (root) {
    return root.status || (root.error ? 'ERROR' : 'OK')
  }
  return ''
})

const traceDetailItems = computed<KeyValueItem[]>(() => {
  const detail = observabilityStore.traceDetail
  if (!detail) {
    return []
  }
  const trace = detail.trace
  return [
    { label: 'traceId', value: trace.traceId, mono: true },
    { label: 'rootSpanId', value: trace.rootSpanId ?? '—', mono: true },
    { label: '总耗时', value: formatMs(trace.totalDurationMs), mono: true },
    { label: '跨度完整度', value: trace.complete ? '完整（complete）' : '不完整（存在缺失 span）' },
    { label: 'Span 数量', value: trace.spans.length, mono: true },
    { label: '关联日志 / 审计', value: `${detail.logs.length} / ${detail.audits.length}`, mono: true },
  ]
})

const selectedSpanItems = computed<KeyValueItem[]>(() => {
  const span = selectedSpan.value
  if (!span) {
    return []
  }
  return [
    { label: 'spanId', value: span.spanId, mono: true },
    { label: 'parentSpanId', value: span.parentSpanId ?? '（根 span）', mono: true },
    { label: 'name', value: span.name },
    { label: '状态 / 错误', value: `${span.status || '—'} / ${span.error ? '是' : '否'}` },
    { label: '开始时间', value: formatTimestamp(span.startMillis), mono: true },
    { label: '结束时间', value: formatTimestamp(span.endMillis), mono: true },
    { label: '耗时', value: formatMs(span.durationMillis), mono: true },
    { label: '层级 depth', value: span.depth, mono: true },
    {
      label: '租户 / 执行 / Agent',
      value: `${span.tenantId ?? '—'} / ${span.executionId ?? '—'} / ${span.agentId ?? '—'}`,
      mono: true,
    },
  ]
})

const drawerLogs = computed(() => observabilityStore.traceDetail?.logs ?? [])
const drawerAudits = computed(() => observabilityStore.traceDetail?.audits ?? [])

function handleLoadTraces(): Promise<unknown> {
  traceFormError.value = ''
  const limit = validateIntegerInRange(traceForm.limit, 'limit', 1, 200)
  if (limit.error) {
    traceFormError.value = limit.error
    return Promise.resolve(undefined)
  }
  const spanLimit = validateIntegerInRange(traceForm.spanLimit, 'spanLimit', 1, 200)
  if (spanLimit.error) {
    traceFormError.value = spanLimit.error
    return Promise.resolve(undefined)
  }
  return observabilityStore.loadTraces({ limit: limit.value, spanLimit: spanLimit.value })
}

async function handleSelectTrace(traceId: string): Promise<void> {
  const id = (traceId ?? '').trim()
  if (!id) {
    return
  }
  selectedSpanId.value = null
  drawerOpen.value = false
  logForm.traceId = id
  const detail = await observabilityStore.loadTraceDetail(id)
  if (detail) {
    selectedSpanId.value =
      detail.trace.rootSpanId ?? detail.trace.spans[0]?.spanId ?? (null as string | null)
    await observabilityStore.loadLogs(buildLogQuery())
  }
}

function handleSelectSpan(spanId: string): void {
  selectedSpanId.value = spanId
}

function openDrawer(): void {
  if (!observabilityStore.traceDetail) {
    return
  }
  drawerOpen.value = true
}

function retryTraceDetail(): void {
  const id = observabilityStore.selectedTraceId
  if (id) {
    void handleSelectTrace(id)
  }
}

// ---------------------------------------------------------------------------
// 结构化日志
// ---------------------------------------------------------------------------

function buildLogQuery(): {
  traceId?: string
  level?: string
  component?: string
  limit?: number
} {
  const limit = validateIntegerInRange(logForm.limit, 'limit', 1, 500)
  return {
    traceId: nonEmpty(logForm.traceId),
    level: nonEmpty(logForm.level),
    component: nonEmpty(logForm.component),
    limit: limit.value,
  }
}

async function handleSearchLogs(): Promise<void> {
  logFormError.value = ''
  const limit = validateIntegerInRange(logForm.limit, 'limit', 1, 500)
  if (limit.error) {
    logFormError.value = limit.error
    return
  }
  await observabilityStore.loadLogs(buildLogQuery())
}

async function handleResetLogs(): Promise<void> {
  logFormError.value = ''
  logForm.traceId = ''
  logForm.level = ''
  logForm.component = ''
  logForm.limit = '100'
  await observabilityStore.loadLogs({})
}

// ---------------------------------------------------------------------------
// 指标快照与趋势
// ---------------------------------------------------------------------------

const metricSnapshot = computed(() => observabilityStore.metricSnapshot)

const shortCircuitEntries = computed(() =>
  Object.entries(metricSnapshot.value?.shortCircuitByRing ?? {})
    .map(([ring, count]) => ({ ring, label: ringLabelOf(ring), count: Number(count) || 0 }))
    .filter((entry) => entry.count > 0)
    .sort((a, b) => b.count - a.count || a.ring.localeCompare(b.ring)),
)

const shortCircuitTotal = computed(() =>
  shortCircuitEntries.value.reduce((sum, entry) => sum + entry.count, 0),
)

const metricCards = computed<MetricCard[]>(() => {
  const snapshot = metricSnapshot.value
  if (!snapshot) {
    return []
  }
  const shortCircuitSummary =
    shortCircuitEntries.value.length > 0
      ? shortCircuitEntries.value.map((entry) => `${entry.label}×${entry.count}`).join(' · ')
      : '暂无短路记录'
  return [
    {
      label: '模型调用',
      value: formatCount(snapshot.modelCalls),
      sub: `错误 ${snapshot.modelErrors} · 错误率 ${formatPercent(snapshot.modelErrorRate)} · 平均延迟 ${formatMs(snapshot.avgLatencyMs)}`,
    },
    {
      label: 'Token 与缓存',
      value: formatCount(snapshot.totalTokens),
      sub: `缓存命中 ${snapshot.cacheHits}（${formatPercent(snapshot.cacheHitRate)}） · 降级 ${snapshot.degradedCalls}`,
    },
    {
      label: '工具决策',
      value: formatCount(snapshot.toolDecisions),
      sub: `拒绝 ${snapshot.toolRejections}（${formatPercent(snapshot.toolRejectionRate)}）`,
    },
    {
      label: '短路总数',
      value: formatCount(shortCircuitTotal.value),
      sub: shortCircuitSummary,
    },
    {
      label: '会话队列',
      value: formatCount(snapshot.maxQueueLength),
      sub: `平均等待 ${formatMs(snapshot.avgQueueWaitMs)}`,
    },
    {
      label: '心跳',
      value: formatCount(snapshot.heartbeatLosts),
      sub: `强制结束 ${snapshot.forceEnds}`,
    },
    {
      label: 'SSE 连接',
      value: formatCount(snapshot.sseConnections),
      sub: '当前租户活跃连接',
    },
    {
      label: '配额利用率',
      value: formatPercent(snapshot.maxQuotaUtilization),
      sub: `租户 ${snapshot.tenantId}`,
    },
  ]
})

const snapshotRangeText = computed(() => {
  const snapshot = metricSnapshot.value
  if (!snapshot) {
    return ''
  }
  if (!snapshot.fromMillis && !snapshot.toMillis) {
    return '全量窗口（未指定时间区间）'
  }
  const from = snapshot.fromMillis ? formatTimestamp(snapshot.fromMillis) : '最早'
  const to = snapshot.toMillis ? formatTimestamp(snapshot.toMillis) : '最新'
  return `${from} ~ ${to}`
})

function toDimensionRows(
  source: Record<string, ObservabilityDimensionStatsDto> | undefined,
): DimensionRow[] {
  return Object.entries(source ?? {})
    .map(([key, stats]) => ({
      key,
      calls: stats?.calls ?? 0,
      errors: stats?.errors ?? 0,
      tokens: stats?.tokens ?? 0,
      avgLatencyMs: stats?.avgLatencyMs ?? 0,
    }))
    .sort((a, b) => b.calls - a.calls || a.key.localeCompare(b.key))
}

const agentRows = computed(() => toDimensionRows(metricSnapshot.value?.byAgent))
const modelRows = computed(() => toDimensionRows(metricSnapshot.value?.byModel))

const trendBuckets = computed(() => observabilityStore.metricTimeseries?.buckets ?? [])
const trendEmpty = computed(() => trendBuckets.value.length === 0)

function shortCircuitTotalOf(bucket: { shortCircuit: Record<string, number> }): number {
  return Object.values(bucket.shortCircuit ?? {}).reduce(
    (sum, value) => sum + (Number(value) || 0),
    0,
  )
}

const trendLineOption = computed<EChartsCoreOption>(() => {
  const buckets = trendBuckets.value
  const labels = buckets.map((bucket) => bucketLabel(bucket.bucketStartMillis))
  return {
    color: ['#2563eb', '#dc2626', '#16a34a', '#f59e0b', '#7c3aed', '#db2777', '#0891b2'],
    tooltip: { trigger: 'axis' },
    legend: { top: 0, type: 'scroll' },
    grid: { left: 52, right: 64, top: 48, bottom: 32 },
    xAxis: { type: 'category', boundaryGap: false, data: labels },
    yAxis: [
      { type: 'value', name: '次数', minInterval: 1 },
      { type: 'value', name: 'Token' },
    ],
    series: [
      {
        name: '模型调用',
        type: 'line',
        smooth: true,
        showSymbol: false,
        data: buckets.map((b) => b.modelCalls),
      },
      {
        name: '模型错误',
        type: 'line',
        smooth: true,
        showSymbol: false,
        data: buckets.map((b) => b.modelErrors),
      },
      {
        name: '工具决策',
        type: 'line',
        smooth: true,
        showSymbol: false,
        data: buckets.map((b) => b.toolDecisions),
      },
      {
        name: '工具拒绝',
        type: 'line',
        smooth: true,
        showSymbol: false,
        data: buckets.map((b) => b.toolRejections),
      },
      {
        name: '缓存命中',
        type: 'line',
        smooth: true,
        showSymbol: false,
        data: buckets.map((b) => b.cacheHits),
      },
      {
        name: '短路总数',
        type: 'line',
        smooth: true,
        showSymbol: false,
        data: buckets.map((b) => shortCircuitTotalOf(b)),
      },
      {
        name: 'Token',
        type: 'line',
        smooth: true,
        showSymbol: false,
        yAxisIndex: 1,
        data: buckets.map((b) => b.totalTokens),
      },
    ],
  }
})

const trendBarOption = computed<EChartsCoreOption>(() => {
  const buckets = trendBuckets.value
  const labels = buckets.map((bucket) => bucketLabel(bucket.bucketStartMillis))
  return {
    color: ['#2563eb', '#dc2626', '#f59e0b', '#16a34a', '#7c3aed'],
    tooltip: { trigger: 'axis' },
    legend: { top: 0, type: 'scroll' },
    grid: { left: 52, right: 72, top: 48, bottom: 32 },
    xAxis: { type: 'category', data: labels },
    yAxis: [
      { type: 'value', name: '数量', minInterval: 1 },
      { type: 'value', name: '等待ms / 利用率%' },
    ],
    series: [
      { name: '队列最大长度', type: 'bar', data: buckets.map((b) => b.maxQueue) },
      { name: '心跳丢失', type: 'bar', data: buckets.map((b) => b.lostHeartbeats) },
      { name: '强制结束', type: 'bar', data: buckets.map((b) => b.forceEnds) },
      {
        name: '平均等待(ms)',
        type: 'line',
        smooth: true,
        showSymbol: false,
        yAxisIndex: 1,
        data: buckets.map((b) => Number((b.avgWait ?? 0).toFixed(1))),
      },
      {
        name: '配额利用率(%)',
        type: 'line',
        smooth: true,
        showSymbol: false,
        yAxisIndex: 1,
        data: buckets.map((b) => Number(((b.maxQuotaUtilization ?? 0) * 100).toFixed(1))),
      },
    ],
  }
})

async function handleLoadMetrics(): Promise<void> {
  metricFormError.value = ''
  const from = parseDateTimeInput(metricForm.from, 'from')
  if (from.error) {
    metricFormError.value = from.error
    return
  }
  const to = parseDateTimeInput(metricForm.to, 'to')
  if (to.error) {
    metricFormError.value = to.error
    return
  }
  if (from.iso && to.iso && new Date(from.iso).getTime() > new Date(to.iso).getTime()) {
    metricFormError.value = 'from 不能晚于 to'
    return
  }
  let bucketMs: number | undefined
  const bucketRaw = String(metricForm.bucketMs ?? '').trim()
  if (bucketRaw !== '') {
    const parsedBucket = Number(bucketRaw)
    if (!Number.isFinite(parsedBucket) || parsedBucket < 1) {
      metricFormError.value = 'bucketMs 必须是大于 0 的数值'
      return
    }
    bucketMs = Math.floor(parsedBucket)
  }
  const query: MetricsTimeseriesQuery = {}
  if (from.iso) {
    query.from = from.iso
  }
  if (to.iso) {
    query.to = to.iso
  }
  if (bucketMs !== undefined) {
    query.bucketMs = bucketMs
  }
  await observabilityStore.loadMetrics(query)
}

async function applyQuickRange(minutes: number): Promise<void> {
  const to = new Date(Math.floor(Date.now() / 1000) * 1000)
  const from = new Date(to.getTime() - minutes * 60000)
  metricForm.from = toLocalInputValue(from)
  metricForm.to = toLocalInputValue(to)
  metricForm.bucketMs = String(QUICK_RANGE_BUCKET_MS[minutes] ?? 30000)
  await handleLoadMetrics()
}

async function applyOverLimitRange(): Promise<void> {
  const to = new Date(Math.floor(Date.now() / 1000) * 1000)
  const from = new Date(to.getTime() - 3600000)
  metricForm.from = toLocalInputValue(from)
  metricForm.to = toLocalInputValue(to)
  metricForm.bucketMs = '30000'
  await handleLoadMetrics()
}

async function handleReloadSnapshot(): Promise<void> {
  await observabilityStore.loadMetricSnapshot()
}

// ---------------------------------------------------------------------------
// 审计查询
// ---------------------------------------------------------------------------

function handleReloadAudits(): Promise<unknown> {
  return handleSearchAudits()
}

async function handleSearchAudits(): Promise<void> {
  auditFormError.value = ''
  const limit = validateIntegerInRange(auditForm.limit, 'limit', 1, 500)
  if (limit.error) {
    auditFormError.value = limit.error
    return
  }
  expandedAuditId.value = null
  await observabilityStore.loadAudits({
    category: nonEmpty(auditForm.category),
    traceId: nonEmpty(auditForm.traceId),
    executionId: nonEmpty(auditForm.executionId),
    limit: limit.value,
  })
}

async function handleResetAudits(): Promise<void> {
  auditFormError.value = ''
  auditForm.category = ''
  auditForm.traceId = ''
  auditForm.executionId = ''
  auditForm.limit = '100'
  expandedAuditId.value = null
  await observabilityStore.loadAudits({})
}

function toggleAuditDetail(auditId: string): void {
  expandedAuditId.value = expandedAuditId.value === auditId ? null : auditId
}

function auditDetailItems(audit: ObservabilityAuditDto): KeyValueItem[] {
  return [
    { label: 'auditId', value: audit.auditId, mono: true },
    { label: 'tenantId', value: audit.tenantId, mono: true },
    { label: 'category', value: audit.category, mono: true },
    { label: 'userId', value: audit.userId },
    { label: 'agentId', value: audit.agentId, mono: true },
    { label: 'executionId', value: audit.executionId, mono: true },
    { label: 'traceId', value: audit.traceId, mono: true },
    { label: 'logicalModel', value: audit.logicalModel },
    { label: 'actualModel', value: audit.actualModel },
    { label: 'approver', value: audit.approver },
    { label: 'approvalDecision', value: audit.approvalDecision },
    { label: 'conclusion', value: audit.conclusion },
  ]
}

// ---------------------------------------------------------------------------
// 告警
// ---------------------------------------------------------------------------

const alertRules = computed(() => observabilityStore.alerts?.rules ?? [])
const activeAlerts = computed(() => observabilityStore.alerts?.active ?? [])
const alertHistory = computed(() => observabilityStore.alerts?.history ?? [])

const notificationRows = computed<NotificationRow[]>(() => {
  const rows: NotificationRow[] = []
  const seen = new Set<string>()
  for (const alert of [...activeAlerts.value, ...alertHistory.value]) {
    if (seen.has(alert.alertId)) {
      continue
    }
    seen.add(alert.alertId)
    alert.notifications.forEach((notification, index) => {
      rows.push({
        key: `${alert.alertId}-${index}`,
        alertId: alert.alertId,
        ruleName: alert.ruleName,
        status: alert.status,
        receiver: notification.receiver,
        message: notification.message,
        sentAtMillis: notification.sentAtMillis,
      })
    })
  }
  rows.sort((a, b) => b.sentAtMillis - a.sentAtMillis)
  return rows
})

const alertEvaluationErrorText = computed(
  () => observabilityStore.evaluateAlertsError?.toDisplayText() ?? '',
)

async function handleReloadAlerts(): Promise<void> {
  await observabilityStore.loadAlerts()
}

async function handleEvaluateAlerts(): Promise<void> {
  await observabilityStore.evaluateAlerts()
}

// ---------------------------------------------------------------------------
// 生命周期
// ---------------------------------------------------------------------------

function resetLocalState(): void {
  selectedSpanId.value = null
  drawerOpen.value = false
  expandedAuditId.value = null
  traceFormError.value = ''
  logFormError.value = ''
  metricFormError.value = ''
  auditFormError.value = ''
  traceForm.limit = '50'
  traceForm.spanLimit = '20'
  logForm.traceId = ''
  logForm.level = ''
  logForm.component = ''
  logForm.limit = '100'
  metricForm.from = ''
  metricForm.to = ''
  metricForm.bucketMs = '30000'
  auditForm.category = ''
  auditForm.traceId = ''
  auditForm.executionId = ''
  auditForm.limit = '100'
}

async function loadAll(): Promise<void> {
  await Promise.all([
    handleLoadTraces(),
    handleSearchLogs(),
    handleLoadMetrics(),
    handleSearchAudits(),
    handleReloadAlerts(),
  ])
}

onMounted(() => {
  void loadAll()
})

watch(
  () => contextStore.version,
  () => {
    resetLocalState()
    observabilityStore.reset()
    void loadAll()
  },
)
</script>

<template>
  <section class="console-panel observability-panel">
    <header class="view-header">
      <div>
        <h2>可观测</h2>
        <p>
          查看分布式 Trace 与链路瀑布、结构化日志筛选、运行指标快照与 ECharts 趋势、
          审计记录查询以及告警规则/活动告警/通知记录与手动评估。
        </p>
      </div>
      <div class="view-actions">
        <button type="button" class="btn" :disabled="observabilityStore.loading" @click="loadAll">
          {{ observabilityStore.loading ? '刷新中…' : '刷新全部' }}
        </button>
      </div>
    </header>

    <!-- Trace 列表 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>Trace 列表</h3>
          <span class="panel-hint">
            共 {{ observabilityStore.traces.length }} 条 Trace（当前租户 {{ contextStore.tenantId }}），点击行加载链路详情
          </span>
        </div>
        <div class="panel-actions">
          <label class="inline-field">
            <span class="field-label">limit</span>
            <input
              v-model="traceForm.limit"
              class="input input--short"
              type="number"
              min="1"
              max="200"
            />
          </label>
          <label class="inline-field">
            <span class="field-label">spanLimit</span>
            <input
              v-model="traceForm.spanLimit"
              class="input input--short"
              type="number"
              min="1"
              max="200"
            />
          </label>
          <button
            type="button"
            class="btn btn--sm"
            :disabled="observabilityStore.tracesLoading"
            @click="handleLoadTraces"
          >
            {{ observabilityStore.tracesLoading ? '加载中…' : '加载' }}
          </button>
        </div>
      </header>
      <div v-if="traceFormError" class="inline-warning">{{ traceFormError }}</div>

      <StatePanel
        :loading="observabilityStore.tracesLoading"
        :error="observabilityStore.tracesError"
        :empty="observabilityStore.traces.length === 0"
        loading-text="正在加载 Trace 列表…"
        empty-text="当前租户暂无 Trace，请先在会话/Agent 面板执行一次演示场景"
        @retry="handleLoadTraces"
      >
        <div class="table-wrap scroll-box">
          <table class="data-table">
            <thead>
              <tr>
                <th>traceId</th>
                <th>根 Span</th>
                <th>状态</th>
                <th>耗时</th>
                <th>Span（错误）</th>
                <th>executionId / agentId</th>
                <th>开始时间</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="trace in observabilityStore.traces"
                :key="trace.traceId"
                class="is-clickable"
                :class="{ 'is-active': observabilityStore.selectedTraceId === trace.traceId }"
                @click="handleSelectTrace(trace.traceId)"
              >
                <td class="mono">{{ trace.traceId }}</td>
                <td>{{ trace.rootSpanName ?? '—' }}</td>
                <td>
                  <StatusTag :status="trace.status || 'OK'" size="sm" />
                </td>
                <td class="mono">{{ formatMs(trace.durationMillis) }}</td>
                <td>{{ trace.spanCount }}（{{ trace.errorSpanCount }}）</td>
                <td class="mono">
                  {{ trace.executionId ?? '—' }} / {{ trace.agentId ?? '—' }}
                </td>
                <td class="mono">{{ formatTimestamp(trace.startMillis) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </StatePanel>
    </section>

    <!-- 结构化日志与链路详情 -->
    <div class="panel-grid panel-grid--wide-left">
      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>结构化日志</h3>
            <span class="panel-hint">共 {{ observabilityStore.logs.length }} 条</span>
          </div>
        </header>

        <form class="log-filter" @submit.prevent="handleSearchLogs">
          <div class="field-grid">
            <label class="field">
              <span class="field-label">traceId</span>
              <input
                v-model="logForm.traceId"
                class="input"
                spellcheck="false"
                placeholder="按 traceId 过滤"
              />
            </label>
            <label class="field">
              <span class="field-label">level</span>
              <select v-model="logForm.level" class="input">
                <option
                  v-for="option in LOG_LEVEL_OPTIONS"
                  :key="option.value"
                  :value="option.value"
                >
                  {{ option.label }}
                </option>
              </select>
            </label>
            <label class="field">
              <span class="field-label">component</span>
              <input
                v-model="logForm.component"
                class="input"
                spellcheck="false"
                placeholder="精确匹配组件名"
              />
            </label>
            <label class="field">
              <span class="field-label">limit（1–500）</span>
              <input v-model="logForm.limit" class="input" type="number" min="1" max="500" />
            </label>
          </div>
          <div class="form-actions">
            <button
              type="submit"
              class="btn btn--primary btn--sm"
              :disabled="observabilityStore.logsLoading"
            >
              {{ observabilityStore.logsLoading ? '查询中…' : '查询日志' }}
            </button>
            <button
              type="button"
              class="btn btn--sm"
              :disabled="observabilityStore.logsLoading"
              @click="handleResetLogs"
            >
              重置
            </button>
          </div>
        </form>
        <div v-if="logFormError" class="inline-warning">{{ logFormError }}</div>

        <StatePanel
          :loading="observabilityStore.logsLoading"
          :error="observabilityStore.logsError"
          :empty="observabilityStore.logs.length === 0"
          loading-text="正在加载日志…"
          empty-text="暂无匹配日志（可先执行一次会话演示或放宽筛选条件）"
          @retry="handleSearchLogs"
        >
          <div class="log-list scroll-box log-scroll">
            <div
              v-for="(log, index) in observabilityStore.logs"
              :key="`${log.timestampMillis}-${index}`"
              class="log-item"
            >
              <div class="log-head">
                <StatusTag :status="log.level" :tone="levelTone(log.level)" size="sm" />
                <span class="chip">{{ log.component }}</span>
                <span class="log-time mono">{{ formatTimestamp(log.timestampMillis) }}</span>
              </div>
              <div class="log-message">{{ log.message }}</div>
              <div v-if="log.traceId" class="log-meta">
                <button
                  type="button"
                  class="link-btn mono"
                  @click="handleSelectTrace(log.traceId ?? '')"
                >
                  traceId {{ log.traceId }}
                </button>
              </div>
              <details v-if="hasFields(log.fields)" class="log-fields">
                <summary>字段（{{ Object.keys(log.fields).length }}）</summary>
                <JsonViewer :value="log.fields" :max-height="140" compact />
              </details>
            </div>
          </div>
        </StatePanel>
      </section>

      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>链路详情</h3>
            <span v-if="observabilityStore.selectedTraceId" class="chip chip--mono">
              {{ observabilityStore.selectedTraceId }}
            </span>
            <StatusTag v-if="traceStatus" :status="traceStatus" size="sm" />
          </div>
          <div class="panel-actions">
            <button
              type="button"
              class="btn btn--sm"
              :disabled="!observabilityStore.traceDetail"
              @click="openDrawer"
            >
              关联日志与审计（{{ drawerLogs.length }} / {{ drawerAudits.length }}）
            </button>
          </div>
        </header>
        <p class="panel-hint">
          瀑布视图按父子关系缩进展示跨服务 Span，横条位置对应相对起止时间；点击 Span
          查看属性与精确时间。
        </p>

        <StatePanel
          :loading="observabilityStore.traceDetailLoading"
          :error="observabilityStore.traceDetailError"
          :empty="!observabilityStore.traceDetail"
          loading-text="正在加载链路详情…"
          empty-text="请在上方 Trace 列表中选择一条 Trace，或点击日志/审计中的 traceId"
          @retry="retryTraceDetail"
        >
          <template v-if="observabilityStore.traceDetail">
            <KeyValueList :items="traceDetailItems" :columns="2" />

            <div class="sub-title">链路瀑布（Span 树）</div>
            <div class="span-tree scroll-box span-scroll">
              <div
                v-for="row in spanRows"
                :key="row.span.spanId"
                class="wf-row"
                :class="{
                  'is-active': selectedSpan?.spanId === row.span.spanId,
                  'is-error': row.span.error,
                }"
                @click="handleSelectSpan(row.span.spanId)"
              >
                <div class="wf-meta">
                  <span class="wf-name" :style="{ paddingLeft: `${row.depth * 16}px` }">
                    <span class="wf-branch" aria-hidden="true">{{ row.depth > 0 ? '└ ' : '' }}</span>
                    <span class="mono">{{ row.span.name }}</span>
                  </span>
                  <StatusTag
                    :status="row.span.status || (row.span.error ? 'ERROR' : 'OK')"
                    size="sm"
                  />
                  <span class="wf-duration mono">{{ formatMs(row.span.durationMillis) }}</span>
                </div>
                <div class="wf-bar-track">
                  <div
                    class="wf-bar"
                    :class="{ 'is-error': row.span.error }"
                    :style="{
                      marginLeft: `${row.offsetPercent}%`,
                      width: `${row.widthPercent}%`,
                    }"
                  ></div>
                </div>
                <div class="wf-times mono">
                  {{ formatTimestamp(row.span.startMillis) }} →
                  {{ formatTimestamp(row.span.endMillis) }}
                </div>
              </div>
            </div>

            <template v-if="selectedSpan">
              <div class="sub-title">选中 Span：{{ selectedSpan?.name }}</div>
              <div class="span-detail">
                <KeyValueList :items="selectedSpanItems" :columns="2" />
                <JsonViewer
                  :value="selectedSpan?.attributes ?? {}"
                  title="Span 属性 attributes"
                  :max-height="180"
                />
              </div>
            </template>
          </template>
        </StatePanel>
      </section>
    </div>

    <!-- 指标快照 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>运行指标</h3>
          <span class="panel-hint">当前租户 {{ contextStore.tenantId }} 的实时指标快照</span>
        </div>
        <div class="panel-actions">
          <button
            type="button"
            class="btn btn--sm"
            :disabled="observabilityStore.snapshotLoading"
            @click="handleReloadSnapshot"
          >
            {{ observabilityStore.snapshotLoading ? '刷新中…' : '刷新快照' }}
          </button>
        </div>
      </header>

      <StatePanel
        :loading="observabilityStore.snapshotLoading"
        :error="observabilityStore.snapshotError"
        :empty="!metricSnapshot"
        loading-text="正在加载指标快照…"
        empty-text="暂无指标快照"
        @retry="handleLoadMetrics"
      >
        <template v-if="metricSnapshot">
          <div class="metric-grid">
            <div v-for="card in metricCards" :key="card.label" class="metric-card">
              <span class="metric-label">{{ card.label }}</span>
              <span class="metric-value">{{ card.value }}</span>
              <span class="metric-sub">{{ card.sub }}</span>
            </div>
          </div>

          <div class="sub-title">短路分布（shortCircuitByRing）</div>
          <div v-if="shortCircuitEntries.length > 0" class="chip-row">
            <span
              v-for="entry in shortCircuitEntries"
              :key="entry.ring"
              class="chip chip--warning"
            >
              {{ entry.label }} × {{ entry.count }}
            </span>
          </div>
          <p v-else class="empty-hint">暂无短路记录</p>
          <p class="panel-hint">统计窗口：{{ snapshotRangeText }}</p>

          <div class="panel-grid panel-grid--even">
            <div class="panel-column">
              <div class="sub-title">按 Agent 聚合</div>
              <div v-if="agentRows.length > 0" class="table-wrap">
                <table class="data-table">
                  <thead>
                    <tr>
                      <th>agentId</th>
                      <th>调用</th>
                      <th>错误</th>
                      <th>Token</th>
                      <th>平均延迟</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="row in agentRows" :key="row.key">
                      <td class="mono">{{ row.key }}</td>
                      <td>{{ row.calls }}</td>
                      <td>{{ row.errors }}</td>
                      <td>{{ row.tokens }}</td>
                      <td class="mono">{{ formatMs(row.avgLatencyMs) }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
              <p v-else class="empty-hint">暂无按 Agent 聚合数据</p>
            </div>
            <div class="panel-column">
              <div class="sub-title">按模型聚合</div>
              <div v-if="modelRows.length > 0" class="table-wrap">
                <table class="data-table">
                  <thead>
                    <tr>
                      <th>模型</th>
                      <th>调用</th>
                      <th>错误</th>
                      <th>Token</th>
                      <th>平均延迟</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="row in modelRows" :key="row.key">
                      <td class="mono">{{ row.key }}</td>
                      <td>{{ row.calls }}</td>
                      <td>{{ row.errors }}</td>
                      <td>{{ row.tokens }}</td>
                      <td class="mono">{{ formatMs(row.avgLatencyMs) }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
              <p v-else class="empty-hint">暂无按模型聚合数据</p>
            </div>
          </div>
        </template>
      </StatePanel>
    </section>

    <!-- 指标趋势 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>指标趋势</h3>
          <span class="panel-hint">
            ECharts 折线/柱状趋势图；桶数上限 60，超出时后端返回 VALIDATION_ERROR
          </span>
        </div>
        <div class="panel-actions">
          <button type="button" class="btn btn--sm" @click="applyQuickRange(15)">最近 15 分钟</button>
          <button type="button" class="btn btn--sm" @click="applyQuickRange(30)">最近 30 分钟</button>
          <button type="button" class="btn btn--sm" @click="applyQuickRange(60)">最近 1 小时</button>
          <button type="button" class="btn btn--sm" @click="applyQuickRange(360)">最近 6 小时</button>
          <button type="button" class="btn btn--sm btn--ghost" @click="applyOverLimitRange">
            超限验证（1h / 30s 桶）
          </button>
        </div>
      </header>

      <form class="toolbar" @submit.prevent="handleLoadMetrics">
        <label class="field">
          <span class="field-label">from（可选，datetime-local）</span>
          <input v-model="metricForm.from" class="input" type="datetime-local" step="1" />
        </label>
        <label class="field">
          <span class="field-label">to（可选，datetime-local）</span>
          <input v-model="metricForm.to" class="input" type="datetime-local" step="1" />
        </label>
        <label class="field">
          <span class="field-label">bucketMs（桶宽毫秒）</span>
          <input v-model="metricForm.bucketMs" class="input" type="number" min="1" step="1000" />
        </label>
        <button
          type="submit"
          class="btn btn--primary btn--sm"
          :disabled="observabilityStore.timeseriesLoading"
        >
          {{ observabilityStore.timeseriesLoading ? '查询中…' : '查询指标' }}
        </button>
      </form>
      <div v-if="metricFormError" class="inline-warning">{{ metricFormError }}</div>
      <p class="panel-hint">
        留空 from/to 时后端默认取最近 15 分钟、默认桶宽 30 秒（约 30 个桶）；桶数 =
        ceil((to - from) / bucketMs)，超过 60 时返回 VALIDATION_ERROR（details.field = bucketMs）。
      </p>

      <StatePanel
        :loading="observabilityStore.timeseriesLoading"
        :error="observabilityStore.timeseriesError"
        :empty="trendEmpty"
        loading-text="正在加载指标趋势…"
        empty-text="暂无趋势桶数据"
        @retry="handleLoadMetrics"
      >
        <template v-if="observabilityStore.metricTimeseries">
          <div class="chip-row trend-meta">
            <span class="chip chip--mono">
              from {{ formatTimestamp(observabilityStore.metricTimeseries.fromMillis) }}
            </span>
            <span class="chip chip--mono">
              to {{ formatTimestamp(observabilityStore.metricTimeseries.toMillis) }}
            </span>
            <span class="chip chip--mono">
              bucketMs {{ observabilityStore.metricTimeseries.bucketMs }}
            </span>
            <span class="chip chip--mono">
              bucketCount {{ observabilityStore.metricTimeseries.bucketCount }}
            </span>
          </div>
          <div class="chart-stack">
            <div>
              <div class="sub-title">模型 / 工具 / 缓存 / 短路趋势（折线）</div>
              <EChart :option="trendLineOption" :height="320" />
            </div>
            <div>
              <div class="sub-title">队列 / 心跳 / 强制结束 / 配额趋势（柱状 + 折线）</div>
              <EChart :option="trendBarOption" :height="300" />
            </div>
          </div>
        </template>
      </StatePanel>
    </section>

    <!-- 审计记录 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>审计记录</h3>
          <span class="panel-hint">
            共 {{ observabilityStore.audits.length }} 条（按类别 / traceId / executionId 查询）
          </span>
        </div>
        <div class="panel-actions">
          <button
            type="button"
            class="btn btn--sm"
            :disabled="observabilityStore.auditsLoading"
            @click="handleReloadAudits"
          >
            {{ observabilityStore.auditsLoading ? '刷新中…' : '刷新审计' }}
          </button>
        </div>
      </header>

      <form class="toolbar" @submit.prevent="handleSearchAudits">
        <label class="field">
          <span class="field-label">category</span>
          <select v-model="auditForm.category" class="input">
            <option value="">全部类别</option>
            <option v-for="category in AUDIT_CATEGORY_OPTIONS" :key="category" :value="category">
              {{ category }}
            </option>
          </select>
        </label>
        <label class="field">
          <span class="field-label">traceId</span>
          <input
            v-model="auditForm.traceId"
            class="input"
            spellcheck="false"
            placeholder="按 traceId 过滤"
          />
        </label>
        <label class="field">
          <span class="field-label">executionId</span>
          <input
            v-model="auditForm.executionId"
            class="input"
            spellcheck="false"
            placeholder="按 executionId 过滤"
          />
        </label>
        <label class="field">
          <span class="field-label">limit（1–500）</span>
          <input v-model="auditForm.limit" class="input" type="number" min="1" max="500" />
        </label>
        <button
          type="submit"
          class="btn btn--primary btn--sm"
          :disabled="observabilityStore.auditsLoading"
        >
          {{ observabilityStore.auditsLoading ? '查询中…' : '查询审计' }}
        </button>
        <button
          type="button"
          class="btn btn--sm"
          :disabled="observabilityStore.auditsLoading"
          @click="handleResetAudits"
        >
          重置
        </button>
      </form>
      <div v-if="auditFormError" class="inline-warning">{{ auditFormError }}</div>

      <StatePanel
        :loading="observabilityStore.auditsLoading"
        :error="observabilityStore.auditsError"
        :empty="observabilityStore.audits.length === 0"
        loading-text="正在加载审计记录…"
        empty-text="暂无匹配审计记录"
        @retry="handleReloadAudits"
      >
        <div class="table-wrap scroll-box">
          <table class="data-table">
            <thead>
              <tr>
                <th>时间</th>
                <th>类别</th>
                <th>summary</th>
                <th>userId / agentId</th>
                <th>traceId / executionId</th>
                <th>详情</th>
              </tr>
            </thead>
            <tbody>
              <template v-for="audit in observabilityStore.audits" :key="audit.auditId">
                <tr>
                  <td class="mono">{{ formatTimestamp(audit.timestampMillis) }}</td>
                  <td>
                    <StatusTag
                      :status="audit.category"
                      :tone="auditCategoryTone(audit.category)"
                      size="sm"
                    />
                  </td>
                  <td>{{ audit.summary ?? '—' }}</td>
                  <td class="mono">{{ audit.userId ?? '—' }} / {{ audit.agentId ?? '—' }}</td>
                  <td>
                    <div class="audit-ref">
                      <button
                        v-if="audit.traceId"
                        type="button"
                        class="link-btn mono"
                        @click="handleSelectTrace(audit.traceId ?? '')"
                      >
                        {{ audit.traceId }}
                      </button>
                      <span v-else class="mono">—</span>
                      <span class="mono">{{ audit.executionId ?? '—' }}</span>
                    </div>
                  </td>
                  <td>
                    <button
                      type="button"
                      class="btn btn--sm"
                      @click="toggleAuditDetail(audit.auditId)"
                    >
                      {{ expandedAuditId === audit.auditId ? '收起' : '展开' }}
                    </button>
                  </td>
                </tr>
                <tr v-if="expandedAuditId === audit.auditId" class="audit-detail-row">
                  <td colspan="6">
                    <div class="audit-detail">
                      <KeyValueList :items="auditDetailItems(audit)" :columns="2" />
                      <JsonViewer :value="audit.detail" title="detail" :max-height="180" />
                      <div v-if="audit.evidenceIds.length > 0" class="chip-row">
                        <span class="chip">evidenceIds</span>
                        <span
                          v-for="evidenceId in audit.evidenceIds"
                          :key="evidenceId"
                          class="chip chip--mono"
                        >
                          {{ evidenceId }}
                        </span>
                      </div>
                    </div>
                  </td>
                </tr>
              </template>
            </tbody>
          </table>
        </div>
      </StatePanel>
    </section>

    <!-- 告警 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>告警</h3>
          <span class="panel-hint">
            规则 {{ alertRules.length }} 条 · 活动 {{ activeAlerts.length }} 条 · 历史
            {{ alertHistory.length }} 条
          </span>
        </div>
        <div class="panel-actions">
          <button
            type="button"
            class="btn btn--sm"
            :disabled="observabilityStore.alertsLoading"
            @click="handleReloadAlerts"
          >
            {{ observabilityStore.alertsLoading ? '刷新中…' : '刷新告警' }}
          </button>
          <button
            type="button"
            class="btn btn--primary btn--sm"
            :disabled="observabilityStore.evaluateAlertsLoading"
            @click="handleEvaluateAlerts"
          >
            {{ observabilityStore.evaluateAlertsLoading ? '评估中…' : '手动触发评估' }}
          </button>
        </div>
      </header>

      <div v-if="alertEvaluationErrorText" class="inline-warning">
        {{ alertEvaluationErrorText }}
      </div>
      <div v-if="observabilityStore.lastAlertEvaluation" class="inline-success alert-eval">
        <div>
          最近一次评估：{{
            formatTimestamp(observabilityStore.lastAlertEvaluation.evaluatedAtMillis)
          }}
          · 变更 {{ observabilityStore.lastAlertEvaluation.changed.length }} 条 · 活动
          {{ observabilityStore.lastAlertEvaluation.active.length }} 条
        </div>
        <div
          v-if="observabilityStore.lastAlertEvaluation.changed.length > 0"
          class="chip-row alert-eval-chips"
        >
          <span
            v-for="alert in observabilityStore.lastAlertEvaluation.changed"
            :key="`${alert.alertId}-${alert.status}`"
            class="chip"
            :class="alert.status === 'FIRING' ? 'chip--danger' : 'chip--success'"
          >
            {{ alert.ruleName }} · {{ alertStatusLabel(alert.status) }}
          </span>
        </div>
      </div>

      <StatePanel
        :loading="observabilityStore.alertsLoading"
        :error="observabilityStore.alertsError"
        :empty="!observabilityStore.alerts"
        loading-text="正在加载告警信息…"
        empty-text="暂无告警数据"
        @retry="handleReloadAlerts"
      >
        <div class="alert-sections">
          <div class="sub-title">告警规则</div>
          <div v-if="alertRules.length > 0" class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>规则 name</th>
                  <th>指标 metric</th>
                  <th>阈值 threshold</th>
                  <th>连续越界 / 恢复样本</th>
                  <th>级别 severity</th>
                  <th>通知通道 channel</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="rule in alertRules" :key="rule.name">
                  <td class="mono">{{ rule.name }}</td>
                  <td>{{ metricLabel(rule.metric) }}</td>
                  <td class="mono">{{ formatMetricValue(rule.metric, rule.threshold) }}</td>
                  <td>{{ rule.breachSamples }} / {{ rule.healthySamples }}</td>
                  <td>
                    <StatusTag
                      :status="rule.severity"
                      :tone="severityTone(rule.severity)"
                      size="sm"
                    />
                  </td>
                  <td>
                    <span class="chip chip--mono">{{ rule.channel }}</span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="empty-hint">暂无告警规则</p>

          <div class="sub-title">活动告警（{{ activeAlerts.length }}）</div>
          <div v-if="activeAlerts.length > 0" class="alert-list">
            <div v-for="alert in activeAlerts" :key="alert.alertId" class="alert-card">
              <div class="alert-card-head">
                <StatusTag
                  :status="alert.status || 'FIRING'"
                  :label="alertStatusLabel(alert.status)"
                  :tone="alertStatusTone(alert.status)"
                  size="sm"
                />
                <span class="mono">{{ alert.ruleName }}</span>
                <span class="chip">{{ metricLabel(alert.metric) }}</span>
                <span class="alert-time mono">{{ formatTimestamp(alert.triggeredAtMillis) }}</span>
              </div>
              <p class="alert-message">{{ alert.message }}</p>
              <div class="chip-row">
                <span class="chip chip--mono">
                  阈值 {{ formatMetricValue(alert.metric, alert.threshold) }}
                </span>
                <span class="chip chip--danger">
                  观测值 {{ formatMetricValue(alert.metric, alert.observedValue) }}
                </span>
                <span v-if="alert.resource" class="chip chip--mono">
                  resource {{ alert.resource }}
                </span>
                <span class="chip chip--mono">alertId {{ alert.alertId }}</span>
                <span class="chip">通知 {{ alert.notifications.length }}</span>
              </div>
            </div>
          </div>
          <p v-else class="empty-hint">
            当前没有活动告警（可点击“手动触发评估”按当前指标生成告警）
          </p>

          <div class="sub-title">历史告警（{{ alertHistory.length }}）</div>
          <div v-if="alertHistory.length > 0" class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>规则</th>
                  <th>状态</th>
                  <th>触发时间</th>
                  <th>恢复时间</th>
                  <th>阈值 / 观测值</th>
                  <th>通知数</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="alert in alertHistory" :key="`${alert.alertId}-${alert.status}`">
                  <td class="mono">{{ alert.ruleName }}</td>
                  <td>
                    <StatusTag
                      :status="alert.status || 'FIRING'"
                      :label="alertStatusLabel(alert.status)"
                      :tone="alertStatusTone(alert.status)"
                      size="sm"
                    />
                  </td>
                  <td class="mono">{{ formatTimestamp(alert.triggeredAtMillis) }}</td>
                  <td class="mono">
                    {{ alert.resolvedAtMillis ? formatTimestamp(alert.resolvedAtMillis) : '—' }}
                  </td>
                  <td class="mono">
                    {{ formatMetricValue(alert.metric, alert.threshold) }} /
                    {{ formatMetricValue(alert.metric, alert.observedValue) }}
                  </td>
                  <td>{{ alert.notifications.length }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="empty-hint">暂无历史告警</p>

          <div class="sub-title">通知记录（{{ notificationRows.length }}）</div>
          <div v-if="notificationRows.length > 0" class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>发送时间</th>
                  <th>规则</th>
                  <th>状态</th>
                  <th>接收方 receiver</th>
                  <th>消息 message</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in notificationRows" :key="row.key">
                  <td class="mono">{{ formatTimestamp(row.sentAtMillis) }}</td>
                  <td class="mono">{{ row.ruleName }}</td>
                  <td>
                    <StatusTag
                      :status="row.status || 'FIRING'"
                      :label="alertStatusLabel(row.status)"
                      :tone="alertStatusTone(row.status)"
                      size="sm"
                    />
                  </td>
                  <td class="mono">{{ row.receiver }}</td>
                  <td>{{ row.message }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="empty-hint">暂无通知记录</p>
        </div>
      </StatePanel>
    </section>

    <!-- 关联日志与审计抽屉 -->
    <div v-if="drawerOpen" class="drawer-mask" @click.self="drawerOpen = false">
      <aside class="drawer-panel" role="dialog" aria-label="关联日志与审计">
        <header class="drawer-header">
          <div class="panel-title-row">
            <h3>关联日志与审计</h3>
            <span v-if="observabilityStore.selectedTraceId" class="chip chip--mono">
              {{ observabilityStore.selectedTraceId }}
            </span>
          </div>
          <button type="button" class="btn btn--sm" @click="drawerOpen = false">关闭</button>
        </header>
        <div class="drawer-body">
          <template v-if="selectedSpan">
            <div class="sub-title">选中 Span：{{ selectedSpan?.name }}</div>
            <KeyValueList :items="selectedSpanItems" :columns="1" />
          </template>

          <div class="sub-title">关联日志（{{ drawerLogs.length }}）</div>
          <div v-if="drawerLogs.length > 0" class="drawer-section">
            <div
              v-for="(log, index) in drawerLogs"
              :key="`${log.timestampMillis}-${index}`"
              class="drawer-item"
            >
              <div class="drawer-item-title">
                <StatusTag :status="log.level" :tone="levelTone(log.level)" size="sm" />
                <span class="chip">{{ log.component }}</span>
                <span class="mono">{{ formatTimestamp(log.timestampMillis) }}</span>
              </div>
              <div class="log-message">{{ log.message }}</div>
              <JsonViewer
                v-if="hasFields(log.fields)"
                :value="log.fields"
                :max-height="120"
                compact
              />
            </div>
          </div>
          <p v-else class="empty-hint">该 Trace 暂无关联日志</p>

          <div class="sub-title">关联审计（{{ drawerAudits.length }}）</div>
          <div v-if="drawerAudits.length > 0" class="drawer-section">
            <div v-for="audit in drawerAudits" :key="audit.auditId" class="drawer-item">
              <div class="drawer-item-title">
                <StatusTag
                  :status="audit.category"
                  :tone="auditCategoryTone(audit.category)"
                  size="sm"
                />
                <span class="mono">{{ formatTimestamp(audit.timestampMillis) }}</span>
                <span v-if="audit.userId" class="chip">用户 {{ audit.userId }}</span>
              </div>
              <div class="log-message">{{ audit.summary ?? '—' }}</div>
              <KeyValueList :items="auditDetailItems(audit)" :columns="1" />
              <JsonViewer :value="audit.detail" title="detail" :max-height="140" compact />
            </div>
          </div>
          <p v-else class="empty-hint">该 Trace 暂无关联审计</p>
        </div>
      </aside>
    </div>
  </section>
</template>

<style scoped>
.observability-panel {
  min-width: 0;
}

.inline-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.input--short {
  width: 92px;
}

.log-filter {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.log-scroll {
  max-height: 520px;
}

.log-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.log-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 8px 10px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #ffffff;
}

.log-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.log-time {
  margin-left: auto;
  color: var(--harness-text-muted);
  white-space: nowrap;
}

.log-message {
  font-size: 13px;
  color: var(--harness-text);
  white-space: pre-wrap;
  word-break: break-word;
}

.log-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.log-fields {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.log-fields summary {
  font-size: 12px;
  color: var(--harness-text-muted);
  cursor: pointer;
}

.link-btn {
  padding: 0;
  border: 0;
  background: none;
  color: var(--harness-primary);
  text-align: left;
  text-decoration: underline;
  word-break: break-all;
  cursor: pointer;
}

.link-btn:hover {
  color: #1d4ed8;
}

.span-scroll {
  max-height: 480px;
}

.span-tree {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.wf-row {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 8px 10px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #ffffff;
  cursor: pointer;
}

.wf-row:hover {
  border-color: #b8c2d3;
  background: #f8fafc;
}

.wf-row.is-active {
  border-color: var(--harness-primary);
  background: #eff6ff;
}

.wf-row.is-error {
  border-left: 3px solid #dc2626;
}

.wf-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.wf-name {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  flex: 1 1 160px;
  min-width: 0;
}

.wf-branch {
  color: var(--harness-text-muted);
  font-family: var(--harness-font-mono);
  font-size: 12px;
}

.wf-duration {
  margin-left: auto;
  color: var(--harness-text-muted);
  white-space: nowrap;
}

.wf-bar-track {
  position: relative;
  width: 100%;
  height: 12px;
  border-radius: 999px;
  background: #eef2f7;
  overflow: hidden;
}

.wf-bar {
  height: 100%;
  min-width: 2px;
  border-radius: 999px;
  background: var(--harness-primary);
}

.wf-bar.is-error {
  background: #dc2626;
}

.wf-times {
  color: var(--harness-text-muted);
  font-size: 11px;
}

.span-detail {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.trend-meta {
  margin-bottom: 4px;
}

.chart-stack {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.audit-ref {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 2px;
}

.audit-detail-row td {
  background: #f8fafc;
}

.audit-detail {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.alert-sections {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.alert-eval {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.alert-eval-chips {
  margin-top: 2px;
}

.alert-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.alert-card {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px 12px;
  border: 1px solid #fecaca;
  border-radius: 6px;
  background: #fef2f2;
}

.alert-card-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.alert-time {
  margin-left: auto;
  color: #991b1b;
  white-space: nowrap;
}

.alert-message {
  margin: 0;
  font-size: 13px;
  color: #7f1d1d;
  word-break: break-word;
}

.drawer-mask {
  position: fixed;
  inset: 0;
  z-index: 100;
  display: flex;
  justify-content: flex-end;
  background: rgba(15, 23, 42, 0.38);
}

.drawer-panel {
  display: flex;
  flex-direction: column;
  width: min(640px, 100vw);
  height: 100%;
  min-width: 0;
  background: var(--harness-surface);
  box-shadow: -8px 0 24px rgba(15, 23, 42, 0.18);
}

.drawer-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--harness-border);
}

.drawer-header h3 {
  margin: 0;
  font-size: 15px;
}

.drawer-body {
  display: flex;
  flex-direction: column;
  flex: 1 1 auto;
  gap: 10px;
  padding: 14px 16px;
  overflow-y: auto;
}

.drawer-section {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.drawer-item {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px 10px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #ffffff;
}

.drawer-item-title {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
</style>
