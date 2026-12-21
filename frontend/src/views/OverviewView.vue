<script setup lang="ts">
/**
 * 概览页：展示运行画像（profile/演示租户/能力域）、八大能力域计数与快捷入口，
 * 提供"初始化演示数据"、预置场景卡片触发，并展示操作状态、摘要、关键实体标识、
 * 跳转入口与失败时的 errorCode/message/traceId。
 */
import { computed } from 'vue'
import { RouterLink } from 'vue-router'
import JsonViewer from '../components/common/JsonViewer.vue'
import KeyValueList from '../components/common/KeyValueList.vue'
import StatePanel from '../components/common/StatePanel.vue'
import StatusTag from '../components/common/StatusTag.vue'
import {
  formatTimestamp,
  ringLabelOf,
  type KeyValueItem,
} from '../components/common/types'
import type { HarnessApiError } from '../api/http'
import { useContextStore } from '../stores/context'

interface DomainMetric {
  label: string
  value: number | string
}

interface DomainCard {
  key: string
  title: string
  to: string
  description: string
  metrics: DomainMetric[]
}

interface ScenarioDefinition {
  id: string
  title: string
  description: string
  expected: string
  targetPath: string
  targetLabel: string
}

interface SeedResultView {
  statusLabel: string
  summary: string
  entityItems: KeyValueItem[]
  countEntries: Array<{ key: string; value: number }>
  generatedAtText: string
}

interface ScenarioResultView {
  scenarioId: string
  title: string
  status: string
  summary: string
  entityItems: KeyValueItem[]
  details: Record<string, unknown>
  errorCode: string
  hitRing: string
  hitRingLabel: string
  traceId: string
  targetPath: string
  targetLabel: string
  extraLinks: Array<{ label: string; to: string }>
}

const contextStore = useContextStore()

const SEED_LINKS: ReadonlyArray<{ label: string; to: string }> = [
  { label: 'Agent 执行', to: '/agents' },
  { label: '工具治理', to: '/governance' },
  { label: 'LLM 网关', to: '/llm' },
  { label: '大模型配置', to: '/models' },
  { label: '记忆与知识', to: '/memory' },
  { label: '会话调度', to: '/sessions' },
  { label: '质量评测', to: '/evaluation' },
  { label: '可观测', to: '/observability' },
  { label: '协议适配', to: '/protocol' },
]

const SCENARIOS: ReadonlyArray<ScenarioDefinition> = [
  {
    id: 'l3-block',
    title: 'L3 高危工具拦截',
    description: '对 L3 工具 console_l3_wipe_tool 执行判定，验证注册与指纹环短路并仅返回计划输出。',
    expected: '预期：TOOL_L3_FORBIDDEN · 命中环 2:registration',
    targetPath: '/governance',
    targetLabel: '工具治理',
  },
  {
    id: 'ring-short-circuit',
    title: '八环短路：污点-汇点',
    description: '对 L1 汇点工具携带 tainted=true 执行判定，验证污点-汇点环短路拒绝。',
    expected: '预期：FORBIDDEN · 命中环 7:taint-sink',
    targetPath: '/governance',
    targetLabel: '工具治理',
  },
  {
    id: 'credential-replay',
    title: '一次性凭据重放与篡改',
    description: '签发凭据后依次执行正常核销、重复核销、篡改参数核销与原参数核销。',
    expected: '预期：CONSUMED / CREDENTIAL_REPLAYED / CREDENTIAL_MISMATCH',
    targetPath: '/governance',
    targetLabel: '工具治理',
  },
  {
    id: 'approval-flow',
    title: '人工审批流转',
    description: '创建两个 PENDING 审批任务，分别执行批准核销与拒绝，观察状态流转。',
    expected: '预期：APPROVED / REJECTED',
    targetPath: '/governance',
    targetLabel: '工具治理',
  },
  {
    id: 'memory-cleanup',
    title: '租户记忆清理',
    description: '对当前租户执行 cleanupTenant，生成清理报告并写入审计记录。',
    expected: '预期：COMPLETED 报告与 auditRecordId',
    targetPath: '/memory',
    targetLabel: '记忆与知识',
  },
  {
    id: 'eval-regression',
    title: '评测回归触发',
    description: '发布 Prompt 变更并触发 Agent 回归评测，生成任务与评测报告。',
    expected: '预期：changeId / taskIds / reportIds / blocksRelease',
    targetPath: '/evaluation',
    targetLabel: '质量评测',
  },
  {
    id: 'protocol-approval',
    title: 'AG-UI 审批运行',
    description: '启动脚本化 L2 审批运行，等待 approval.waiting 后由命令端点驱动审批。',
    expected: '预期：executionId / taskId / 事件流端点',
    targetPath: '/protocol',
    targetLabel: '协议适配',
  },
  {
    id: 'sse-resume',
    title: 'SSE 断点续传',
    description: '生成多轮执行事件并返回 lastEventId，用于 Last-Event-ID 续传演示。',
    expected: '预期：executionId / eventCount / lastEventId',
    targetPath: '/agents',
    targetLabel: 'Agent 执行',
  },
  {
    id: 'report-generation',
    title: '多轮报告生成',
    description: '触发完整多轮 Agent 执行（多轮自主执行：生成季度经营报告）。',
    expected: '预期：executionId / traceId / conclusion',
    targetPath: '/agents',
    targetLabel: 'Agent 执行',
  },
  {
    id: 'a2a-chain',
    title: 'A2A 链式协同',
    description: '触发 A2A 链式协同演示并完成子任务编排。',
    expected: '预期：chainId / taskIds / status',
    targetPath: '/protocol',
    targetLabel: '协议适配',
  },
]

