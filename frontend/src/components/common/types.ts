/**
 * 通用组件共享类型与辅助函数：状态色调映射、键值项、时间线条目、时间格式化与治理八环定义。
 * 所有辅助函数均不依赖浏览器专用 API，可在 jsdom 单元测试中直接使用。
 */

export type StatusTone = 'neutral' | 'info' | 'success' | 'warning' | 'danger'

const STATUS_TONE_MAP: Record<string, StatusTone> = {
  // success
  COMPLETED: 'success',
  COMPLETE: 'success',
  PASSED: 'success',
  PASS: 'success',
  ALLOW: 'success',
  ALLOWED: 'success',
  ACTIVE: 'success',
  APPROVED: 'success',
  SUCCESS: 'success',
  SUCCEEDED: 'success',
  ENABLED: 'success',
  ONLINE: 'success',
  OK: 'success',
  UP: 'success',
  HEALTHY: 'success',
  // info
  RUNNING: 'info',
  QUEUED: 'info',
  PROCESSING: 'info',
  DISPATCHED: 'info',
  ACCEPTED: 'info',
  STARTED: 'info',
  CREATED: 'info',
  IN_PROGRESS: 'info',
  // warning
  PENDING: 'warning',
  WAITING: 'warning',
  IDLE: 'warning',
  DEGRADED: 'warning',
  WARN: 'warning',
  WARNING: 'warning',
  CHECKING: 'warning',
  RETRYING: 'warning',
  PLAN_ONLY: 'warning',
  // danger
  SHORT_CIRCUITED: 'danger',
  DENIED: 'danger',
  DENY: 'danger',
  REJECTED: 'danger',
  FAILED: 'danger',
  FAILURE: 'danger',
  ERROR: 'danger',
  BLOCKED: 'danger',
  OFFLINE: 'danger',
  EXPIRED: 'danger',
  TIMEOUT: 'danger',
  TIMED_OUT: 'danger',
  FORBIDDEN: 'danger',
  REVOKED: 'danger',
  DISABLED: 'danger',
  ABORTED: 'danger',
  CANCELLED: 'danger',
  CANCELED: 'danger',
}

/** 将后端状态字面量映射为统一的语义色调，未知状态回退为 neutral。 */
export function resolveStatusTone(status: string | null | undefined): StatusTone {
  if (typeof status !== 'string') {
    return 'neutral'
  }
  const key = status.trim().toUpperCase().replace(/[\s-]+/g, '_')
  if (!key) {
    return 'neutral'
  }
  return STATUS_TONE_MAP[key] ?? 'neutral'
}

/** 键值列表中的单项。 */
export interface KeyValueItem {
  label: string
  value: unknown
  mono?: boolean
  hint?: string
}

/** 事件时间线条目：面板将领域事件（AgentEventDto 等）映射为此结构后交给 EventTimeline 展示。 */
export interface TimelineEntry {
  id?: string
  seq?: number
  type: string
  timestamp?: string | number | null
  title?: string
  description?: string
  status?: string
  payload?: unknown
  meta?: string
}

/**
 * 推断时间线条目的色调：优先使用 status，其次按 type 全量与最后一段词匹配。
 * 例如 status='FAILED' 或 type='run.failed' 均映射为 danger。
 */
export function resolveEntryTone(entry: Pick<TimelineEntry, 'type' | 'status'>): StatusTone {
  if (entry.status && entry.status.trim() !== '') {
    const byStatus = resolveStatusTone(entry.status)
    if (byStatus !== 'neutral') {
      return byStatus
    }
  }
  const type = typeof entry.type === 'string' ? entry.type.trim() : ''
  if (!type) {
    return 'neutral'
  }
  const direct = resolveStatusTone(type)
  if (direct !== 'neutral') {
    return direct
  }
  const lastSegment = type.split(/[.:/\s-]+/).filter(Boolean).pop()
  return lastSegment ? resolveStatusTone(lastSegment) : 'neutral'
}

/** 将任意值格式化为缩进 JSON 文本；字符串直接返回原文，避免展示转义引号。 */
export function formatJsonValue(value: unknown, indent = 2): string {
  if (value === undefined) {
    return 'undefined'
  }
  if (typeof value === 'string') {
    return value
  }
  try {
    const text = JSON.stringify(value, null, indent)
    return text === undefined ? String(value) : text
  } catch {
    return String(value)
  }
}

/** 将任意值格式化为单行展示文本（空值显示为破折号）。 */
export function formatInlineValue(value: unknown): string {
  if (value === null || value === undefined) {
    return '—'
  }
  if (typeof value === 'string') {
    return value.trim() === '' ? '—' : value
  }
  if (typeof value === 'number' || typeof value === 'boolean' || typeof value === 'bigint') {
    return String(value)
  }
  try {
    const text = JSON.stringify(value)
    return text === undefined ? String(value) : text
  } catch {
    return String(value)
  }
}

