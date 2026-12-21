<script setup lang="ts">
/**
 * 记忆与知识面板：
 * - 记忆区块：L0–L3 标签页与各层计数、会话/类型/是否含失活筛选、记忆列表与详情、
 *   租户级/会话级清理（二次确认）、最近清理报告与清理报告/审计列表。
 * - 知识区块：知识概览、ECharts graph 知识图谱（节点/边/图例，点击节点展示类型、密级、
 *   属性、来源与置信度）、统一检索（问题/topK/minSimilarity）与按 vector/graph/metric
 *   分组的证据卡片。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import type { EChartsCoreOption } from 'echarts/core'
import EChart from '../components/common/EChart.vue'
import JsonViewer from '../components/common/JsonViewer.vue'
import KeyValueList from '../components/common/KeyValueList.vue'
import StatePanel from '../components/common/StatePanel.vue'
import StatusTag from '../components/common/StatusTag.vue'
import { formatTimestamp, type KeyValueItem } from '../components/common/types'
import type {
  KnowledgeEvidenceDto,
  KnowledgeGraphNodeDto,
  KnowledgeGraphPathDto,
  KnowledgeRetrieveRequest,
  MemoryCleanupReportDto,
  MemoryRecordDto,
} from '../api/types'
import type { KnowledgeGraphQuery, MemoryListQuery } from '../api/console'
import { useMemoryKnowledgeStore } from '../stores/memoryKnowledge'
import { useContextStore } from '../stores/context'

const memoryStore = useMemoryKnowledgeStore()
const contextStore = useContextStore()

// ---------------------------------------------------------------------------
// 通用辅助
// ---------------------------------------------------------------------------

function nonEmpty(value: string | number | null | undefined): string | undefined {
  const trimmed = String(value ?? '').trim()
  return trimmed ? trimmed : undefined
}

function truncate(text: string, max = 96): string {
  if (text.length <= max) {
    return text
  }
  return `${text.slice(0, max)}…`
}

function formatScore(value: number | undefined | null): string {
  if (value === undefined || value === null || Number.isNaN(value)) {
    return '-'
  }
  return value.toFixed(4)
}

function formatRatio(value: number | undefined | null): string {
  if (value === undefined || value === null || Number.isNaN(value)) {
    return '-'
  }
  return `${(value * 100).toFixed(1)}%`
}

function confirmAction(message: string): boolean {
  if (typeof window === 'undefined' || typeof window.confirm !== 'function') {
    return true
  }
  return window.confirm(message)
}

// ---------------------------------------------------------------------------
// 记忆区块
// ---------------------------------------------------------------------------

const MEMORY_LAYERS = [
  { key: 'L0', label: 'L0 原始会话 Checkpoint' },
  { key: 'L1', label: 'L1 日速记' },
  { key: 'L2', label: 'L2 原子记忆' },
  { key: 'L3', label: 'L3 画像与场景文档' },
] as const
type MemoryLayerKey = (typeof MEMORY_LAYERS)[number]['key']

const MEMORY_TYPES = [
  'CONVERSATION_CHECKPOINT',
  'DAILY_NOTE',
  'PREFERENCE',
  'BUDGET',
  'STYLE',
  'FACT',
  'PROFILE',
  'SCENE_DOC',
] as const

const activeLayer = ref<MemoryLayerKey>('L0')
const memoryFilters = reactive({
  sessionId: '',
  type: '',
  includeInactive: false,
})
const selectedMemoryId = ref('')
const cleanupSessionId = ref('')
const cleanupSessionError = ref('')

const memoryCounts = computed(() => memoryStore.memoryCounts)
const selectedMemory = computed(() => memoryStore.selectedMemory)
const lastCleanupReport = computed(() => memoryStore.lastCleanupReport)

function layerCount(layer: MemoryLayerKey): number {
  const counts = memoryCounts.value
  if (!counts) {
    return 0
  }
  switch (layer) {
    case 'L0':
      return counts.l0
    case 'L1':
      return counts.l1
    case 'L2':
      return counts.l2
    case 'L3':
      return counts.l3
    default:
      return 0
  }
}

function buildMemoryQuery(): MemoryListQuery {
  const query: MemoryListQuery = { layer: activeLayer.value }
  const sessionId = nonEmpty(memoryFilters.sessionId)
  const type = nonEmpty(memoryFilters.type)
  if (sessionId) {
    query.sessionId = sessionId
  }
  if (type) {
    query.type = type
  }
  if (memoryFilters.includeInactive) {
    query.includeInactive = true
  }
  return query
}

function clearMemorySelection(): void {
  selectedMemoryId.value = ''
  memoryStore.clearSelectedMemory()
}

async function loadMemories(): Promise<void> {
  clearMemorySelection()
  await memoryStore.loadMemories(buildMemoryQuery())
}

function switchLayer(layer: MemoryLayerKey): void {
  activeLayer.value = layer
  void loadMemories()
}

function handleMemorySearch(): void {
  void loadMemories()
}

function resetMemoryFilters(): void {
  memoryFilters.sessionId = ''
  memoryFilters.type = ''
  memoryFilters.includeInactive = false
  void loadMemories()
}

function handleSelectMemory(memoryId: string): void {
  selectedMemoryId.value = memoryId
  void memoryStore.loadMemoryDetail(memoryId)
}

function retryMemoryDetail(): void {
  if (selectedMemoryId.value) {
    void memoryStore.loadMemoryDetail(selectedMemoryId.value)
  }
}

function fillCleanupSessionFromFilter(): void {
  const sessionId = nonEmpty(memoryFilters.sessionId)
  if (sessionId) {
    cleanupSessionId.value = sessionId
    cleanupSessionError.value = ''
  }
}

async function handleTenantCleanup(): Promise<void> {
  cleanupSessionError.value = ''
  const confirmed = confirmAction('确认清理当前租户的全部记忆与相关缓存？此操作不可撤销，并会写入清理审计。')
  if (!confirmed) {
    return
  }
  const report = await memoryStore.cleanup({})
  if (report) {
    clearMemorySelection()
    cleanupSessionId.value = ''
  }
}

async function handleSessionCleanup(): Promise<void> {
  cleanupSessionError.value = ''
  const sessionId = cleanupSessionId.value.trim()
  if (!sessionId) {
    cleanupSessionError.value = '请填写要清理的会话标识 sessionId'
    return
  }
  const confirmed = confirmAction(`确认清理会话 ${sessionId} 的记忆与相关缓存？此操作不可撤销，并会写入清理审计。`)
  if (!confirmed) {
    return
  }
  const report = await memoryStore.cleanup({ sessionId })
  if (report) {
    clearMemorySelection()
    cleanupSessionId.value = ''
  }
}

const selectedMemoryItems = computed<KeyValueItem[]>(() => {
  const memory: MemoryRecordDto | null = selectedMemory.value
  if (!memory) {
    return []
  }
  return [
    { label: 'memoryId', value: memory.memoryId, mono: true },
    { label: '租户 tenantId', value: memory.tenantId, mono: true },
    { label: '层级 layer', value: memory.layer },
    { label: '类型 type', value: memory.type },
    { label: '状态 status', value: memory.status },
    { label: '分类 classification', value: memory.classification ?? '-' },
    { label: '领域 domain', value: memory.domain ?? '-' },
    { label: '会话 sessionId', value: memory.sessionId ?? '-', mono: true },
    { label: '来源 source', value: memory.source ?? '-' },
    { label: '来源会话 sourceSessionId', value: memory.sourceSessionId ?? '-', mono: true },
    { label: '置信度 confidence', value: formatScore(memory.confidence) },
    { label: '创建时间 createdAt', value: formatTimestamp(memory.createdAt) },
    { label: '更新时间 updatedAt', value: formatTimestamp(memory.updatedAt) },
    { label: '过期时间 expiresAt', value: formatTimestamp(memory.expiresAt) },
  ]
})

function cleanupReportMetaItems(report: MemoryCleanupReportDto | null): KeyValueItem[] {
  if (!report) {
    return []
  }
  return [
    { label: 'reportId', value: report.reportId, mono: true },
    { label: '范围 scope', value: report.scope },
    { label: '租户 tenantId', value: report.tenantId, mono: true },
    { label: '会话 sessionId', value: report.sessionId ?? '-', mono: true },
    { label: '操作人 operator', value: report.operator ?? '-' },
    { label: '状态 status', value: report.status },
    { label: '开始时间 startedAt', value: formatTimestamp(report.startedAt) },
    { label: '完成时间 completedAt', value: formatTimestamp(report.completedAt) },
    { label: '审计记录 auditRecordId', value: report.auditRecordId ?? '-', mono: true },
  ]
}

const lastCleanupMetaItems = computed<KeyValueItem[]>(() => cleanupReportMetaItems(lastCleanupReport.value))

const lastCleanupCountItems = computed<KeyValueItem[]>(() => {
  const report = lastCleanupReport.value
  if (!report) {
    return []
  }
  return [
    { label: 'l0Count', value: String(report.l0Count) },
    { label: 'l1Count', value: String(report.l1Count) },
    { label: 'l2Count', value: String(report.l2Count) },
    { label: 'l3Count', value: String(report.l3Count) },
    { label: 'memoryCount', value: String(report.memoryCount) },
    { label: 'cacheCount', value: String(report.cacheCount) },
    { label: 'totalCount', value: String(report.totalCount) },
  ]
})

// ---------------------------------------------------------------------------
// 知识图谱
// ---------------------------------------------------------------------------

const graphForm = reactive({
  topic: '',
  limit: '20',
  depth: '3',
})
const graphFormError = ref('')
const selectedNodeId = ref('')

const graph = computed(() => memoryStore.graph)
const graphNodes = computed<KnowledgeGraphNodeDto[]>(() => graph.value?.nodes ?? [])
const selectedNode = computed<KnowledgeGraphNodeDto | null>(
  () => graphNodes.value.find((node) => node.id === selectedNodeId.value) ?? null,
)

const graphCategories = computed<string[]>(() => {
  const types = new Set<string>()
  for (const node of graphNodes.value) {
    types.add(node.type || 'UNKNOWN')
  }
  return Array.from(types)
})

const graphEmpty = computed(() => graphNodes.value.length === 0)

const graphOption = computed<EChartsCoreOption>(() => {
  const data = graph.value
  const nodes = data?.nodes ?? []
  const edges = data?.edges ?? []
  const categories = graphCategories.value
  const palette = ['#2563eb', '#059669', '#d97706', '#7c3aed', '#dc2626', '#0891b2', '#db2777', '#4d7c0f']
  const nodeIds = new Set(nodes.map((node) => node.id))
  return {
    tooltip: { trigger: 'item' },
    legend: [
      {
        type: 'scroll',
        top: 0,
        data: categories,
        textStyle: { fontSize: 11 },
      },
    ],
    series: [
      {
        type: 'graph',
        layout: 'force',
        roam: true,
        draggable: true,
        categories: categories.map((name, index) => ({
          name,
          itemStyle: { color: palette[index % palette.length] },
        })),
        data: nodes.map((node) => ({
          id: node.id,
          name: node.name || node.id,
          value: node.id,
          category: Math.max(0, categories.indexOf(node.type || 'UNKNOWN')),
          symbolSize: selectedNodeId.value === node.id ? 46 : 32,
          itemStyle:
            selectedNodeId.value === node.id
              ? { borderColor: '#0f172a', borderWidth: 2 }
              : undefined,
          label: { show: true, fontSize: 10, formatter: node.name },
        })),
        links: edges
          .filter((edge) => nodeIds.has(edge.fromId) && nodeIds.has(edge.toId))
          .map((edge) => ({
            source: edge.fromId,
            target: edge.toId,
            value: edge.type,
            label: { show: true, formatter: edge.type, fontSize: 9, color: '#64748b' },
          })),
        edgeSymbol: ['none', 'arrow'],
        edgeSymbolSize: 8,
        force: { repulsion: 240, edgeLength: [70, 150], gravity: 0.08 },
        lineStyle: { color: '#94a3b8', curveness: 0.12, width: 1.2 },
        emphasis: { focus: 'adjacency', lineStyle: { width: 2 } },
        label: { position: 'right', color: '#1e293b' },
      },
    ],
  }
})

function handleGraphClick(params: unknown): void {
  if (!params || typeof params !== 'object') {
    return
  }
  const payload = params as { dataType?: string; data?: { id?: unknown; value?: unknown } }
  if (payload.dataType !== 'node') {
    return
  }
  const rawId = payload.data?.id ?? payload.data?.value
  if (typeof rawId === 'string' && rawId) {
    selectedNodeId.value = rawId
  }
}

function parseGraphQuery(): { query?: KnowledgeGraphQuery; error?: string } {
  const query: KnowledgeGraphQuery = {}
  const topic = nonEmpty(graphForm.topic)
  if (topic) {
    query.topic = topic
  }
  const limitText = String(graphForm.limit ?? '').trim()
  if (limitText) {
    const limit = Number(limitText)
    if (!Number.isInteger(limit) || limit < 1 || limit > 50) {
      return { error: 'limit 必须为 1 到 50 之间的整数' }
    }
    query.limit = limit
  }
  const depthText = String(graphForm.depth ?? '').trim()
  if (depthText) {
    const depth = Number(depthText)
    if (!Number.isInteger(depth) || depth < 1 || depth > 5) {
      return { error: 'depth 必须为 1 到 5 之间的整数' }
    }
    query.depth = depth
  }
  return { query }
}

async function handleLoadGraph(): Promise<void> {
  graphFormError.value = ''
  const parsed = parseGraphQuery()
  if (parsed.error || !parsed.query) {
    graphFormError.value = parsed.error ?? '图谱查询参数不合法'
    return
  }
  selectedNodeId.value = ''
  await memoryStore.loadGraph(parsed.query)
}

async function resetGraphQuery(): Promise<void> {
  graphFormError.value = ''
  graphForm.topic = ''
  graphForm.limit = '20'
  graphForm.depth = '3'
  selectedNodeId.value = ''
  await memoryStore.loadGraph({})
}

const selectedNodeItems = computed<KeyValueItem[]>(() => {
  const node = selectedNode.value
  if (!node) {
    return []
  }
  return [
    { label: '节点 ID', value: node.id, mono: true },
    { label: '名称 name', value: node.name },
    { label: '类型 type', value: node.type },
    { label: '密级 classification', value: node.classification ?? '-' },
    { label: '来源文档 documentId', value: node.documentId ?? '-', mono: true },
    { label: '租户 tenantId', value: node.tenantId, mono: true },
  ]
})

interface NodePathRow {
  path: KnowledgeGraphPathDto
  chain: string
  edgeTypes: string
}

const selectedNodePaths = computed<NodePathRow[]>(() => {
  const node = selectedNode.value
  const paths = graph.value?.paths ?? []
  if (!node) {
    return []
  }
  return paths
    .filter((path) => path.nodes.some((item) => item.id === node.id))
    .map((path) => ({
      path,
      chain: path.nodes.map((item) => `${item.name}（${item.type}）`).join(' → '),
      edgeTypes: path.edges.map((edge) => edge.type).join(' / '),
    }))
})

// ---------------------------------------------------------------------------
// 统一检索
// ---------------------------------------------------------------------------

const retrieveForm = reactive({
  query: '',
  topK: '10',
  minSimilarity: '',
})
const retrieveFormError = ref('')

const retrieval = computed(() => memoryStore.retrieval)

interface EvidenceGroup {
  key: string
  label: string
  items: KnowledgeEvidenceDto[]
}

const evidenceGroups = computed<EvidenceGroup[]>(() => {
  const list = retrieval.value?.evidence ?? []
  const vector: KnowledgeEvidenceDto[] = []
  const graphEvidence: KnowledgeEvidenceDto[] = []
  const metric: KnowledgeEvidenceDto[] = []
  const others: KnowledgeEvidenceDto[] = []
  for (const item of list) {
    const type = (item.type ?? '').toUpperCase()
    if (type === 'VECTOR') {
      vector.push(item)
    } else if (type === 'GRAPH') {
      graphEvidence.push(item)
    } else if (type === 'METRIC') {
      metric.push(item)
    } else {
      others.push(item)
    }
  }
  const groups: EvidenceGroup[] = [
    { key: 'vector', label: '向量检索证据（vector）', items: vector },
    { key: 'graph', label: '图谱检索证据（graph）', items: graphEvidence },
    { key: 'metric', label: '指标检索证据（metric）', items: metric },
  ]
  if (others.length > 0) {
    groups.push({ key: 'other', label: '其他来源证据', items: others })
  }
  return groups
})

async function handleRetrieve(): Promise<void> {
  retrieveFormError.value = ''
  const query = retrieveForm.query.trim()
  if (!query) {
    retrieveFormError.value = '请填写检索问题 query'
    return
  }
  const request: KnowledgeRetrieveRequest = { query }
  const topKText = String(retrieveForm.topK ?? '').trim()
  if (topKText) {
    const topK = Number(topKText)
    if (!Number.isInteger(topK) || topK < 1 || topK > 50) {
      retrieveFormError.value = 'topK 必须为 1 到 50 之间的整数'
      return
    }
    request.topK = topK
  }
  const similarityText = String(retrieveForm.minSimilarity ?? '').trim()
  if (similarityText) {
    const minSimilarity = Number(similarityText)
    if (!Number.isFinite(minSimilarity) || minSimilarity < 0 || minSimilarity > 1) {
      retrieveFormError.value = 'minSimilarity 必须为 0 到 1 之间的数字'
      return
    }
    request.minSimilarity = minSimilarity
  }
  await memoryStore.retrieve(request)
}

function clearRetrievalResult(): void {
  retrieveFormError.value = ''
  memoryStore.clearRetrieval()
}

// ---------------------------------------------------------------------------
// 初始化与刷新
// ---------------------------------------------------------------------------

async function loadAll(): Promise<void> {
  await Promise.all([
    memoryStore.loadMemories(buildMemoryQuery()),
    memoryStore.loadCleanupReports(),
    memoryStore.loadKnowledgeOverview(),
    memoryStore.loadGraph(),
  ])
}

onMounted(() => {
  void loadAll()
})

watch(
  () => contextStore.version,
  () => {
    clearMemorySelection()
    selectedNodeId.value = ''
    memoryStore.clearRetrieval()
    void loadAll()
  },
)
</script>

<template>
  <section class="console-panel mk-panel">
    <header class="view-header">
      <div>
        <h2>记忆与知识</h2>
        <p>
          浏览 L0–L3 四层记忆、查看详情并执行租户级/会话级清理（二次确认）与清理审计；查看知识图谱并通过统一检索获取按来源分组的证据。
        </p>
      </div>
      <div class="view-actions">
        <button type="button" class="btn" :disabled="memoryStore.loading" @click="loadAll">
          {{ memoryStore.loading ? '刷新中…' : '刷新记忆与知识' }}
        </button>
      </div>
    </header>

    <!-- 记忆区块 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>分层记忆</h3>
          <span class="panel-hint">
            共 {{ memoryCounts?.total ?? 0 }} 条（按当前会话/类型筛选条件统计各层计数）
          </span>
        </div>
        <button
          type="button"
          class="btn btn--sm"
          :disabled="memoryStore.memoriesLoading"
          @click="loadMemories"
        >
          刷新记忆列表
        </button>
      </header>

      <div class="layer-tabs" role="tablist" aria-label="记忆层级">
        <button
          v-for="layer in MEMORY_LAYERS"
          :key="layer.key"
          type="button"
          role="tab"
          class="layer-tab"
          :class="{ 'is-active': activeLayer === layer.key }"
          :aria-selected="activeLayer === layer.key"
          @click="switchLayer(layer.key)"
        >
          <span>{{ layer.label }}</span>
          <span class="layer-count">{{ layerCount(layer.key) }}</span>
        </button>
      </div>

      <div class="panel-grid">
        <div class="panel-column">
          <form class="toolbar" @submit.prevent="handleMemorySearch">
            <label class="field">
              <span class="field-label">会话 sessionId（可选）</span>
              <input
                v-model="memoryFilters.sessionId"
                class="input"
                spellcheck="false"
                placeholder="按会话标识筛选"
              />
            </label>
            <label class="field">
              <span class="field-label">类型 type（可选）</span>
              <select v-model="memoryFilters.type" class="input">
                <option value="">全部类型</option>
                <option v-for="type in MEMORY_TYPES" :key="type" :value="type">{{ type }}</option>
              </select>
            </label>
            <label class="checkbox-field">
              <input v-model="memoryFilters.includeInactive" type="checkbox" />
              包含失活记录
            </label>
            <div class="form-actions">
              <button type="submit" class="btn btn--primary" :disabled="memoryStore.memoriesLoading">
                {{ memoryStore.memoriesLoading ? '查询中…' : '查询记忆' }}
              </button>
              <button type="button" class="btn" @click="resetMemoryFilters">重置筛选</button>
            </div>
          </form>

          <StatePanel
            :loading="memoryStore.memoriesLoading"
            :error="memoryStore.memoriesError"
            :empty="memoryStore.memories.length === 0"
            loading-text="正在加载记忆列表…"
            :empty-text="`${activeLayer} 层级在当前筛选条件下暂无记忆记录`"
            @retry="loadMemories"
          >
            <div class="list-stack">
              <button
                v-for="memory in memoryStore.memories"
                :key="memory.memoryId"
                type="button"
                class="list-item"
                :class="{ 'is-active': selectedMemoryId === memory.memoryId }"
                @click="handleSelectMemory(memory.memoryId)"
              >
                <span class="list-item-head">
                  <span class="chip chip--mono">{{ memory.layer }}</span>
                  <span class="chip chip--mono">{{ memory.type }}</span>
                  <StatusTag
                    :status="memory.status"
                    :label="memory.status"
                    :tone="memory.status === 'ACTIVE' ? 'success' : 'neutral'"
                    size="sm"
                  />
                  <span v-if="memory.classification" class="chip">{{ memory.classification }}</span>
                </span>
                <span class="list-item-sub">{{ truncate(memory.content, 90) }}</span>
                <span class="list-item-sub">
                  <template v-if="memory.sessionId">会话 {{ memory.sessionId }} · </template>
                  置信度 {{ formatScore(memory.confidence) }} · 创建
                  {{ formatTimestamp(memory.createdAt) }}
                </span>
              </button>
            </div>
          </StatePanel>
        </div>

        <div class="panel-column">
          <div class="sub-title">记忆详情</div>
          <StatePanel
            :loading="memoryStore.memoryDetailLoading"
            :error="memoryStore.memoryDetailError"
            :empty="!selectedMemory"
            loading-text="正在加载记忆详情…"
            empty-text="从左侧列表选择一条记忆查看详情"
            @retry="retryMemoryDetail"
          >
            <template v-if="selectedMemory">
              <KeyValueList :items="selectedMemoryItems" :columns="1" />
              <div class="sub-title">内容 content</div>
              <pre class="content-box">{{ selectedMemory.content }}</pre>
              <div class="sub-title">元数据 metadata</div>
              <JsonViewer :value="selectedMemory.metadata ?? {}" :max-height="200" />
            </template>
          </StatePanel>
        </div>
      </div>
    </section>

    <!-- 记忆清理与审计 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>记忆清理与审计</h3>
          <span class="panel-hint">
            清理会删除对应范围的记忆与相关缓存，并写入 MEMORY_CLEANUP 审计记录；执行前需二次确认
          </span>
        </div>
        <button
          type="button"
          class="btn btn--sm"
          :disabled="memoryStore.cleanupReportsLoading"
          @click="memoryStore.loadCleanupReports()"
        >
          刷新清理报告
        </button>
      </header>

      <StatePanel
        v-if="memoryStore.cleanupError"
        compact
        :error="memoryStore.cleanupError"
        error-title="记忆清理失败"
        :show-retry="false"
      />

      <div class="panel-grid panel-grid--even">
        <div class="panel-column">
          <div class="sub-title">发起清理（二次确认）</div>
          <div class="cleanup-row">
            <div>
              <strong>租户级清理</strong>
              <p class="field-hint">
                清理当前租户（{{ contextStore.tenantId }}）的全部记忆与相关缓存。
              </p>
            </div>
            <button
              type="button"
              class="btn btn--danger"
              :disabled="memoryStore.cleanupLoading"
              @click="handleTenantCleanup"
            >
              {{ memoryStore.cleanupLoading ? '清理中…' : '清理租户记忆' }}
            </button>
          </div>
          <hr class="divider" />
          <div class="cleanup-row">
            <div class="field">
              <strong>会话级清理</strong>
              <p class="field-hint">清理指定会话的记忆与相关缓存；需填写 sessionId。</p>
              <div class="cleanup-session-input">
                <input
                  v-model="cleanupSessionId"
                  class="input"
                  spellcheck="false"
                  placeholder="要清理的 sessionId"
                />
                <button
                  type="button"
                  class="btn btn--sm"
                  :disabled="!memoryFilters.sessionId.trim()"
                  @click="fillCleanupSessionFromFilter"
                >
                  使用筛选会话
                </button>
              </div>
            </div>
            <button
              type="button"
              class="btn btn--danger"
              :disabled="memoryStore.cleanupLoading"
              @click="handleSessionCleanup"
            >
              {{ memoryStore.cleanupLoading ? '清理中…' : '清理会话记忆' }}
            </button>
          </div>
          <div v-if="cleanupSessionError" class="inline-warning">{{ cleanupSessionError }}</div>
        </div>

        <div class="panel-column">
          <div class="sub-title">最近一次清理报告</div>
          <StatePanel
            :empty="!lastCleanupReport"
            empty-text="尚未发起清理；完成一次清理后将在此展示报告"
          >
            <template v-if="lastCleanupReport">
              <div class="chip-row">
                <span class="chip chip--mono">{{ lastCleanupReport.reportId }}</span>
                <StatusTag
                  :status="lastCleanupReport.status"
                  :label="lastCleanupReport.status"
                  :tone="lastCleanupReport.status === 'COMPLETED' ? 'success' : 'warning'"
                  size="sm"
                />
                <span class="chip">{{ lastCleanupReport.scope }}</span>
                <span v-if="lastCleanupReport.sessionId" class="chip chip--mono">
                  会话 {{ lastCleanupReport.sessionId }}
                </span>
                <span v-if="lastCleanupReport.auditRecordId" class="chip chip--mono">
                  审计 {{ lastCleanupReport.auditRecordId }}
                </span>
              </div>
              <KeyValueList :items="lastCleanupCountItems" :columns="3" />
              <KeyValueList :items="lastCleanupMetaItems" :columns="2" />
            </template>
          </StatePanel>
        </div>
      </div>

      <hr class="divider" />
      <div class="panel-header">
        <div class="panel-title-row">
          <span class="sub-title">清理报告 / 审计列表</span>
          <span class="panel-hint">
            共 {{ memoryStore.cleanupReports.length }} 条，按时间倒序（仅当前租户）
          </span>
        </div>
      </div>
      <StatePanel
        :loading="memoryStore.cleanupReportsLoading"
        :error="memoryStore.cleanupReportsError"
        :empty="memoryStore.cleanupReports.length === 0"
        loading-text="正在加载清理报告…"
        empty-text="暂无清理报告审计记录"
        @retry="memoryStore.loadCleanupReports()"
      >
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>reportId</th>
                <th>范围 / 会话</th>
                <th>L0</th>
                <th>L1</th>
                <th>L2</th>
                <th>L3</th>
                <th>memory</th>
                <th>cache</th>
                <th>total</th>
                <th>status</th>
                <th>auditRecordId</th>
                <th>完成时间</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="entry in memoryStore.cleanupReports" :key="entry.reportId">
                <td class="mono">{{ entry.reportId }}</td>
                <td>
                  <div class="chip-row">
                    <span class="chip">{{ entry.scope }}</span>
                    <span v-if="entry.sessionId" class="chip chip--mono">{{ entry.sessionId }}</span>
                  </div>
                </td>
                <td>{{ entry.l0Count }}</td>
                <td>{{ entry.l1Count }}</td>
                <td>{{ entry.l2Count }}</td>
                <td>{{ entry.l3Count }}</td>
                <td>{{ entry.memoryCount }}</td>
                <td>{{ entry.cacheCount }}</td>
                <td>{{ entry.totalCount }}</td>
                <td>
                  <StatusTag
                    :status="entry.status"
                    :label="entry.status"
                    :tone="entry.status === 'COMPLETED' ? 'success' : 'warning'"
                    size="sm"
                  />
                </td>
                <td class="mono">{{ entry.auditRecordId ?? '-' }}</td>
                <td>{{ formatTimestamp(entry.completedAt ?? entry.timestamp) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </StatePanel>
    </section>

    <!-- 知识区块 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>知识概览</h3>
          <span class="panel-hint">
            当前租户（{{ contextStore.tenantId }}）的文档、向量、图谱与摄取任务统计
          </span>
        </div>
        <button
          type="button"
          class="btn btn--sm"
          :disabled="memoryStore.knowledgeOverviewLoading"
          @click="memoryStore.loadKnowledgeOverview()"
        >
          刷新知识概览
        </button>
      </header>

      <StatePanel
        :loading="memoryStore.knowledgeOverviewLoading"
        :error="memoryStore.knowledgeOverviewError"
        :empty="!memoryStore.knowledgeOverview"
        loading-text="正在加载知识概览…"
        empty-text="暂无知识概览数据"
        @retry="memoryStore.loadKnowledgeOverview()"
      >
        <template v-if="memoryStore.knowledgeOverview">
          <div class="metric-grid">
            <div class="metric-card">
              <div class="metric-label">文档 documentCount</div>
              <div class="metric-value">{{ memoryStore.knowledgeOverview.documentCount }}</div>
            </div>
            <div class="metric-card">
              <div class="metric-label">向量 vectorCount</div>
              <div class="metric-value">{{ memoryStore.knowledgeOverview.vectorCount }}</div>
            </div>
            <div class="metric-card">
              <div class="metric-label">分块 chunkCount</div>
              <div class="metric-value">{{ memoryStore.knowledgeOverview.chunkCount }}</div>
            </div>
            <div class="metric-card">
              <div class="metric-label">图谱节点 graphNodeCount</div>
              <div class="metric-value">{{ memoryStore.knowledgeOverview.graphNodeCount }}</div>
            </div>
            <div class="metric-card">
              <div class="metric-label">图谱边 graphEdgeCount</div>
              <div class="metric-value">{{ memoryStore.knowledgeOverview.graphEdgeCount }}</div>
            </div>
            <div class="metric-card">
              <div class="metric-label">摄取任务 ingestionJobCount</div>
              <div class="metric-value">{{ memoryStore.knowledgeOverview.ingestionJobCount }}</div>
              <div class="metric-sub">
                已完成 {{ memoryStore.knowledgeOverview.completedJobCount }} · 失败
                {{ memoryStore.knowledgeOverview.failedJobCount }}
              </div>
            </div>
          </div>
          <div class="chip-row">
            <span class="chip chip--mono">
              memory L0 {{ memoryStore.knowledgeOverview.memoryCounts.l0 }}
            </span>
            <span class="chip chip--mono">
              L1 {{ memoryStore.knowledgeOverview.memoryCounts.l1 }}
            </span>
            <span class="chip chip--mono">
              L2 {{ memoryStore.knowledgeOverview.memoryCounts.l2 }}
            </span>
            <span class="chip chip--mono">
              L3 {{ memoryStore.knowledgeOverview.memoryCounts.l3 }}
            </span>
            <span class="chip">
              记忆总数 {{ memoryStore.knowledgeOverview.memoryCounts.total }}
            </span>
          </div>
        </template>
      </StatePanel>
    </section>

    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>知识图谱</h3>
          <span class="panel-hint">
            按主题、limit 与 depth 查询当前租户知识图谱；点击图中节点查看类型、密级、属性、来源与关联路径置信度
          </span>
        </div>
        <button
          type="button"
          class="btn btn--sm"
          :disabled="memoryStore.graphLoading"
          @click="memoryStore.loadGraph()"
        >
          刷新图谱
        </button>
      </header>

      <div class="panel-grid">
        <div class="panel-column">
          <form class="toolbar" @submit.prevent="handleLoadGraph">
            <label class="field">
              <span class="field-label">主题 topic（可选）</span>
              <input
                v-model="graphForm.topic"
                class="input"
                spellcheck="false"
                placeholder="按节点主题过滤"
              />
            </label>
            <label class="field">
              <span class="field-label">节点上限 limit（1–50）</span>
              <input v-model="graphForm.limit" class="input" type="number" min="1" max="50" step="1" />
            </label>
            <label class="field">
              <span class="field-label">扩展深度 depth（1–5）</span>
              <input v-model="graphForm.depth" class="input" type="number" min="1" max="5" step="1" />
            </label>
            <div class="form-actions">
              <button type="submit" class="btn btn--primary" :disabled="memoryStore.graphLoading">
                {{ memoryStore.graphLoading ? '加载中…' : '加载图谱' }}
              </button>
              <button type="button" class="btn" @click="resetGraphQuery">重置</button>
            </div>
          </form>
          <div v-if="graphFormError" class="inline-warning">{{ graphFormError }}</div>
          <StatePanel
            v-if="memoryStore.graphError"
            compact
            :error="memoryStore.graphError"
            error-title="图谱加载失败"
            :show-retry="false"
          />
          <div v-if="graph" class="graph-meta">
            <span class="chip chip--mono">tenant {{ graph.tenantId }}</span>
            <span v-if="graph.topic" class="chip">主题 {{ graph.topic }}</span>
            <span class="chip">depth {{ graph.depth }}</span>
            <span class="chip">limit {{ graph.limit }}</span>
            <span class="chip">节点 {{ graph.nodeCount }}</span>
            <span class="chip">边 {{ graph.edgeCount }}</span>
            <span class="chip">路径 {{ graph.pathCount }}</span>
            <span class="chip">置信度 {{ formatScore(graph.confidence) }}</span>
          </div>
          <EChart
            :option="graphOption"
            :height="420"
            :loading="memoryStore.graphLoading"
            :empty="graphEmpty"
            loading-text="正在加载知识图谱…"
            empty-text="暂无图谱数据，可先发布并摄取演示文档，或调整主题/深度后重试"
            @chart-click="handleGraphClick"
          />
        </div>

        <div class="panel-column">
          <div class="sub-title">节点详情</div>
          <StatePanel
            :empty="!selectedNode"
            empty-text="点击图中的一个节点查看类型、密级、属性、来源与置信度"
          >
            <template v-if="selectedNode">
              <KeyValueList :items="selectedNodeItems" :columns="1" />
              <div class="sub-title">节点属性 properties</div>
              <JsonViewer
                :value="selectedNode.properties"
                title="properties"
                :max-height="200"
              />
              <div class="sub-title">关联路径（{{ selectedNodePaths.length }}）</div>
              <div v-if="selectedNodePaths.length > 0" class="evidence-list">
                <div
                  v-for="(row, index) in selectedNodePaths"
                  :key="index"
                  class="path-card"
                >
                  <div class="chip-row">
                    <span class="chip">路径 {{ index + 1 }}</span>
                    <span class="chip chip--mono">
                      confidence {{ formatScore(row.path.confidence) }}
                    </span>
                  </div>
                  <div v-if="row.path.summary">{{ row.path.summary }}</div>
                  <div class="mono">{{ row.chain }}</div>
                  <div v-if="row.edgeTypes" class="panel-hint">关系：{{ row.edgeTypes }}</div>
                </div>
              </div>
              <p v-else class="empty-hint">该节点暂无关联路径记录</p>
            </template>
          </StatePanel>
        </div>
      </div>
    </section>

    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>统一检索</h3>
          <span class="panel-hint">
            输入问题检索知识，默认合并向量与图谱证据；结果按 vector / graph / metric 来源分组展示
          </span>
        </div>
      </header>

      <form class="forms-line" @submit.prevent="handleRetrieve">
        <label class="field">
          <span class="field-label">检索问题 query</span>
          <textarea
            v-model="retrieveForm.query"
            class="textarea"
            rows="3"
            placeholder="例如：差旅报销的住宿标准是多少？"
          ></textarea>
        </label>
        <div class="field-grid">
          <label class="field">
            <span class="field-label">topK（1–50，可选）</span>
            <input v-model="retrieveForm.topK" class="input" type="number" min="1" max="50" step="1" />
          </label>
          <label class="field">
            <span class="field-label">minSimilarity（0–1，可选）</span>
            <input
              v-model="retrieveForm.minSimilarity"
              class="input"
              type="number"
              min="0"
              max="1"
              step="0.01"
              placeholder="留空使用后端默认"
            />
          </label>
        </div>
        <div class="form-actions">
          <button type="submit" class="btn btn--primary" :disabled="memoryStore.retrieveLoading">
            {{ memoryStore.retrieveLoading ? '检索中…' : '统一检索' }}
          </button>
          <button
            type="button"
            class="btn"
            :disabled="memoryStore.retrieveLoading || !retrieval"
            @click="clearRetrievalResult"
          >
            清空结果
          </button>
        </div>
      </form>
      <div v-if="retrieveFormError" class="inline-warning">{{ retrieveFormError }}</div>
      <StatePanel
        v-if="memoryStore.retrieveError"
        compact
        :error="memoryStore.retrieveError"
        error-title="统一检索失败"
        :show-retry="false"
      />

      <template v-if="retrieval">
        <div class="chip-row">
          <span class="chip chip--mono">tenant {{ retrieval.tenantId }}</span>
          <span v-if="retrieval.classification" class="chip">密级 {{ retrieval.classification }}</span>
          <span class="chip chip--success">证据 {{ retrieval.count }}</span>
          <span class="chip">vector {{ retrieval.sources.vector }}</span>
          <span class="chip">graph {{ retrieval.sources.graph }}</span>
          <span class="chip">metric {{ retrieval.sources.metric }}</span>
        </div>
        <p class="panel-hint">检索问题：{{ retrieval.query }}</p>
        <div v-if="retrieval.evidence.length === 0" class="empty-hint">
          本次检索未返回任何证据，可放宽 minSimilarity 或调整问题表述
        </div>
        <div v-else class="forms-line">
          <div v-for="group in evidenceGroups" :key="group.key">
            <div class="sub-title">{{ group.label }}（{{ group.items.length }}）</div>
            <div v-if="group.items.length > 0" class="evidence-list">
              <article
                v-for="item in group.items"
                :key="item.evidenceId"
                class="evidence-card"
              >
                <div class="chip-row">
                  <span class="chip chip--mono">{{ item.evidenceId }}</span>
                  <span class="chip">{{ item.type }}</span>
                  <span v-if="item.source" class="chip">来源 {{ item.source }}</span>
                  <span
                    v-if="item.similarity !== undefined && item.similarity !== null"
                    class="chip chip--mono"
                  >
                    similarity {{ formatRatio(item.similarity) }}
                    （{{ formatScore(item.similarity) }}）
                  </span>
                  <span
                    v-if="item.confidence !== undefined && item.confidence !== null"
                    class="chip chip--mono"
                  >
                    confidence {{ formatScore(item.confidence) }}
                  </span>
                </div>
                <pre v-if="item.snippet" class="evidence-snippet">{{ item.snippet }}</pre>
                <div v-if="item.locator" class="panel-hint mono">locator: {{ item.locator }}</div>
                <JsonViewer
                  v-if="item.metadata && Object.keys(item.metadata).length > 0"
                  :value="item.metadata"
                  :max-height="160"
                  compact
                />
              </article>
            </div>
            <p v-else class="empty-hint">本次检索无该来源证据</p>
          </div>
        </div>
      </template>
      <p
        v-else-if="!memoryStore.retrieveLoading && !memoryStore.retrieveError"
        class="empty-hint"
      >
        输入问题后点击「统一检索」，结果将按向量 / 图谱 / 指标来源分组展示
      </p>
    </section>
  </section>
</template>

<style scoped>
.mk-panel {
  min-width: 0;
}

.layer-tabs {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.layer-tab {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 7px 12px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #ffffff;
  color: var(--harness-text);
  font-size: 13px;
  cursor: pointer;
}

.layer-tab:hover {
  border-color: #b8c2d3;
  background: #f8fafc;
}

.layer-tab.is-active {
  border-color: var(--harness-primary);
  background: #eff6ff;
  color: #1d4ed8;
  font-weight: 600;
}

.layer-count {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 22px;
  padding: 0 6px;
  border-radius: 999px;
  background: #e2e8f0;
  color: #334155;
  font-family: var(--harness-font-mono);
  font-size: 12px;
}

.layer-tab.is-active .layer-count {
  background: var(--harness-primary);
  color: #ffffff;
}

.content-box {
  margin: 0;
  padding: 10px 12px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #f8fafc;
  font-family: var(--harness-font-mono);
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
  max-height: 220px;
  overflow-y: auto;
}

.cleanup-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
}

.cleanup-session-input {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 6px;
}

.forms-line {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.evidence-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.evidence-card {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px 12px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #ffffff;
}

.evidence-snippet {
  margin: 0;
  padding: 8px 10px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #f8fafc;
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
}

.path-card {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 8px 10px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #f8fafc;
  font-size: 12px;
  line-height: 1.55;
  word-break: break-word;
}

.graph-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
</style>