function asRecord(value: unknown): Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : {}
}

function asText(value: unknown): string {
  return typeof value === 'string' ? value.trim() : ''
}

const overview = computed(() => contextStore.overview)
const overviewBlockError = computed<HarnessApiError | null>(() =>
  overview.value ? null : contextStore.overviewError,
)
const overviewLoadingState = computed<boolean>(() => {
  if (overview.value) {
    return false
  }
  return !contextStore.overviewError
})
const overviewRefreshErrorText = computed(() => {
  if (!overview.value || !contextStore.overviewError) {
    return ''
  }
  return contextStore.overviewError.toDisplayText()
})
const checkedAtText = computed(() =>
  contextStore.connection.checkedAt ? formatTimestamp(contextStore.connection.checkedAt) : '',
)
const profileName = computed(() => overview.value?.profile ?? '')
const demoSeeded = computed(() => overview.value?.demoSeeded === true)
const capabilities = computed(() => overview.value?.capabilities ?? [])

const profileItems = computed<KeyValueItem[]>(() => {
  const data = overview.value
  if (!data) {
    return []
  }
  return [
    { label: '运行画像 profile', value: data.profile, mono: true },
    { label: '演示租户 demoTenant', value: data.demoTenant, mono: true },
    { label: '当前租户 tenantId', value: data.tenantId, mono: true },
    { label: '当前用户 userId', value: data.userId, mono: true },
    { label: '角色 role', value: data.role, mono: true },
    { label: '服务令牌校验', value: data.serviceTokenEnabled ? '已启用' : '未启用' },
    { label: '演示数据状态', value: data.demoSeeded ? '已初始化' : '未初始化' },
    { label: '能力域数量', value: data.capabilities?.length ?? 0 },
    { label: '演示租户默认隔离', value: `其余租户需通过 X-Tenant-Id 切换`, hint: '顶栏可编辑租户/用户/角色' },
  ]
})

