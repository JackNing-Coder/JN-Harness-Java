<script setup lang="ts">
/**
 * 会话调度面板：
 * - 展示区：会话列表与创建、当前会话/执行状态机高亮与流转历史、命令队列与租约、
 *   关联执行列表、命令记录与恢复事件时间线。
 * - 操作区：提交命令（展示 commandId/executionId/status）、心跳、模拟心跳丢失、恢复、
 *   强制结束（二次确认）与领域错误（如对 IDLE 执行强制结束返回 INVALID_STATE_TRANSITION）。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import EventTimeline from '../components/common/EventTimeline.vue'
import KeyValueList from '../components/common/KeyValueList.vue'
import StatePanel from '../components/common/StatePanel.vue'
import StatusTag from '../components/common/StatusTag.vue'
import { formatTimestamp, type KeyValueItem, type TimelineEntry } from '../components/common/types'
import type {
  SessionCommandSubmitRequest,
  SessionCreateRequest,
  SessionExecutionDto,
  SessionForceEndRequest,
  SessionHeartbeatRequest,
  SessionRecoveryEventDto,
} from '../api/types'
import { useSessionsStore } from '../stores/sessions'
import { useContextStore } from '../stores/context'

const sessionsStore = useSessionsStore()
const contextStore = useContextStore()

// ---------------------------------------------------------------------------
// 通用辅助
// ---------------------------------------------------------------------------

function nonEmpty(value: string): string | undefined {
  const trimmed = value.trim()
  return trimmed ? trimmed : undefined
}

function truncate(text: string, max = 96): string {
  if (text.length <= max) {
    return text
  }
  return `${text.slice(0, max)}…`
}

function timeText(value: string | number | null | undefined): string {
  const formatted = formatTimestamp(value)
  return formatted || '-'
}

function confirmAction(message: string): boolean {
  if (typeof window === 'undefined' || typeof window.confirm !== 'function') {
    return true
  }
  return window.confirm(message)
}

// ---------------------------------------------------------------------------
// 状态机定义
// ---------------------------------------------------------------------------

interface StateFlowNode {
  key: string
  label: string
  arrow?: string
}

const SESSION_STATE_NODES: ReadonlyArray<StateFlowNode> = [
  { key: 'NOT_EXISTS', label: '未创建（初始态）', arrow: '→' },
  { key: 'ACTIVE', label: '活跃（可接受命令）', arrow: '→' },
  { key: 'COMPLETED', label: '已完成（终态）', arrow: '/' },
  { key: 'CLOSED', label: '已关闭（终态）', arrow: '/' },
  { key: 'EXPIRED', label: '已过期（终态）' },
]

const EXECUTION_STATE_NODES: ReadonlyArray<StateFlowNode> = [
  { key: 'DISPATCHING', label: '派发中', arrow: '→' },
  { key: 'RUNNING', label: '运行中', arrow: '→' },
  { key: 'IDLE', label: '空闲（可重试）' },
]

// ---------------------------------------------------------------------------
// 列表、详情与选中执行
// ---------------------------------------------------------------------------

const createForm = reactive({
  sessionId: '',
  agentId: '',
  userId: '',
})
const createFormError = ref('')
const selectedExecutionId = ref('')

const detail = computed(() => sessionsStore.detail)
const activeSessionId = computed(
  () => sessionsStore.detail?.sessionId ?? sessionsStore.selectedSessionId ?? '',
)
const selectedExecution = computed<SessionExecutionDto | null>(() => {
  const executions = sessionsStore.detail?.executions ?? []
  return executions.find((item) => item.executionId === selectedExecutionId.value) ?? null
})

async function loadSessions(): Promise<void> {
  const result = await sessionsStore.loadSessions()
  if (!result) {
    return
  }
  const current = sessionsStore.selectedSessionId
  const stillExists =
    current !== null && sessionsStore.sessions.some((item) => item.sessionId === current)
  const nextId = stillExists ? current : (sessionsStore.sessions[0]?.sessionId ?? null)
  if (!nextId) {
    sessionsStore.selectSession(null)
    selectedExecutionId.value = ''
    return
  }
  if (nextId !== current) {
    sessionsStore.selectSession(nextId)
    selectedExecutionId.value = ''
  }
  await sessionsStore.loadSessionDetail(nextId)
}

async function refreshAll(): Promise<void> {
  await loadSessions()
}

async function reloadDetail(): Promise<void> {
  if (activeSessionId.value) {
    await sessionsStore.loadSessionDetail(activeSessionId.value)
  }
}

async function handleSelectSession(sessionId: string): Promise<void> {
  selectedExecutionId.value = ''
  sessionsStore.selectSession(sessionId)
  await sessionsStore.loadSessionDetail(sessionId)
}

function selectExecution(executionId: string): void {
  selectedExecutionId.value = executionId
}

async function handleCreateSession(): Promise<void> {
  createFormError.value = ''
  const request: SessionCreateRequest = {}
  const sessionId = nonEmpty(createForm.sessionId)
  const agentId = nonEmpty(createForm.agentId)
  const userId = nonEmpty(createForm.userId)
  if (sessionId) {
    request.sessionId = sessionId
  }
  if (agentId) {
    request.agentId = agentId
  }
  if (userId) {
    request.userId = userId
  }
  const result = await sessionsStore.createSession(request)
  if (result) {
    selectedExecutionId.value = ''
    createForm.sessionId = ''
    createForm.agentId = ''
    createForm.userId = ''
  }
}

watch(
  () => sessionsStore.detail,
  (value) => {
    if (!value) {
      selectedExecutionId.value = ''
      return
    }
    const running = value.executions.find((item) => item.status === 'RUNNING')
    const latest = value.executions[value.executions.length - 1]
    selectedExecutionId.value = running?.executionId ?? latest?.executionId ?? ''
  },
)

const detailMetaItems = computed<KeyValueItem[]>(() => {
  const current = detail.value
  if (!current) {
    return []
  }
  return [
    { label: 'sessionId', value: current.sessionId, mono: true },
    { label: '租户 tenantId', value: current.tenantId, mono: true },
    { label: '用户 userId', value: current.userId ?? '-' },
    { label: '状态 status', value: current.status },
    { label: '租约 leaseOwner', value: current.leaseOwner ?? '无' },
    { label: '创建时间 createdAt', value: timeText(current.createdAt) },
    { label: '最近活跃 lastActiveAt', value: timeText(current.lastActiveAt) },
    { label: '更新时间 updatedAt', value: timeText(current.updatedAt) },
  ]
})

const historyEntries = computed<TimelineEntry[]>(() => {
  const entries = detail.value?.history ?? []
  return entries.map((entry) => ({
    type: entry.kind,
    status: entry.to ?? undefined,
    timestamp: entry.at,
    title: `${entry.from ?? '—'} → ${entry.to ?? '—'}`,
    description: entry.reason ?? undefined,
    meta:
      [
        entry.executionId ? `executionId: ${entry.executionId}` : '',
        entry.commandId ? `commandId: ${entry.commandId}` : '',
        entry.trigger ? `trigger: ${entry.trigger}` : '',
      ]
        .filter(Boolean)
        .join(' · ') || undefined,
    payload: entry,
  }))
})

function recoveryEventToEntry(event: SessionRecoveryEventDto): TimelineEntry {
  return {
    type: event.type,
    status: event.currentStatus ?? undefined,
    timestamp: event.timestamp,
    title: `${event.previousStatus ?? '—'} → ${event.currentStatus ?? '—'}`,
    description: event.reason ?? undefined,
    meta:
      [
        event.executionId ? `executionId: ${event.executionId}` : '',
        event.requeuedCommandIds.length > 0
          ? `requeued: ${event.requeuedCommandIds.join(', ')}`
          : '',
      ]
        .filter(Boolean)
        .join(' · ') || undefined,
    payload: event,
  }
}

const recoveryEntries = computed<TimelineEntry[]>(() =>
  (detail.value?.recoveryEvents ?? []).map(recoveryEventToEntry),
)

// ---------------------------------------------------------------------------
// 操作区表单与结果
// ---------------------------------------------------------------------------

const commandForm = reactive({
  input: '',
  commandId: '',
  agentId: '',
})
const commandFormError = ref('')

const heartbeatForm = reactive({
  executionId: '',
})
const forceEndForm = reactive({
  executionId: '',
  targetSessionStatus: '',
  reason: '',
})

function useSelectedExecutionForHeartbeat(): void {
  if (selectedExecutionId.value) {
    heartbeatForm.executionId = selectedExecutionId.value
  }
}

function useSelectedExecutionForForceEnd(): void {
  if (selectedExecutionId.value) {
    forceEndForm.executionId = selectedExecutionId.value
  }
}

async function handleSubmitCommand(): Promise<void> {
  commandFormError.value = ''
  const input = commandForm.input.trim()
  if (!input) {
    commandFormError.value = '请填写命令输入 input'
    return
  }
  if (!activeSessionId.value) {
    commandFormError.value = '请先创建或选择一个会话'
    return
  }
  const request: SessionCommandSubmitRequest = { input }
  const commandId = nonEmpty(commandForm.commandId)
  const agentId = nonEmpty(commandForm.agentId)
  if (commandId) {
    request.commandId = commandId
  }
  if (agentId) {
    request.agentId = agentId
  }
  const result = await sessionsStore.submitCommand(activeSessionId.value, request)
  if (result) {
    commandForm.input = ''
    commandForm.commandId = ''
  }
}

async function handleHeartbeat(): Promise<void> {
  if (!activeSessionId.value) {
    return
  }
  const executionId = nonEmpty(heartbeatForm.executionId)
  const request: SessionHeartbeatRequest | undefined = executionId ? { executionId } : undefined
  await sessionsStore.sendHeartbeat(activeSessionId.value, request)
}

async function handleHeartbeatLoss(): Promise<void> {
  if (!activeSessionId.value) {
    return
  }
  await sessionsStore.simulateHeartbeatLoss(activeSessionId.value)
}

async function handleRecover(): Promise<void> {
  if (!activeSessionId.value) {
    return
  }
  await sessionsStore.recover(activeSessionId.value)
}

async function handleForceEnd(): Promise<void> {
  if (!activeSessionId.value) {
    return
  }
  const sessionId = activeSessionId.value
  const request: SessionForceEndRequest = {}
  const executionId = nonEmpty(forceEndForm.executionId)
  const targetSessionStatus = nonEmpty(forceEndForm.targetSessionStatus)
  const reason = nonEmpty(forceEndForm.reason)
  if (executionId) {
    request.executionId = executionId
  }
  if (targetSessionStatus) {
    request.targetSessionStatus = targetSessionStatus
  }
  if (reason) {
    request.reason = reason
  }
  const message = executionId
    ? `确认强制结束会话 ${sessionId} 的执行 ${executionId}？该执行会被迁移为 IDLE 并写入流转日志。`
    : targetSessionStatus
      ? `确认强制结束会话 ${sessionId} 并迁移为 ${targetSessionStatus}？终态会话不再接受新命令。`
      : `确认强制结束会话 ${sessionId}（默认迁移为 CLOSED）？此操作不可撤销。`
  if (!confirmAction(message)) {
    return
  }
  const result = await sessionsStore.forceEnd(sessionId, request)
  if (result) {
    forceEndForm.executionId = ''
    forceEndForm.targetSessionStatus = ''
    forceEndForm.reason = ''
  }
}

const lastHeartbeatLossItems = computed<KeyValueItem[]>(() => {
  const loss = sessionsStore.lastHeartbeatLoss
  if (!loss) {
    return []
  }
  const event = loss.recoveryEvent
  return [
    { label: 'sessionId', value: loss.sessionId, mono: true },
    { label: 'executionId', value: loss.executionId ?? '-', mono: true },
    {
      label: '执行状态迁移',
      value: `${loss.previousStatus ?? '—'} → ${loss.currentStatus ?? '—'}`,
    },
    { label: '是否合成演示执行 synthesized', value: loss.synthesized ? '是' : '否' },
    { label: '恢复事件类型', value: event?.type ?? '-', mono: true },
    { label: '恢复事件原因', value: event?.reason ?? '-' },
    { label: '恢复事件时间', value: timeText(event?.timestamp) },
    {
      label: 'requeuedCommandIds',
      value:
        event && event.requeuedCommandIds.length > 0
          ? event.requeuedCommandIds.join(', ')
          : '无',
      mono: true,
    },
  ]
})

const lastRecoverEntries = computed<TimelineEntry[]>(() =>
  (sessionsStore.lastRecover?.events ?? []).map(recoveryEventToEntry),
)

const lastForceEndItems = computed<KeyValueItem[]>(() => {
  const result = sessionsStore.lastForceEnd
  if (!result) {
    return []
  }
  const items: KeyValueItem[] = [
    { label: 'sessionId', value: result.sessionId, mono: true },
    { label: '会话状态 sessionStatus', value: result.sessionStatus },
    { label: '原因 reason', value: result.reason ?? '-' },
  ]
  if (result.execution) {
    items.push(
      { label: '执行 executionId', value: result.execution.executionId, mono: true },
      { label: '执行状态', value: result.execution.status },
      { label: '尝试次数 attempts', value: String(result.execution.attempts) },
      { label: '最近心跳', value: timeText(result.execution.lastHeartbeatAt) },
    )
  } else {
    items.push({ label: '执行 execution', value: '未涉及执行（会话终态迁移）' })
  }
  return items
})

// ---------------------------------------------------------------------------
// 初始化与刷新
// ---------------------------------------------------------------------------

onMounted(() => {
  void loadSessions()
})

watch(
  () => contextStore.version,
  () => {
    sessionsStore.clearActionResults()
    createFormError.value = ''
    commandFormError.value = ''
    selectedExecutionId.value = ''
    void loadSessions()
  },
)
</script>

<template>
  <section class="console-panel session-panel">
    <header class="view-header">
      <div>
        <h2>会话调度</h2>
        <p>
          浏览会话列表与创建演示会话，查看会话/执行状态机、流转历史、命令队列与租约、关联执行与恢复事件；
          支持提交命令、心跳、模拟心跳丢失、恢复与强制结束（二次确认）。
        </p>
      </div>
      <div class="view-actions">
        <button type="button" class="btn" :disabled="sessionsStore.loading" @click="refreshAll">
          {{ sessionsStore.loading ? '刷新中…' : '刷新会话' }}
        </button>
      </div>
    </header>

    <!-- 会话列表与创建 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>会话列表与创建</h3>
          <span class="panel-hint">共 {{ sessionsStore.sessions.length }} 个会话（当前租户）</span>
        </div>
        <button
          type="button"
          class="btn btn--sm"
          :disabled="sessionsStore.listLoading"
          @click="loadSessions"
        >
          刷新列表
        </button>
      </header>

      <div class="panel-grid panel-grid--even">
        <div class="panel-column">
          <div class="sub-title">创建演示会话</div>
          <form class="forms-line" @submit.prevent="handleCreateSession">
            <div class="field-grid">
              <label class="field">
                <span class="field-label">sessionId（可选，留空自动生成）</span>
                <input
                  v-model="createForm.sessionId"
                  class="input"
                  spellcheck="false"
                  placeholder="例如 sess-demo-001"
                />
              </label>
              <label class="field">
                <span class="field-label">agentId（可选，默认 report-gen）</span>
                <input
                  v-model="createForm.agentId"
                  class="input"
                  spellcheck="false"
                  placeholder="report-gen"
                />
              </label>
              <label class="field">
                <span class="field-label">userId（可选，默认当前用户）</span>
                <input
                  v-model="createForm.userId"
                  class="input"
                  spellcheck="false"
                  :placeholder="contextStore.userId"
                />
              </label>
            </div>
            <div class="form-actions">
              <button type="submit" class="btn btn--primary" :disabled="sessionsStore.createLoading">
                {{ sessionsStore.createLoading ? '创建中…' : '创建会话' }}
              </button>
            </div>
          </form>
          <div v-if="createFormError" class="inline-warning">{{ createFormError }}</div>
          <StatePanel
            v-if="sessionsStore.createError"
            compact
            :error="sessionsStore.createError"
            error-title="创建会话失败"
            :show-retry="false"
          />
          <p class="empty-hint">
            创建后自动选中该会话并加载详情；默认使用当前租户 {{ contextStore.tenantId }}。
          </p>
        </div>

        <div class="panel-column">
          <div class="sub-title">会话列表</div>
          <StatePanel
            :loading="sessionsStore.listLoading"
            :error="sessionsStore.listError"
            :empty="sessionsStore.sessions.length === 0"
            loading-text="正在加载会话列表…"
            empty-text="当前租户暂无会话，可先创建演示会话"
            @retry="loadSessions"
          >
            <div class="list-stack">
              <button
                v-for="session in sessionsStore.sessions"
                :key="session.sessionId"
                type="button"
                class="list-item"
                :class="{ 'is-active': sessionsStore.selectedSessionId === session.sessionId }"
                @click="handleSelectSession(session.sessionId)"
              >
                <span class="list-item-head">
                  <span class="chip chip--mono">{{ session.sessionId }}</span>
                  <StatusTag :status="session.status" :label="session.status" size="sm" />
                  <span class="chip">队列 {{ session.queuedCommandCount }}</span>
                  <span class="chip">执行 {{ session.executionCount }}</span>
                </span>
                <span class="list-item-sub">
                  <template v-if="session.runningExecutionId">
                    运行中执行 {{ session.runningExecutionId }} ·
                  </template>
                  <template v-if="session.userId">用户 {{ session.userId }} · </template>
                  最近活跃 {{ timeText(session.lastActiveAt ?? session.updatedAt) }}
                </span>
              </button>
            </div>
          </StatePanel>
        </div>
      </div>
    </section>

    <!-- 当前状态机与时间线 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>当前状态机与时间线</h3>
          <span class="panel-hint">
            高亮当前会话状态与选中执行状态；展示流转历史与恢复事件时间线
          </span>
        </div>
        <button
          type="button"
          class="btn btn--sm"
          :disabled="sessionsStore.detailLoading || !activeSessionId"
          @click="reloadDetail"
        >
          刷新详情
        </button>
      </header>

      <StatePanel
        :loading="sessionsStore.detailLoading"
        :error="sessionsStore.detailError"
        :empty="!detail"
        loading-text="正在加载会话详情…"
        empty-text="请在上方选择或创建一个会话查看状态机与详情"
        @retry="reloadDetail"
      >
        <template v-if="detail">
          <KeyValueList :items="detailMetaItems" :columns="2" />

          <div class="sub-title">会话状态机（当前：{{ detail.status }}）</div>
          <div class="state-flow" role="list" aria-label="会话状态机">
            <template v-for="(node, index) in SESSION_STATE_NODES" :key="node.key">
              <div
                class="state-node"
                :class="{ 'is-current': detail.status === node.key }"
                role="listitem"
              >
                <span class="state-node-key">{{ node.key }}</span>
                <span class="state-node-label">{{ node.label }}</span>
              </div>
              <span
                v-if="index < SESSION_STATE_NODES.length - 1"
                class="flow-arrow"
                aria-hidden="true"
              >
                {{ node.arrow }}
              </span>
            </template>
          </div>

          <div class="sub-title">
            执行状态机（选中执行：{{ selectedExecution ? selectedExecution.status : '未选择' }}）
          </div>
          <div class="state-flow" role="list" aria-label="执行状态机">
            <template v-for="(node, index) in EXECUTION_STATE_NODES" :key="node.key">
              <div
                class="state-node"
                :class="{ 'is-current': selectedExecution?.status === node.key }"
                role="listitem"
              >
                <span class="state-node-key">{{ node.key }}</span>
                <span class="state-node-label">{{ node.label }}</span>
              </div>
              <span
                v-if="index < EXECUTION_STATE_NODES.length - 1"
                class="flow-arrow"
                aria-hidden="true"
              >
                {{ node.arrow }}
              </span>
            </template>
          </div>
          <p class="panel-hint">
            会话：NOT_EXISTS → ACTIVE → COMPLETED / CLOSED / EXPIRED；执行：DISPATCHING → RUNNING /
            IDLE，RUNNING → IDLE，IDLE → DISPATCHING（重入队重试）。可在下方执行列表点击行切换选中的执行。
          </p>

          <div class="panel-grid panel-grid--even">
            <div class="panel-column">
              <EventTimeline
                :entries="historyEntries"
                title="流转历史"
                empty-text="暂无流转历史记录"
                :max-height="360"
              />
            </div>
            <div class="panel-column">
              <EventTimeline
                :entries="recoveryEntries"
                title="恢复事件时间线"
                empty-text="暂无恢复事件（可模拟心跳丢失或发起恢复）"
                :max-height="360"
              />
            </div>
          </div>
        </template>
      </StatePanel>
    </section>

    <!-- 队列、租约与关联执行 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>队列、租约与关联执行</h3>
          <span class="panel-hint">
            合并当前队列快照、租约占用者、执行列表与命令日志（仅选中会话）
          </span>
        </div>
      </header>

      <StatePanel :empty="!detail" empty-text="请先在上方选择一个会话">
        <template v-if="detail">
          <div class="chip-row">
            <span class="chip" :class="{ 'chip--warning': !!detail.leaseOwner }">
              租约占用者：{{ detail.leaseOwner ?? '无' }}
            </span>
            <span class="chip">队列条目 {{ detail.queue.length }}</span>
            <span class="chip">关联执行 {{ detail.executions.length }}</span>
            <span class="chip">命令记录 {{ detail.commands.length }}</span>
          </div>

          <div class="sub-title">命令队列 SessionCommandQueue</div>
          <div v-if="detail.queue.length > 0" class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>seq</th>
                  <th>commandId</th>
                  <th>traceId</th>
                  <th>agentId</th>
                  <th>输入 input</th>
                  <th>attempts</th>
                  <th>入队时间</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="item in detail.queue" :key="`${item.seq}-${item.commandId}`">
                  <td>{{ item.seq }}</td>
                  <td class="mono">{{ item.commandId }}</td>
                  <td class="mono">{{ item.traceId ?? '-' }}</td>
                  <td>{{ item.agentId ?? '-' }}</td>
                  <td>{{ item.input ? truncate(item.input, 80) : '-' }}</td>
                  <td>{{ item.attempts }}</td>
                  <td>{{ timeText(item.enqueuedAt) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="empty-hint">
            当前队列为空（命令执行较快时队列瞬时清空，可查看下方命令记录确认完成状态）
          </p>

          <div class="sub-title">关联执行列表</div>
          <div v-if="detail.executions.length > 0" class="table-wrap">
            <table class="data-table execution-table">
              <thead>
                <tr>
                  <th>选中</th>
                  <th>executionId</th>
                  <th>status</th>
                  <th>agentId</th>
                  <th>attempts</th>
                  <th>createdAt</th>
                  <th>lastHeartbeatAt</th>
                  <th>finishedAt</th>
                  <th>traceId</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="execution in detail.executions"
                  :key="execution.executionId"
                  :class="{ 'is-selected-row': selectedExecutionId === execution.executionId }"
                  @click="selectExecution(execution.executionId)"
                >
                  <td>
                    <button
                      type="button"
                      class="btn btn--sm"
                      @click.stop="selectExecution(execution.executionId)"
                    >
                      {{ selectedExecutionId === execution.executionId ? '已选中' : '选择' }}
                    </button>
                  </td>
                  <td class="mono">{{ execution.executionId }}</td>
                  <td>
                    <StatusTag :status="execution.status" :label="execution.status" size="sm" />
                  </td>
                  <td>{{ execution.agentId ?? '-' }}</td>
                  <td>{{ execution.attempts }}</td>
                  <td>{{ timeText(execution.createdAt) }}</td>
                  <td>{{ timeText(execution.lastHeartbeatAt) }}</td>
                  <td>{{ timeText(execution.finishedAt) }}</td>
                  <td class="mono">{{ execution.traceId ?? '-' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="empty-hint">该会话暂无关联执行记录</p>

          <div class="sub-title">命令记录（控制台日志合并）</div>
          <div v-if="detail.commands.length > 0" class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>commandId</th>
                  <th>executionId</th>
                  <th>status</th>
                  <th>agentId</th>
                  <th>input</th>
                  <th>conclusion</th>
                  <th>errorCode / errorMessage</th>
                  <th>attempts</th>
                  <th>submittedAt</th>
                  <th>finishedAt</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="record in detail.commands" :key="record.commandId">
                  <td class="mono">{{ record.commandId }}</td>
                  <td class="mono">{{ record.executionId ?? '-' }}</td>
                  <td>
                    <StatusTag :status="record.status" :label="record.status" size="sm" />
                  </td>
                  <td>{{ record.agentId ?? '-' }}</td>
                  <td>{{ record.input ? truncate(record.input, 60) : '-' }}</td>
                  <td>{{ record.conclusion ? truncate(record.conclusion, 80) : '-' }}</td>
                  <td>
                    <template v-if="record.errorCode || record.errorMessage">
                      <span v-if="record.errorCode" class="chip chip--danger">
                        {{ record.errorCode }}
                      </span>
                      <span>{{ record.errorMessage ?? '' }}</span>
                    </template>
                    <template v-else>-</template>
                  </td>
                  <td>{{ record.attempts }}</td>
                  <td>{{ timeText(record.submittedAt) }}</td>
                  <td>{{ timeText(record.finishedAt) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="empty-hint">该会话暂无命令提交记录</p>
        </template>
      </StatePanel>
    </section>

    <!-- 操作区 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>会话操作</h3>
          <span class="panel-hint">
            目标会话：{{ activeSessionId || '未选择（请先创建或选择会话）' }}；破坏性操作执行前二次确认
          </span>
        </div>
      </header>

      <div class="panel-grid panel-grid--even">
        <div class="panel-column">
          <div class="sub-title">提交命令</div>
          <form class="forms-line" @submit.prevent="handleSubmitCommand">
            <label class="field">
              <span class="field-label">输入 input</span>
              <textarea
                v-model="commandForm.input"
                class="textarea"
                rows="3"
                placeholder="例如：生成季度经营报告"
              ></textarea>
            </label>
            <div class="field-grid">
              <label class="field">
                <span class="field-label">commandId（可选，留空自动生成）</span>
                <input
                  v-model="commandForm.commandId"
                  class="input"
                  spellcheck="false"
                  placeholder="留空生成 cmd- 前缀标识"
                />
              </label>
              <label class="field">
                <span class="field-label">agentId（可选，默认 report-gen）</span>
                <input
                  v-model="commandForm.agentId"
                  class="input"
                  spellcheck="false"
                  placeholder="report-gen"
                />
              </label>
            </div>
            <div class="form-actions">
              <button
                type="submit"
                class="btn btn--primary"
                :disabled="sessionsStore.commandLoading || !activeSessionId"
              >
                {{ sessionsStore.commandLoading ? '提交中…' : '提交命令' }}
              </button>
            </div>
          </form>
          <div v-if="commandFormError" class="inline-warning">{{ commandFormError }}</div>
          <StatePanel
            v-if="sessionsStore.commandError"
            compact
            :error="sessionsStore.commandError"
            error-title="提交命令失败"
            :show-retry="false"
          />
          <template v-if="sessionsStore.lastCommand">
            <div class="sub-title">最近一次命令提交结果</div>
            <div class="chip-row">
              <span class="chip chip--mono">
                commandId {{ sessionsStore.lastCommand.commandId }}
              </span>
              <span class="chip chip--mono">
                executionId {{ sessionsStore.lastCommand.executionId ?? '-' }}
              </span>
              <StatusTag
                :status="sessionsStore.lastCommand.status"
                :label="sessionsStore.lastCommand.status"
                size="sm"
              />
              <span v-if="sessionsStore.lastCommand.traceId" class="chip chip--mono">
                traceId {{ sessionsStore.lastCommand.traceId }}
              </span>
            </div>
          </template>

          <hr class="divider" />
          <div class="sub-title">心跳与恢复</div>

          <form class="forms-line" @submit.prevent="handleHeartbeat">
            <label class="field">
              <span class="field-label">
                心跳 executionId（可选，留空自动定位 RUNNING 执行）
              </span>
              <div class="input-with-action">
                <input
                  v-model="heartbeatForm.executionId"
                  class="input"
                  spellcheck="false"
                  placeholder="留空自动查找 RUNNING 执行"
                />
                <button
                  type="button"
                  class="btn btn--sm"
                  :disabled="!selectedExecutionId"
                  @click="useSelectedExecutionForHeartbeat"
                >
                  使用选中执行
                </button>
              </div>
            </label>
            <div class="form-actions">
              <button
                type="submit"
                class="btn"
                :disabled="sessionsStore.heartbeatLoading || !activeSessionId"
              >
                {{ sessionsStore.heartbeatLoading ? '心跳中…' : '发送心跳' }}
              </button>
            </div>
          </form>
          <StatePanel
            v-if="sessionsStore.heartbeatError"
            compact
            :error="sessionsStore.heartbeatError"
            error-title="心跳上报失败"
            :show-retry="false"
          />
          <template v-if="sessionsStore.lastHeartbeat">
            <div class="chip-row">
              <span class="chip chip--mono">
                executionId {{ sessionsStore.lastHeartbeat.executionId }}
              </span>
              <StatusTag
                :status="sessionsStore.lastHeartbeat.status"
                :label="sessionsStore.lastHeartbeat.status"
                size="sm"
              />
              <span class="chip">
                最近心跳 {{ timeText(sessionsStore.lastHeartbeat.lastHeartbeatAt) }}
              </span>
              <span class="chip">attempts {{ sessionsStore.lastHeartbeat.attempts }}</span>
            </div>
          </template>

          <div class="action-row">
            <div>
              <strong>模拟心跳丢失</strong>
              <p class="field-hint">
                回拨 RUNNING 执行心跳并触发超时检测（无 RUNNING 执行时合成一条演示执行），产生
                HEARTBEAT_LOST_FORCE_END 恢复事件。
              </p>
            </div>
            <button
              type="button"
              class="btn"
              :disabled="sessionsStore.heartbeatLossLoading || !activeSessionId"
              @click="handleHeartbeatLoss"
            >
              {{ sessionsStore.heartbeatLossLoading ? '模拟中…' : '模拟心跳丢失' }}
            </button>
          </div>
          <StatePanel
            v-if="sessionsStore.heartbeatLossError"
            compact
            :error="sessionsStore.heartbeatLossError"
            error-title="模拟心跳丢失失败"
            :show-retry="false"
          />
          <template v-if="sessionsStore.lastHeartbeatLoss">
            <div class="sub-title">最近一次心跳丢失结果</div>
            <KeyValueList :items="lastHeartbeatLossItems" :columns="2" />
          </template>

          <div class="action-row">
            <div>
              <strong>恢复流程</strong>
              <p class="field-hint">
                调用调度器恢复：重调度残留命令并演示空闲会话过期迁移，返回该会话的恢复事件。
              </p>
            </div>
            <button
              type="button"
              class="btn"
              :disabled="sessionsStore.recoverLoading || !activeSessionId"
              @click="handleRecover"
            >
              {{ sessionsStore.recoverLoading ? '恢复中…' : '发起恢复' }}
            </button>
          </div>
          <StatePanel
            v-if="sessionsStore.recoverError"
            compact
            :error="sessionsStore.recoverError"
            error-title="恢复流程失败"
            :show-retry="false"
          />
          <template v-if="sessionsStore.lastRecover">
            <div class="sub-title">最近一次恢复结果</div>
            <div class="chip-row">
              <span class="chip chip--mono">session {{ sessionsStore.lastRecover.sessionId }}</span>
              <StatusTag
                :status="sessionsStore.lastRecover.sessionStatus"
                :label="sessionsStore.lastRecover.sessionStatus"
                size="sm"
              />
              <span class="chip">恢复事件 {{ sessionsStore.lastRecover.eventCount }}</span>
            </div>
            <EventTimeline
              :entries="lastRecoverEntries"
              dense
              :max-height="220"
              empty-text="本次恢复未产生恢复事件"
            />
          </template>
        </div>

        <div class="panel-column">
          <div class="sub-title">强制结束（二次确认）</div>
          <form class="forms-line" @submit.prevent="handleForceEnd">
            <label class="field">
              <span class="field-label">
                执行 executionId（可选；填写则强制结束该执行）
              </span>
              <div class="input-with-action">
                <input
                  v-model="forceEndForm.executionId"
                  class="input"
                  spellcheck="false"
                  placeholder="选中 IDLE 执行将演示 INVALID_STATE_TRANSITION"
                />
                <button
                  type="button"
                  class="btn btn--sm"
                  :disabled="!selectedExecutionId"
                  @click="useSelectedExecutionForForceEnd"
                >
                  使用选中执行
                </button>
              </div>
            </label>
            <label class="field">
              <span class="field-label">
                目标会话状态 targetSessionStatus（可选，执行 ID 留空时生效）
              </span>
              <select v-model="forceEndForm.targetSessionStatus" class="input">
                <option value="">不指定（默认 CLOSED）</option>
                <option value="CLOSED">CLOSED</option>
                <option value="COMPLETED">COMPLETED</option>
                <option value="EXPIRED">EXPIRED</option>
              </select>
            </label>
            <label class="field">
              <span class="field-label">原因 reason（可选）</span>
              <input
                v-model="forceEndForm.reason"
                class="input"
                spellcheck="false"
                placeholder="控制台强制结束"
              />
            </label>
            <div class="form-actions">
              <button
                type="submit"
                class="btn btn--danger"
                :disabled="sessionsStore.forceEndLoading || !activeSessionId"
              >
                {{ sessionsStore.forceEndLoading ? '结束中…' : '强制结束' }}
              </button>
            </div>
          </form>
          <p class="field-hint">
            强制结束执行仅对 RUNNING/DISPATCHING 执行有效；对 IDLE 执行强制结束会返回
            INVALID_STATE_TRANSITION 领域错误（展示在下方错误面板）。
          </p>
          <StatePanel
            v-if="sessionsStore.forceEndError"
            compact
            :error="sessionsStore.forceEndError"
            error-title="强制结束失败"
            :show-retry="false"
          />
          <template v-if="sessionsStore.lastForceEnd">
            <div class="sub-title">最近一次强制结束结果</div>
            <KeyValueList :items="lastForceEndItems" :columns="1" />
          </template>
        </div>
      </div>
    </section>
  </section>
</template>

<style scoped>
.session-panel {
  min-width: 0;
}

.forms-line {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.state-flow {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.state-node {
  display: inline-flex;
  flex-direction: column;
  gap: 2px;
  padding: 6px 10px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #ffffff;
  color: var(--harness-text-muted);
}

.state-node-key {
  font-family: var(--harness-font-mono);
  font-size: 12px;
  font-weight: 600;
  color: var(--harness-text);
}

.state-node-label {
  font-size: 11px;
}

.state-node.is-current {
  border-color: var(--harness-primary);
  background: #eff6ff;
  box-shadow: 0 0 0 2px rgba(37, 99, 235, 0.15);
}

.state-node.is-current .state-node-key {
  color: #1d4ed8;
}

.flow-arrow {
  color: var(--harness-text-muted);
  font-family: var(--harness-font-mono);
  font-size: 12px;
}

.input-with-action {
  display: flex;
  align-items: center;
  gap: 8px;
}

.action-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  padding: 10px 0;
}

.action-row strong {
  display: block;
  font-size: 13px;
  color: var(--harness-text);
}

.action-row p {
  margin: 4px 0 0;
}

.execution-table tbody tr {
  cursor: pointer;
}

.execution-table tbody tr.is-selected-row {
  background: #eff6ff;
}
</style>