/** 将毫秒时间戳或时间字符串格式化为本地 `YYYY-MM-DD HH:mm:ss`，字符串原样保留。 */
export function formatTimestamp(value: string | number | null | undefined): string {
  if (value === null || value === undefined) {
    return ''
  }
  if (typeof value === 'number') {
    if (!Number.isFinite(value)) {
      return String(value)
    }
    const date = new Date(value)
    if (Number.isNaN(date.getTime())) {
      return String(value)
    }
    const pad = (part: number) => String(part).padStart(2, '0')
    return [
      `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`,
      `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`,
    ].join(' ')
  }
  return value.trim()
}

/** 治理判定八环定义（与后端 DecideKernel 的环常量顺序保持一致）。 */
export interface RingDefinition {
  ring: string
  index: number
  label: string
  description: string
}

export const GOVERNANCE_RINGS: ReadonlyArray<RingDefinition> = Object.freeze([
  { ring: '1:blacklist', index: 1, label: '黑名单', description: '黑名单校验' },
  {
    ring: '2:registration',
    index: 2,
    label: '注册与指纹',
    description: '注册与指纹校验；L3 高危工具仅计划输出，不进入可执行路径',
  },
  {
    ring: '3:role-risk',
    index: 3,
    label: '角色-风险',
    description: '角色-风险匹配（拒绝优先，默认拒绝）',
  },
  { ring: '4:tenant-ownership', index: 4, label: '租户归属', description: '租户归属校验' },
  {
    ring: '5:params-constraints',
    index: 5,
    label: '参数约束',
    description: '参数与上下文约束（必填/禁止/上限/冻结窗口/预算/工单）',
  },
  { ring: '6:quota', index: 6, label: '配额熔断', description: '配额熔断' },
  { ring: '7:taint-sink', index: 7, label: '污点-汇点', description: '污点-汇点组合越权' },
  { ring: '8:approval', index: 8, label: '人工审批', description: '人工在环审批' },
])

export type RingStepStatus = 'PASSED' | 'SHORT_CIRCUITED' | 'NOT_EXECUTED'

export const RING_STATUS_LABELS: Record<string, string> = {
  PASSED: '通过',
  SHORT_CIRCUITED: '短路',
  NOT_EXECUTED: '未执行',
}

export interface GovernanceRingStepLike {
  ring: string
  status: string
}

export interface NormalizedRingStep extends RingDefinition {
  status: RingStepStatus | string
}

/** 归一化环状态：兼容大小写与连字符写法，未知/空值回退为 NOT_EXECUTED。 */
export function normalizeRingStatus(status: string | null | undefined): RingStepStatus | string {
  const key = typeof status === 'string' ? status.trim().toUpperCase().replace(/[\s-]+/g, '_') : ''
  if (key === 'PASSED' || key === 'SHORT_CIRCUITED' || key === 'NOT_EXECUTED') {
    return key
  }
  return key || 'NOT_EXECUTED'
}

/** 将后端 ringTrace 归一化为规范八环顺序；缺失的环补为 NOT_EXECUTED，未知环追加在末尾。 */
export function normalizeRingTrace(
  steps: ReadonlyArray<GovernanceRingStepLike> | null | undefined,
): NormalizedRingStep[] {
  const statusByRing = new Map<string, string>()
  const unknownRings: string[] = []
  const knownRings = new Set(GOVERNANCE_RINGS.map((item) => item.ring))
  for (const step of steps ?? []) {
    if (!step || typeof step.ring !== 'string') {
      continue
    }
    const ring = step.ring.trim()
    if (!ring) {
      continue
    }
    statusByRing.set(ring, normalizeRingStatus(step.status))
    if (!knownRings.has(ring) && !unknownRings.includes(ring)) {
      unknownRings.push(ring)
    }
  }
  const normalized: NormalizedRingStep[] = GOVERNANCE_RINGS.map((definition) => ({
    ...definition,
    status: statusByRing.get(definition.ring) ?? 'NOT_EXECUTED',
  }))
  for (const ring of unknownRings) {
    normalized.push({
      ring,
      index: normalized.length + 1,
      label: '扩展环',
      description: ring,
      status: statusByRing.get(ring) ?? 'NOT_EXECUTED',
    })
  }
  return normalized
}

/** 返回环的展示标签，如 `2:registration（注册与指纹）`。 */
export function ringLabelOf(ring: string | null | undefined): string {
  if (!ring) {
    return ''
  }
  const normalized = ring.trim()
  const found = GOVERNANCE_RINGS.find((item) => item.ring === normalized)
  return found ? `${found.ring}（${found.label}）` : normalized
}

/** 返回环状态的展示文案（通过/短路/未执行）。 */
export function ringStatusLabel(status: string | null | undefined): string {
  if (!status) {
    return RING_STATUS_LABELS.NOT_EXECUTED
  }
  return RING_STATUS_LABELS[status] ?? status
}