const domainCards = computed<DomainCard[]>(() => {
  const data = overview.value
  if (!data) {
    return []
  }
  const memory = data.memoryCounts ?? { l0: 0, l1: 0, l2: 0, l3: 0, total: 0 }
  return [
    {
      key: 'agents',
      title: 'Agent 执行',
      to: '/agents',
      description: 'Agent 目录、多轮执行与事件流时间线',
      metrics: [
        { label: 'Agent', value: data.agentCount },
        { label: '历史执行', value: data.executionCount },
      ],
    },
    {
      key: 'governance',
      title: '工具治理',
      to: '/governance',
      description: '八环判定、工具注册表、凭据与人工审批',
      metrics: [
        { label: '工具总数', value: data.toolCount },
        { label: '可执行工具', value: data.executableToolCount },
        { label: '仅计划输出', value: data.planOnlyToolCount },
        { label: '审批（待审/总数）', value: `${data.pendingApprovalCount}/${data.approvalCount}` },
        { label: '判定记录', value: data.decisionCount },
        { label: '已签发凭据', value: data.credentialCount },
      ],
    },
    {
      key: 'llm',
      title: 'LLM 网关',
      to: '/llm',
      description: '虚拟 Key、场景路由、对话调试与缓存计量',
      metrics: [
        { label: '虚拟 Key', value: data.keyCount },
        { label: '启用 Key', value: data.enabledKeyCount },
      ],
    },
    {
      key: 'memory',
      title: '记忆与知识',
      to: '/memory',
      description: 'L0–L3 分层记忆、知识图谱与统一检索',
      metrics: [
        { label: '记忆总数', value: memory.total },
        { label: '知识文档', value: data.documentCount },
        { label: 'L0', value: memory.l0 },
        { label: 'L1', value: memory.l1 },
        { label: 'L2', value: memory.l2 },
        { label: 'L3', value: memory.l3 },
      ],
    },
    {
      key: 'sessions',
      title: '会话调度',
      to: '/sessions',
      description: '会话状态机、队列租约与心跳恢复',
      metrics: [
        { label: '会话', value: data.sessionCount },
        { label: '关联执行', value: data.executionCount },
      ],
    },
    {
      key: 'evaluation',
      title: '质量评测',
      to: '/evaluation',
      description: '数据集、评测任务、基线对比与回归触发',
      metrics: [
        { label: '数据集', value: data.datasetCount },
        { label: '评测任务', value: data.evaluationTaskCount },
      ],
    },
    {
      key: 'observability',
      title: '可观测',
      to: '/observability',
      description: 'Trace 链路、结构化日志、指标序列与告警',
      metrics: [
        { label: 'Trace', value: data.traceCount },
        { label: '告警', value: data.alertCount },
      ],
    },
    {
      key: 'protocol',
      title: '协议适配',
      to: '/protocol',
      description: 'MCP、A2A、AG-UI 运行与 SSE 断点续传',
      metrics: [
        { label: '启用协议', value: data.protocolEnabledCount },
        { label: 'A2A 任务', value: data.a2aTaskCount },
        { label: 'A2A 链', value: data.a2aChainCount },
        { label: 'AG-UI 运行', value: data.aguiRunCount },
        { label: 'AG-UI 待审批', value: data.aguiPendingApprovalCount },
        { label: 'SSE 连接', value: data.sseConnections },
      ],
    },
  ]
})

const seedInfo = computed<SeedResultView | null>(() => {
  const result = contextStore.seedResult
  if (!result) {
    return null
  }
  const memory = result.memoryCounts ?? { l0: 0, l1: 0, l2: 0, l3: 0, total: 0 }
  const entityItems: KeyValueItem[] = [
    { label: '租户 tenantId', value: result.tenantId, mono: true },
    { label: '演示工具 toolIds', value: result.toolIds?.join(', ') ?? '', mono: true },
    { label: '演示 Agent agentIds', value: result.agentIds?.join(', ') ?? '', mono: true },
    { label: '演示文档 documentIds', value: result.documentIds?.join(', ') ?? '', mono: true },
    {
      label: '记忆分层 L0/L1/L2/L3',
      value: `L0=${memory.l0} · L1=${memory.l1} · L2=${memory.l2} · L3=${memory.l3} · 合计=${memory.total}`,
      mono: true,
    },
    { label: '演示会话 sessionId', value: result.sessionId, mono: true },
    { label: '演示命令 commandId', value: result.commandId, mono: true },
    { label: '虚拟 Key keyId / 掩码', value: `${result.keyId} / ${result.maskedKey}`, mono: true },
    { label: 'RAG 数据集 ragDatasetId', value: result.ragDatasetId, mono: true },
    { label: 'Agent 数据集 agentDatasetId', value: result.agentDatasetId, mono: true },
    { label: '回归映射 mappingId', value: result.mappingId, mono: true },
    { label: '基线任务 baselineTaskId', value: result.baselineTaskId, mono: true },
    { label: '基线报告 baselineReportId', value: result.baselineReportId, mono: true },
    { label: '演示执行 executionId', value: result.executionId, mono: true },
    { label: 'Trace traceId', value: result.traceId, mono: true },
    {
      label: '生成时间 generatedAt',
      value: formatTimestamp(result.generatedAt) || result.generatedAt || '—',
      mono: true,
    },
  ]
  const countEntries = Object.entries(result.counts ?? {}).map(([key, value]) => ({
    key,
    value: typeof value === 'number' ? value : Number(value) || 0,
  }))
  return {
    statusLabel: result.alreadySeeded ? '演示数据已存在（幂等返回）' : '演示数据初始化完成',
    summary: result.alreadySeeded
      ? '当前租户已初始化演示数据，已返回既有实体标识与计数，未重复写入。'
      : '已写入演示工具、Agent、知识文档、分层记忆、虚拟 Key、评测基线与演示会话。',
    entityItems,
    countEntries,
    generatedAtText: formatTimestamp(result.generatedAt) || result.generatedAt || '—',
  }
})

const scenarioView = computed<ScenarioResultView | null>(() => {
  const result = contextStore.scenarioResult
  if (!result) {
    return null
  }
  const definition = SCENARIOS.find((item) => item.id === result.scenarioId)
  const entities = asRecord(result.entities)
  const details = asRecord(result.details)
  const errorCode = asText(entities.errorCode) || asText(details.errorCode)
  const hitRing = asText(entities.hitRing) || asText(details.hitRing)
  const traceId = asText(entities.traceId) || asText(details.traceId)
  const entityItems: KeyValueItem[] = Object.entries(entities).map(([label, value]) => ({
    label,
    value,
    mono: true,
  }))
  const targetPath = definition?.targetPath ?? '/'
  const targetLabel = definition?.targetLabel ?? '对应面板'
  const extraLinks: Array<{ label: string; to: string }> = []
  if (asText(entities.executionId) && targetPath !== '/agents') {
    extraLinks.push({ label: '前往 Agent 执行查看执行', to: '/agents' })
  }
  if ((asText(entities.decisionId) || errorCode) && targetPath !== '/governance') {
    extraLinks.push({ label: '前往工具治理查看判定', to: '/governance' })
  }
  return {
    scenarioId: result.scenarioId,
    title: definition?.title ?? result.scenarioId,
    status: result.status || 'COMPLETED',
    summary: result.summary ?? '',
    entityItems,
    details,
    errorCode,
    hitRing,
    hitRingLabel: hitRing ? ringLabelOf(hitRing) : '',
    traceId,
    targetPath,
    targetLabel,
    extraLinks,
  }
})

const scenarioBusy = computed(() => contextStore.scenarioRunningId !== null)
const hasFeedback = computed(
  () =>
    Boolean(contextStore.seedResult) ||
    Boolean(contextStore.seedError) ||
    Boolean(contextStore.scenarioResult) ||
    Boolean(contextStore.scenarioError),
)

async function refreshOverview(): Promise<void> {
  await contextStore.refresh()
}

async function handleSeed(): Promise<void> {
  await contextStore.seedDemo()
}

async function handleRunScenario(scenarioId: string): Promise<void> {
  await contextStore.runScenario(scenarioId)
}

async function handleRetryScenario(): Promise<void> {
  const scenarioId = contextStore.lastScenarioId
  if (scenarioId) {
    await contextStore.runScenario(scenarioId)
  }
}

function handleClearFeedback(): void {
  contextStore.clearFeedback()
}
</script>

<template>
  <section class="overview-view">
    <header class="view-header">
      <div>
        <h2>概览</h2>
        <p>查看运行画像、八大能力域计数与预置演示场景，快速验证各面板能力。</p>
      </div>
      <div class="view-actions">
        <RouterLink class="btn" to="/models">大模型配置</RouterLink>
        <button
          type="button"
          class="btn"
          :disabled="contextStore.overviewLoading"
          @click="refreshOverview"
        >
          {{ contextStore.overviewLoading ? '刷新中…' : '刷新概览' }}
        </button>
        <button
          type="button"
          class="btn btn--primary"
          :disabled="contextStore.seeding"
          @click="handleSeed"
        >
          {{ contextStore.seeding ? '初始化中…' : '初始化演示数据' }}
        </button>
      </div>
    </header>

    <StatePanel
      :loading="overviewLoadingState"
      :error="overviewBlockError"
      error-title="概览加载失败"
      loading-text="正在加载控制台概览…"
      @retry="refreshOverview"
    >
      <div class="overview-content">
        <div v-if="overviewRefreshErrorText" class="inline-warning" role="alert">
          <span>概览刷新失败：{{ overviewRefreshErrorText }}</span>
          <button type="button" class="btn-link" @click="refreshOverview">重试</button>
        </div>

        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>运行画像</h3>
              <StatusTag
                v-if="profileName"
                :status="profileName"
                tone="info"
                size="sm"
                :label="`profile: ${profileName}`"
              />
              <StatusTag
                :status="demoSeeded ? 'COMPLETED' : 'PENDING'"
                size="sm"
                :label="demoSeeded ? '演示数据已初始化' : '演示数据未初始化'"
              />
            </div>
            <span v-if="checkedAtText" class="panel-hint">最近探测：{{ checkedAtText }}</span>
          </header>
          <KeyValueList :items="profileItems" :columns="3" />
          <div v-if="capabilities.length > 0" class="capability-row">
            <span class="capability-label">能力域 capabilities</span>
            <span v-for="capability in capabilities" :key="capability" class="capability-chip">
              {{ capability }}
            </span>
          </div>
        </section>

        <section class="panel">
          <header class="panel-header">
            <h3>八大能力域</h3>
            <span class="panel-hint">显示各域实时计数，可点击"进入面板"直达对应工作台</span>
          </header>
          <div class="domain-grid">
            <article v-for="card in domainCards" :key="card.key" class="domain-card">
              <header class="domain-head">
                <h4>{{ card.title }}</h4>
                <span class="domain-desc">{{ card.description }}</span>
              </header>
              <dl class="domain-metrics">
                <div v-for="metric in card.metrics" :key="metric.label" class="domain-metric">
                  <dt>{{ metric.label }}</dt>
                  <dd>{{ metric.value }}</dd>
                </div>
              </dl>
              <RouterLink class="domain-link" :to="card.to">进入{{ card.title }} →</RouterLink>
            </article>
          </div>
        </section>
      </div>
    </StatePanel>

    <section class="panel">
      <header class="panel-header">
        <h3>演示数据初始化</h3>
        <div class="panel-actions">
          <button
            type="button"
            class="btn btn--primary"
            :disabled="contextStore.seeding"
            @click="handleSeed"
          >
            {{ contextStore.seeding ? '初始化中…' : '初始化演示数据' }}
          </button>
          <button
            v-if="hasFeedback"
            type="button"
            class="btn btn--ghost"
            @click="handleClearFeedback"
          >
            清空操作反馈
          </button>
        </div>
      </header>

      <div v-if="contextStore.seeding" class="op-status" role="status">
        正在初始化演示数据，请稍候…
      </div>
      <StatePanel
        v-if="contextStore.seedError"
        :error="contextStore.seedError"
        error-title="初始化演示数据失败"
        :show-retry="false"
        compact
      />
      <div v-else-if="seedInfo" class="seed-result">
        <div class="result-head">
          <StatusTag status="COMPLETED" :label="seedInfo.statusLabel" />
          <span class="result-summary">{{ seedInfo.summary }}</span>
        </div>
        <div class="seed-meta">
          <div class="count-row">
            <span class="meta-label">计数摘要 counts：</span>
            <span
              v-for="entry in seedInfo.countEntries"
              :key="entry.key"
              class="count-chip"
            >
              {{ entry.key }}: {{ entry.value }}
            </span>
          </div>
          <span class="meta-label">生成时间：{{ seedInfo.generatedAtText }}</span>
        </div>
        <h4 class="sub-title">关键实体标识</h4>
        <KeyValueList :items="seedInfo.entityItems" :columns="3" />
        <div class="jump-links">
          <span class="jump-label">面板快捷跳转：</span>
          <RouterLink
            v-for="link in SEED_LINKS"
            :key="link.to"
            class="jump-link"
            :to="link.to"
          >
            {{ link.label }}
          </RouterLink>
        </div>
      </div>
      <p v-else class="panel-placeholder">
        点击"初始化演示数据"为当前租户写入幂等演示数据（工具、Agent、知识文档、分层记忆、虚拟
        Key、评测基线与演示会话）。
      </p>
    </section>

    <section class="panel">
      <header class="panel-header">
        <h3>预置演示场景</h3>
        <span class="panel-hint">触发场景前会自动确保当前租户演示数据已初始化</span>
      </header>
      <div class="scenario-grid">
        <article
          v-for="scenario in SCENARIOS"
          :key="scenario.id"
          class="scenario-card"
          :class="{
            'is-running': contextStore.scenarioRunningId === scenario.id,
            'is-active': contextStore.lastScenarioId === scenario.id,
          }"
        >
          <header class="scenario-head">
            <h4>{{ scenario.title }}</h4>
            <code class="scenario-id">{{ scenario.id }}</code>
          </header>
          <p class="scenario-desc">{{ scenario.description }}</p>
          <p class="scenario-expected">{{ scenario.expected }}</p>
          <div class="scenario-actions">
            <button
              type="button"
              class="btn btn--primary"
              :disabled="scenarioBusy"
              @click="handleRunScenario(scenario.id)"
            >
              {{ contextStore.scenarioRunningId === scenario.id ? '执行中…' : '触发场景' }}
            </button>
            <RouterLink class="btn-link" :to="scenario.targetPath">
              前往{{ scenario.targetLabel }}
            </RouterLink>
          </div>
        </article>
      </div>
    </section>

    <section class="panel">
      <header class="panel-header">
        <h3>场景执行结果</h3>
        <span v-if="contextStore.lastScenarioId" class="panel-hint">
          最近触发：{{ contextStore.lastScenarioId }}
        </span>
      </header>

      <div v-if="contextStore.scenarioRunningId" class="op-status" role="status">
        正在执行场景 {{ contextStore.scenarioRunningId }}，请稍候…
      </div>
      <StatePanel
        v-if="contextStore.scenarioError"
        :error="contextStore.scenarioError"
        error-title="场景执行失败"
        :show-retry="contextStore.lastScenarioId !== null"
        compact
        @retry="handleRetryScenario"
      />
      <div v-else-if="scenarioView" class="scenario-result">
        <div class="result-head">
          <StatusTag :status="scenarioView.status" />
          <span class="result-title">
            {{ scenarioView.title }}（{{ scenarioView.scenarioId }}）
          </span>
          <StatusTag
            v-if="scenarioView.errorCode"
            :status="scenarioView.errorCode"
            tone="danger"
            size="sm"
          />
        </div>
        <p class="result-summary">{{ scenarioView.summary }}</p>
        <div
          v-if="scenarioView.errorCode || scenarioView.hitRing || scenarioView.traceId"
          class="result-highlights"
        >
          <span v-if="scenarioView.errorCode">
            errorCode：<code class="inline-code">{{ scenarioView.errorCode }}</code>
          </span>
          <span v-if="scenarioView.hitRing">
            命中环：<code class="inline-code">{{ scenarioView.hitRingLabel }}</code>
          </span>
          <span v-if="scenarioView.traceId">
            traceId：<code class="inline-code">{{ scenarioView.traceId }}</code>
          </span>
        </div>
        <h4 class="sub-title">关键实体标识 entities</h4>
        <KeyValueList :items="scenarioView.entityItems" :columns="3" />
        <div class="jump-links">
          <span class="jump-label">继续查看：</span>
          <RouterLink class="jump-link" :to="scenarioView.targetPath">
            前往{{ scenarioView.targetLabel }}
          </RouterLink>
          <RouterLink
            v-for="link in scenarioView.extraLinks"
            :key="link.to"
            class="jump-link"
            :to="link.to"
          >
            {{ link.label }}
          </RouterLink>
        </div>
        <details class="details-toggle">
          <summary>查看场景详情 details</summary>
          <JsonViewer :value="scenarioView.details" :max-height="360" compact />
        </details>
      </div>
      <p v-else class="panel-placeholder">
        尚未触发预置场景。点击上方场景卡片可执行对应演示，并在此查看状态、摘要、关键实体标识与跳转入口。
      </p>
    </section>
  </section>
</template>

<style scoped>
.overview-view {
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

.btn-link {
  border: none;
  background: transparent;
  color: var(--harness-primary);
  font-size: 12px;
  cursor: pointer;
  padding: 2px 4px;
  white-space: nowrap;
  text-decoration: none;
}

.btn-link:hover {
  text-decoration: underline;
}

.overview-content {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.inline-warning {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 12px;
  border: 1px solid #fde68a;
  border-radius: 6px;
  background: #fffbeb;
  color: #b45309;
  font-size: 13px;
}

.panel {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 16px;
  border: 1px solid var(--harness-border);
  border-radius: var(--harness-radius);
  background: var(--harness-surface);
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

.capability-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.capability-label {
  font-size: 12px;
  color: var(--harness-text-muted);
}

.capability-chip {
  padding: 2px 8px;
  border: 1px solid var(--harness-border);
  border-radius: 999px;
  background: #f8fafc;
  color: var(--harness-text);
  font-family: var(--harness-font-mono);
  font-size: 11px;
  line-height: 1.5;
}

.domain-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(250px, 1fr));
  gap: 12px;
}

.domain-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px;
  border: 1px solid var(--harness-border);
  border-radius: 8px;
  background: #ffffff;
}

.domain-card:hover {
  border-color: #b8c2d3;
  box-shadow: 0 2px 8px rgba(31, 36, 48, 0.06);
}

.domain-head {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.domain-head h4 {
  margin: 0;
  font-size: 14px;
  color: var(--harness-text);
}

.domain-desc {
  font-size: 12px;
  color: var(--harness-text-muted);
}

.domain-metrics {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px;
  margin: 0;
}

.domain-metric {
  padding: 6px 8px;
  border-radius: 6px;
  background: #f8fafc;
  min-width: 0;
}

.domain-metric dt {
  font-size: 11px;
  color: var(--harness-text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.domain-metric dd {
  margin: 0;
  font-family: var(--harness-font-mono);
  font-size: 14px;
  font-weight: 600;
  color: var(--harness-text);
}

.domain-link {
  margin-top: auto;
  align-self: flex-start;
  font-size: 12px;
  color: var(--harness-primary);
}

.op-status {
  padding: 10px 12px;
  border: 1px solid #bfdbfe;
  border-radius: 6px;
  background: #eff6ff;
  color: #1d4ed8;
  font-size: 13px;
}

.result-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.result-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--harness-text);
}

.result-summary {
  margin: 8px 0 0;
  font-size: 13px;
  color: var(--harness-text);
}

.seed-meta {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 10px;
}

.count-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.meta-label {
  font-size: 12px;
  color: var(--harness-text-muted);
}

.count-chip {
  padding: 1px 7px;
  border: 1px solid var(--harness-border);
  border-radius: 999px;
  background: #f8fafc;
  color: var(--harness-text);
  font-family: var(--harness-font-mono);
  font-size: 11px;
  line-height: 1.6;
}

.sub-title {
  margin: 12px 0 6px;
  font-size: 13px;
  color: var(--harness-text);
}

.result-highlights {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  margin-top: 8px;
  font-size: 13px;
  color: var(--harness-text);
}

.inline-code {
  padding: 1px 6px;
  border: 1px solid var(--harness-border);
  border-radius: 4px;
  background: #f8fafc;
  font-family: var(--harness-font-mono);
  font-size: 12px;
}

.jump-links {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 12px;
  font-size: 12px;
}

.jump-label {
  color: var(--harness-text-muted);
}

.jump-link {
  display: inline-block;
  padding: 2px 9px;
  border: 1px solid #bfdbfe;
  border-radius: 999px;
  background: #eff6ff;
  color: #1d4ed8;
  font-size: 12px;
  line-height: 1.6;
  text-decoration: none;
}

.jump-link:hover {
  background: #dbeafe;
  text-decoration: none;
}

.details-toggle {
  margin-top: 12px;
}

.details-toggle summary {
  cursor: pointer;
  font-size: 12px;
  color: var(--harness-primary);
  user-select: none;
}

.details-toggle :deep(.json-viewer) {
  margin-top: 8px;
}

.scenario-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(270px, 1fr));
  gap: 12px;
}

.scenario-card {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 12px;
  border: 1px solid var(--harness-border);
  border-radius: 8px;
  background: #ffffff;
}

.scenario-card.is-running {
  border-color: var(--harness-primary);
  box-shadow: 0 0 0 2px rgba(37, 99, 235, 0.15);
}

.scenario-card.is-active {
  border-color: #86efac;
}

.scenario-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.scenario-head h4 {
  margin: 0;
  font-size: 14px;
  color: var(--harness-text);
}

.scenario-id {
  padding: 1px 6px;
  border-radius: 4px;
  background: #f1f5f9;
  color: #475569;
  font-family: var(--harness-font-mono);
  font-size: 11px;
  line-height: 1.5;
  white-space: nowrap;
}

.scenario-desc {
  margin: 0;
  font-size: 13px;
  color: var(--harness-text);
}

.scenario-expected {
  margin: 0;
  font-size: 12px;
  color: var(--harness-text-muted);
}

.scenario-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: auto;
  padding-top: 4px;
}

@media (max-width: 720px) {
  .domain-grid,
  .scenario-grid {
    grid-template-columns: 1fr;
  }
}
</style>
