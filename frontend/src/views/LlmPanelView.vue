<script setup lang="ts">
/**
 * LLM 网关面板：
 * - Key 与路由视图：虚拟 Key 表格（掩码）、签发弹窗（明文仅展示一次并提示复制保存、可限制允许逻辑模型）、
 *   停用/启用、逻辑模型/后端与场景路由表（report-gen 场景映射与回退、语义缓存开关）与路由解释。
 * - 对话调试与运营：对话调试（逻辑模型/场景/消息，展示实际后端、sceneMatched、cacheHit、degraded、
 *   Token 与计量，连续两次相同请求可观察缓存命中与 savedTokens 增长）、缓存统计、
 *   RPM/Token 配额仪表与计量汇总/明细表。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import JsonViewer from '../components/common/JsonViewer.vue'
import KeyValueList from '../components/common/KeyValueList.vue'
import StatePanel from '../components/common/StatePanel.vue'
import StatusTag from '../components/common/StatusTag.vue'
import ModelPicker from '../components/ModelPicker.vue'
import { formatTimestamp, type KeyValueItem } from '../components/common/types'
import type {
  LlmBackendDto,
  LlmChatRequest,
  LlmChatResponse,
  LlmLogicalModelDto,
  LlmModelUsageDto,
} from '../api/types'
import type { LlmMeteringQuery } from '../api/console'
import { useLlmStore } from '../stores/llm'
import { useContextStore } from '../stores/context'
import { useModelConfigsStore } from '../stores/modelConfigs'

const llmStore = useLlmStore()
const contextStore = useContextStore()
const modelConfigsStore = useModelConfigsStore()

// ---------------------------------------------------------------------------
// 通用辅助
// ---------------------------------------------------------------------------

function formatNumber(value: number | undefined | null): string {
  if (value === undefined || value === null || Number.isNaN(value)) {
    return '-'
  }
  return new Intl.NumberFormat('zh-CN').format(value)
}

function formatCost(value: number | undefined | null): string {
  if (value === undefined || value === null || Number.isNaN(value)) {
    return '-'
  }
  if (value === 0) {
    return '0'
  }
  return value.toFixed(6)
}

function formatRatio(value: number | undefined | null): string {
  if (value === undefined || value === null || Number.isNaN(value)) {
    return '-'
  }
  return `${(value * 100).toFixed(2)}%`
}

function clampPercent(ratio: number | undefined | null): number {
  if (ratio === undefined || ratio === null || Number.isNaN(ratio)) {
    return 0
  }
  return Math.max(0, Math.min(100, ratio * 100))
}

function gaugeTone(ratio: number | undefined | null): string {
  if (ratio === undefined || ratio === null || Number.isNaN(ratio)) {
    return ''
  }
  if (ratio >= 0.9) {
    return 'is-danger'
  }
  if (ratio >= 0.7) {
    return 'is-warning'
  }
  return ''
}

function nonEmpty(value: string): string | undefined {
  const trimmed = value.trim()
  return trimmed ? trimmed : undefined
}

function truncate(text: string, max = 64): string {
  if (text.length <= max) {
    return text
  }
  return `${text.slice(0, max)}…`
}

function allowedModelLabel(model: string): string {
  return model === '*' ? '全部模型 (*)' : model
}

function backendDisplay(backendList: LlmBackendDto[], backendId?: string): string {
  if (!backendId) {
    return '-'
  }
  const found = backendList.find((item) => item.backendId === backendId)
  return found ? `${backendId}（${found.provider} · ${found.actualModel}）` : backendId
}

function backendItems(backend: LlmBackendDto | undefined): KeyValueItem[] {
  if (!backend) {
    return []
  }
  return [
    { label: 'backendId', value: backend.backendId, mono: true },
    { label: 'provider', value: backend.provider },
    { label: 'actualModel', value: backend.actualModel, mono: true },
    { label: 'baseUrl', value: backend.baseUrl ?? '-', mono: true },
    { label: 'maskedApiKey', value: backend.maskedApiKey ?? '-', mono: true },
    { label: '输入价格 / 1K', value: String(backend.inputPricePer1k) },
    { label: '输出价格 / 1K', value: String(backend.outputPricePer1k) },
  ]
}

// ---------------------------------------------------------------------------
// 逻辑模型与后端
// ---------------------------------------------------------------------------

const logicalModels = computed<LlmLogicalModelDto[]>(() => llmStore.models?.logicalModels ?? [])
const backends = computed<LlmBackendDto[]>(() => llmStore.models?.backends ?? [])
const modelNames = computed<string[]>(() => logicalModels.value.map((model) => model.logicalModel))

/** 场景下拉候选：来自所有逻辑模型的 sceneBackends 键，并始终包含 report-gen。 */
const sceneOptions = computed<string[]>(() => {
  const scenes = new Set<string>(['report-gen'])
  for (const model of logicalModels.value) {
    Object.keys(model.sceneBackends).forEach((scene) => scenes.add(scene))
  }
  return Array.from(scenes)
})

// ---------------------------------------------------------------------------
// 虚拟 Key 签发与停用/启用
// ---------------------------------------------------------------------------

const issueModalOpen = ref(false)
const issueAllowedModels = ref<string[]>([])
const copyFeedback = ref('')
let copyTimer: ReturnType<typeof setTimeout> | undefined

const issuedKey = computed(() => llmStore.issuedKey)

function openIssueModal(): void {
  copyFeedback.value = ''
  issueAllowedModels.value = []
  // 若上次签发未关闭则先清除旧明文，确保弹窗中只展示本次签发的 Key
  if (llmStore.issuedKey) {
    llmStore.clearIssuedKey()
  }
  issueModalOpen.value = true
}

async function submitIssue(): Promise<void> {
  copyFeedback.value = ''
  if (llmStore.issuedKey) {
    llmStore.clearIssuedKey()
  }
  const request = issueAllowedModels.value.length > 0
    ? { allowedLogicalModels: [...issueAllowedModels.value] }
    : {}
  await llmStore.issueKey(request)
}

async function copyIssuedKey(): Promise<void> {
  const key = llmStore.issuedKey
  if (!key) {
    return
  }
  try {
    if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
      await navigator.clipboard.writeText(key.apiKey)
      copyFeedback.value = '已复制明文 Key'
    } else {
      copyFeedback.value = '当前环境不支持自动复制，请手动选中明文复制'
    }
  } catch {
    copyFeedback.value = '复制失败，请手动选中明文复制'
  }
  if (copyTimer) {
    clearTimeout(copyTimer)
  }
  copyTimer = setTimeout(() => {
    copyFeedback.value = ''
  }, 3000)
}

function closeIssueModal(): void {
  if (llmStore.issuedKey) {
    llmStore.clearIssuedKey()
  }
  issueModalOpen.value = false
}

async function handleDisableKey(keyId: string): Promise<void> {
  await llmStore.disableKey(keyId)
}

async function handleEnableKey(keyId: string): Promise<void> {
  await llmStore.enableKey(keyId)
}

// ---------------------------------------------------------------------------
// 路由解释
// ---------------------------------------------------------------------------

const routeForm = reactive({
  logicalModel: '',
  scene: 'report-gen',
})
const routeFormError = ref('')
const routeExplanation = computed(() => llmStore.routeExplanation)

async function handleExplainRoute(): Promise<void> {
  routeFormError.value = ''
  const logicalModel = routeForm.logicalModel.trim()
  if (!logicalModel) {
    routeFormError.value = '请选择逻辑模型'
    return
  }
  const scene = nonEmpty(routeForm.scene)
  await llmStore.explainRoute({ logicalModel, ...(scene ? { scene } : {}) })
}

const routeBackendItems = computed<KeyValueItem[]>(() => backendItems(routeExplanation.value?.backend))
const routeFallbackItems = computed<KeyValueItem[]>(() => backendItems(routeExplanation.value?.fallbackBackend))
const routeSceneBackendItems = computed<KeyValueItem[]>(() => {
  const scenes = routeExplanation.value?.sceneBackends
  if (!scenes) {
    return []
  }
  return Object.entries(scenes).map(([scene, backendId]) => ({
    label: `场景 ${scene}`,
    value: backendDisplay(backends.value, backendId),
    mono: true,
  }))
})

// ---------------------------------------------------------------------------
// 对话调试
// ---------------------------------------------------------------------------

const chatForm = reactive({
  credentialMode: 'keyId' as 'keyId' | 'apiKey',
  keyId: '',
  apiKey: '',
  logicalModel: '',
  scene: '',
  systemPrompt: '',
  userMessage: '请用一句话介绍你能做什么。',
  temperature: '',
  maxTokens: '',
})
const chatFormError = ref('')
const selectedHistoryIndex = ref<number | null>(null)
const lastBuiltinLogicalModel = ref('')

/** 对话调试是否正在使用自定义模型（custom: 前缀）。 */
const isCustomLogicalModel = computed<boolean>(() => chatForm.logicalModel.trim().startsWith('custom:'))

/** 内置逻辑模型下拉绑定：选中自定义模型时显示占位项，选回内置模型时同步清空选择器覆盖。 */
const builtinModelSelection = computed<string>({
  get: () => (isCustomLogicalModel.value ? '' : chatForm.logicalModel),
  set: (value: string) => {
    const next = value.trim()
    if (!next || next.startsWith('custom:')) {
      return
    }
    chatForm.logicalModel = next
    lastBuiltinLogicalModel.value = next
    modelConfigsStore.selectModel(null)
  },
})

/** ModelPicker 双向绑定：选自定义模型时使用 custom:...，选平台默认时恢复原内置逻辑模型。 */
function handlePickerModelChange(next: string | null): void {
  chatFormError.value = ''
  const current = chatForm.logicalModel.trim()
  if (next) {
    if (current && !current.startsWith('custom:')) {
      lastBuiltinLogicalModel.value = current
    }
    chatForm.logicalModel = next
    return
  }
  if (current && !current.startsWith('custom:')) {
    return
  }
  const preferred = lastBuiltinLogicalModel.value
  chatForm.logicalModel =
    preferred && modelNames.value.includes(preferred) ? preferred : modelNames.value[0] ?? ''
}

const displayedChat = computed<LlmChatResponse | null>(() => {
  if (selectedHistoryIndex.value !== null) {
    return llmStore.chatHistory[selectedHistoryIndex.value] ?? null
  }
  return llmStore.chatResult
})

const chatHarnessItems = computed<KeyValueItem[]>(() => {
  const harness = displayedChat.value?.x_harness
  if (!harness) {
    return []
  }
  return [
    { label: '逻辑模型 logicalModel', value: harness.logicalModel, mono: true },
    { label: '场景 scene', value: harness.scene ?? '-' },
    { label: '场景命中 sceneMatched', value: harness.sceneMatched ? '是（命中场景映射）' : '否（回退默认路由）' },
    { label: '实际模型 actualModel', value: harness.actualModel ?? '-', mono: true },
    { label: '后端 backendId', value: harness.backendId ?? '-', mono: true },
    { label: '提供商 provider', value: harness.provider ?? '-' },
    { label: '缓存命中 cacheHit', value: harness.cacheHit ? '是' : '否' },
    { label: '降级 degraded', value: harness.degraded ? '是' : '否' },
    { label: '尝试次数 attempts', value: String(harness.attempts) },
    { label: '本次成本 cost', value: formatCost(harness.cost) },
    { label: '节省 Token savedTokens', value: harness.savedTokens === undefined ? '-' : formatNumber(harness.savedTokens) },
    { label: '链路 traceId', value: harness.traceId ?? '-', mono: true },
  ]
})

const chatUsageItems = computed<KeyValueItem[]>(() => {
  const usage = displayedChat.value?.usage
  if (!usage) {
    return []
  }
  return [
    { label: 'prompt_tokens', value: formatNumber(usage.prompt_tokens) },
    { label: 'completion_tokens', value: formatNumber(usage.completion_tokens) },
    { label: 'total_tokens', value: formatNumber(usage.total_tokens) },
  ]
})

async function handleSendChat(): Promise<void> {
  chatFormError.value = ''
  const logicalModel = chatForm.logicalModel.trim()
  if (!logicalModel) {
    chatFormError.value = '请选择逻辑模型'
    return
  }
  let keyId: string | undefined
  let apiKey: string | undefined
  if (chatForm.credentialMode === 'keyId') {
    keyId = chatForm.keyId.trim()
    if (!keyId) {
      chatFormError.value = '请选择虚拟 Key，或切换到明文 API Key 模式'
      return
    }
  } else {
    apiKey = chatForm.apiKey.trim()
    if (!apiKey) {
      chatFormError.value = '请填写明文 API Key'
      return
    }
  }
  const userMessage = chatForm.userMessage.trim()
  if (!userMessage) {
    chatFormError.value = '请填写用户消息内容'
    return
  }
  let temperature: number | undefined
  if (chatForm.temperature.trim()) {
    const parsed = Number(chatForm.temperature)
    if (!Number.isFinite(parsed) || parsed < 0 || parsed > 2) {
      chatFormError.value = 'temperature 必须为 0 到 2 之间的数字'
      return
    }
    temperature = parsed
  }
  let maxTokens: number | undefined
  if (chatForm.maxTokens.trim()) {
    const parsed = Number(chatForm.maxTokens)
    if (!Number.isInteger(parsed) || parsed <= 0) {
      chatFormError.value = 'maxTokens 必须为正整数'
      return
    }
    maxTokens = parsed
  }
  const scene = nonEmpty(chatForm.scene)
  const systemPrompt = nonEmpty(chatForm.systemPrompt)
  const messages = [
    ...(systemPrompt ? [{ role: 'system', content: systemPrompt }] : []),
    { role: 'user', content: userMessage },
  ]
  const request: LlmChatRequest = {
    ...(apiKey ? { apiKey } : {}),
    ...(keyId ? { keyId } : {}),
    logicalModel,
    ...(scene ? { scene } : {}),
    messages,
    ...(temperature !== undefined ? { temperature } : {}),
    ...(maxTokens !== undefined ? { maxTokens } : {}),
  }
  selectedHistoryIndex.value = null
  await llmStore.sendChat(request)
}

function selectHistory(index: number): void {
  selectedHistoryIndex.value = index
}

function handleClearChatHistory(): void {
  selectedHistoryIndex.value = null
  llmStore.clearChatHistory()
}

// ---------------------------------------------------------------------------
// 缓存统计 / 配额 / 计量
// ---------------------------------------------------------------------------

const cacheStats = computed(() => llmStore.cacheStats)
const quota = computed(() => llmStore.quota)
const metering = computed(() => llmStore.metering)

interface ModelUsageRow {
  model: string
  usage: LlmModelUsageDto
}

const modelUsageRows = computed<ModelUsageRow[]>(() => {
  const byModel = metering.value?.summary.byModel
  if (!byModel) {
    return []
  }
  return Object.entries(byModel)
    .map(([model, usage]) => ({ model, usage }))
    .sort((a, b) => b.usage.totalTokens - a.usage.totalTokens)
})

const meteringForm = reactive({
  from: '',
  to: '',
  model: '',
  limit: '50',
})
const meteringFormError = ref('')

function handleQueryMetering(): void {
  meteringFormError.value = ''
  const query: LlmMeteringQuery = {}
  const from = nonEmpty(meteringForm.from)
  const to = nonEmpty(meteringForm.to)
  const model = nonEmpty(meteringForm.model)
  if (from) {
    query.from = from
  }
  if (to) {
    query.to = to
  }
  if (model) {
    query.model = model
  }
  const limitText = meteringForm.limit.trim()
  if (limitText) {
    const parsed = Number(limitText)
    if (!Number.isInteger(parsed) || parsed < 1 || parsed > 500) {
      meteringFormError.value = 'limit 必须为 1 到 500 之间的整数'
      return
    }
    query.limit = parsed
  }
  void llmStore.loadMetering(query)
}

function resetMeteringQuery(): void {
  meteringForm.from = ''
  meteringForm.to = ''
  meteringForm.model = ''
  meteringForm.limit = '50'
  meteringFormError.value = ''
  void llmStore.loadMetering({})
}

// ---------------------------------------------------------------------------
// 初始化与刷新
// ---------------------------------------------------------------------------

function ensureDefaultSelections(): void {
  if (!routeForm.logicalModel && modelNames.value.length > 0) {
    routeForm.logicalModel = modelNames.value[0]
  }
  if (!chatForm.logicalModel && modelNames.value.length > 0) {
    chatForm.logicalModel = modelNames.value[0]
    lastBuiltinLogicalModel.value = modelNames.value[0]
  }
}

function ensureDefaultKeySelection(): void {
  if (chatForm.keyId && llmStore.keys.some((key) => key.keyId === chatForm.keyId)) {
    return
  }
  const enabled = llmStore.keys.find((key) => key.enabled)
  chatForm.keyId = enabled?.keyId ?? llmStore.keys[0]?.keyId ?? ''
}

async function loadAll(): Promise<void> {
  await Promise.all([
    llmStore.loadOverview(),
    llmStore.loadKeys(),
    llmStore.loadModels(),
    llmStore.loadCacheStats(),
    llmStore.loadQuota(),
    llmStore.loadMetering(),
  ])
  ensureDefaultSelections()
  ensureDefaultKeySelection()
}

onMounted(() => {
  void loadAll()
})

watch(
  () => contextStore.version,
  () => {
    void loadAll()
  },
)

onBeforeUnmount(() => {
  if (copyTimer) {
    clearTimeout(copyTimer)
  }
})
</script>

<template>
  <section class="console-panel llm-panel">
    <header class="view-header">
      <div>
        <h2>LLM 网关</h2>
        <p>
          管理虚拟 Key 的签发与启停，查看逻辑模型/后端与场景路由（report-gen 映射与回退）；通过对话调试验证路由与语义缓存，
          并观察缓存统计、RPM/Token 配额与计量汇总。
        </p>
      </div>
      <div class="view-actions">
        <button
          type="button"
          class="btn"
          :disabled="llmStore.loading"
          @click="loadAll"
        >
          {{ llmStore.loading ? '刷新中…' : '刷新 LLM 数据' }}
        </button>
      </div>
    </header>

    <datalist id="llm-scene-options">
      <option v-for="scene in sceneOptions" :key="scene" :value="scene"></option>
    </datalist>

    <!-- 概览 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>网关概览</h3>
          <span v-if="llmStore.overview" class="panel-hint">租户 {{ llmStore.overview.tenantId }}</span>
        </div>
      </header>
      <StatePanel
        :loading="llmStore.overviewLoading"
        :error="llmStore.overviewError"
        :empty="!llmStore.overview"
        loading-text="正在加载 LLM 概览…"
        empty-text="暂无 LLM 概览数据"
        @retry="llmStore.loadOverview()"
      >
        <div v-if="llmStore.overview" class="metric-grid">
          <div class="metric-card">
            <span class="metric-label">虚拟 Key</span>
            <span class="metric-value">{{ llmStore.overview.keyCount }}</span>
            <span class="metric-sub">启用中 {{ llmStore.overview.enabledKeyCount }} 个</span>
          </div>
          <div class="metric-card">
            <span class="metric-label">逻辑模型</span>
            <span class="metric-value">{{ llmStore.overview.logicalModelCount }}</span>
            <span class="metric-sub">后端 {{ llmStore.overview.backendCount }} 个</span>
          </div>
          <div class="metric-card">
            <span class="metric-label">语义缓存命中率</span>
            <span class="metric-value">{{ formatRatio(llmStore.overview.cache.hitRate) }}</span>
            <span class="metric-sub">
              命中 {{ llmStore.overview.cache.hits }} · 节省 Token
              {{ formatNumber(llmStore.overview.cache.savedTokens) }}
            </span>
          </div>
          <div class="metric-card">
            <span class="metric-label">今日调用</span>
            <span class="metric-value">{{ formatNumber(llmStore.overview.metering.calls) }}</span>
            <span class="metric-sub">缓存命中 {{ formatNumber(llmStore.overview.metering.cacheHits) }}</span>
          </div>
          <div class="metric-card">
            <span class="metric-label">今日 Token</span>
            <span class="metric-value">{{ formatNumber(llmStore.overview.metering.totalTokens) }}</span>
            <span class="metric-sub">
              节省 {{ formatNumber(llmStore.overview.metering.savedTokens) }} · 成本
              {{ formatCost(llmStore.overview.metering.totalCost) }}
            </span>
          </div>
          <div class="metric-card">
            <span class="metric-label">RPM / 月 Token 利用率</span>
            <span class="metric-value">{{ formatRatio(llmStore.overview.quota.rpmUtilization) }}</span>
            <span class="metric-sub">Token 利用率 {{ formatRatio(llmStore.overview.quota.tokenUtilization) }}</span>
          </div>
        </div>
      </StatePanel>
    </section>

    <!-- 虚拟 Key -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>虚拟 Key</h3>
          <span class="panel-hint">列表仅展示掩码；签发后的明文只在弹窗中出现一次</span>
        </div>
        <div class="panel-actions">
          <button type="button" class="btn btn--primary" @click="openIssueModal">签发虚拟 Key</button>
          <button type="button" class="btn btn--sm" :disabled="llmStore.keysLoading" @click="llmStore.loadKeys()">
            刷新
          </button>
        </div>
      </header>
      <StatePanel
        v-if="llmStore.keyToggleError"
        compact
        :error="llmStore.keyToggleError"
        error-title="停用/启用失败"
        :show-retry="false"
      />
      <StatePanel
        :loading="llmStore.keysLoading"
        :error="llmStore.keysError"
        :empty="llmStore.keys.length === 0"
        loading-text="正在加载虚拟 Key…"
        empty-text="当前租户暂无虚拟 Key，点击右上角「签发虚拟 Key」创建"
        @retry="llmStore.loadKeys()"
      >
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>Key ID</th>
                <th>掩码</th>
                <th>允许逻辑模型</th>
                <th>状态</th>
                <th>创建时间</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="key in llmStore.keys" :key="key.keyId">
                <td class="mono">{{ key.keyId }}</td>
                <td class="mono">{{ key.maskedKey }}</td>
                <td>
                  <div class="chip-row">
                    <span
                      v-for="model in key.allowedLogicalModels"
                      :key="`${key.keyId}-${model}`"
                      class="chip chip--mono"
                    >
                      {{ allowedModelLabel(model) }}
                    </span>
                  </div>
                </td>
                <td>
                  <StatusTag
                    :status="key.enabled ? 'enabled' : 'disabled'"
                    :label="key.enabled ? '启用中' : '已停用'"
                    :tone="key.enabled ? 'success' : 'neutral'"
                  />
                </td>
                <td>{{ formatTimestamp(key.createdAt) }}</td>
                <td>
                  <button
                    v-if="key.enabled"
                    type="button"
                    class="btn btn--sm btn--danger"
                    :disabled="llmStore.keyToggleLoading"
                    @click="handleDisableKey(key.keyId)"
                  >
                    停用
                  </button>
                  <button
                    v-else
                    type="button"
                    class="btn btn--sm"
                    :disabled="llmStore.keyToggleLoading"
                    @click="handleEnableKey(key.keyId)"
                  >
                    启用
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </StatePanel>
    </section>

    <!-- 逻辑模型 / 后端 与 路由解释 -->
    <div class="panel-grid">
      <div class="panel-column">
        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>逻辑模型与场景路由</h3>
              <span class="panel-hint">report-gen 等场景映射到指定后端，未命中时回退默认/回退后端</span>
            </div>
            <button type="button" class="btn btn--sm" :disabled="llmStore.modelsLoading" @click="llmStore.loadModels()">
              刷新模型
            </button>
          </header>
          <StatePanel
            :loading="llmStore.modelsLoading"
            :error="llmStore.modelsError"
            :empty="logicalModels.length === 0"
            loading-text="正在加载模型注册表…"
            empty-text="暂无逻辑模型定义"
            @retry="llmStore.loadModels()"
          >
            <div class="model-list">
              <article v-for="model in logicalModels" :key="model.logicalModel" class="model-card">
                <div class="model-card-head">
                  <div class="chip-row">
                    <strong class="mono">{{ model.logicalModel }}</strong>
                    <span class="chip chip--mono">默认后端 {{ model.defaultBackendId }}</span>
                  </div>
                  <StatusTag
                    :status="model.semanticCacheEnabled ? 'cache-enabled' : 'cache-disabled'"
                    :label="model.semanticCacheEnabled ? '语义缓存已启用' : '语义缓存未启用'"
                    :tone="model.semanticCacheEnabled ? 'success' : 'neutral'"
                    size="sm"
                  />
                </div>
                <div class="field-hint">
                  默认后端：{{ backendDisplay(backends, model.defaultBackendId) }}
                  <template v-if="model.fallbackBackendId">
                    · 回退后端：{{ backendDisplay(backends, model.fallbackBackendId) }}
                  </template>
                  <template v-else>· 未配置回退后端</template>
                </div>
                <div v-if="Object.keys(model.sceneBackends).length > 0" class="table-wrap">
                  <table class="data-table">
                    <thead>
                      <tr>
                        <th>场景 scene</th>
                        <th>目标后端 backendId</th>
                        <th>后端详情</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr
                        v-for="(backendId, scene) in model.sceneBackends"
                        :key="`${model.logicalModel}-${scene}`"
                      >
                        <td>
                          <span class="chip chip--mono">{{ scene }}</span>
                        </td>
                        <td class="mono">{{ backendId }}</td>
                        <td>{{ backendDisplay(backends, backendId) }}</td>
                      </tr>
                    </tbody>
                  </table>
                </div>
                <p v-else class="empty-hint">未配置场景路由映射，使用默认后端</p>
              </article>
            </div>
          </StatePanel>

          <hr class="divider" />
          <div class="sub-title">后端注册表</div>
          <StatePanel
            :loading="llmStore.modelsLoading"
            :error="llmStore.modelsError"
            :empty="backends.length === 0"
            loading-text="正在加载后端…"
            empty-text="暂无后端定义"
          >
            <div class="table-wrap">
              <table class="data-table">
                <thead>
                  <tr>
                    <th>backendId</th>
                    <th>provider</th>
                    <th>actualModel</th>
                    <th>掩码密钥</th>
                    <th>输入/输出价格 per 1K</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="backend in backends" :key="backend.backendId">
                    <td class="mono">{{ backend.backendId }}</td>
                    <td>{{ backend.provider }}</td>
                    <td class="mono">{{ backend.actualModel }}</td>
                    <td class="mono">{{ backend.maskedApiKey ?? '-' }}</td>
                    <td>{{ backend.inputPricePer1k }} / {{ backend.outputPricePer1k }}</td>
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
              <h3>路由解释</h3>
              <span class="panel-hint">调用 POST /api/console/llm/route/explain</span>
            </div>
          </header>
          <form class="chat-form" @submit.prevent="handleExplainRoute">
            <div class="field-grid">
              <label class="field">
                <span class="field-label">逻辑模型 logicalModel（必填）</span>
                <select v-model="routeForm.logicalModel" class="input">
                  <option value="" disabled>请选择逻辑模型</option>
                  <option v-for="name in modelNames" :key="name" :value="name">{{ name }}</option>
                </select>
              </label>
              <label class="field">
                <span class="field-label">场景 scene（可选）</span>
                <input
                  v-model="routeForm.scene"
                  class="input"
                  list="llm-scene-options"
                  spellcheck="false"
                  placeholder="如 report-gen，留空使用默认"
                />
              </label>
            </div>
            <div v-if="routeFormError" class="inline-warning">{{ routeFormError }}</div>
            <StatePanel
              v-if="llmStore.routeError"
              compact
              :error="llmStore.routeError"
              error-title="路由解释失败"
              :show-retry="false"
            />
            <div class="form-actions">
              <button type="submit" class="btn btn--primary" :disabled="llmStore.routeLoading">
                {{ llmStore.routeLoading ? '解释中…' : '解释路由' }}
              </button>
            </div>
          </form>

          <template v-if="routeExplanation">
            <hr class="divider" />
            <div class="chip-row">
              <span class="chip chip--mono">{{ routeExplanation.logicalModel }}</span>
              <span v-if="routeExplanation.scene" class="chip">场景 {{ routeExplanation.scene }}</span>
              <span
                :class="['chip', routeExplanation.sceneMatched ? 'chip--success' : 'chip--warning']"
              >
                {{ routeExplanation.sceneMatched ? '场景命中 sceneMatched' : '场景未命中（回退）' }}
              </span>
            </div>
            <div class="sub-title">命中后端</div>
            <KeyValueList
              v-if="routeBackendItems.length > 0"
              :items="routeBackendItems"
              :columns="1"
              empty-text="未返回后端信息"
            />
            <p v-else class="empty-hint">未返回后端信息</p>
            <template v-if="routeFallbackItems.length > 0">
              <div class="sub-title">回退后端 fallbackBackend</div>
              <KeyValueList :items="routeFallbackItems" :columns="1" />
            </template>
            <div class="sub-title">场景映射 sceneBackends</div>
            <KeyValueList
              v-if="routeSceneBackendItems.length > 0"
              :items="routeSceneBackendItems"
              :columns="1"
            />
            <p v-else class="empty-hint">该逻辑模型未配置场景映射</p>
            <JsonViewer :value="routeExplanation" title="路由解释原始响应" :max-height="220" />
          </template>
          <p v-else class="empty-hint">选择逻辑模型与场景后点击「解释路由」查看实际命中的后端。</p>
        </section>
      </div>
    </div>

    <!-- 对话调试 -->
    <div class="panel-grid">
      <div class="panel-column">
        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>对话调试</h3>
              <span class="panel-hint">连续发送两次相同内容：第二次应命中语义缓存（cacheHit=true）且 savedTokens 增长</span>
            </div>
          </header>
          <form class="chat-form" @submit.prevent="handleSendChat">
            <div class="field-grid">
              <label class="field">
                <span class="field-label">凭证来源</span>
                <select v-model="chatForm.credentialMode" class="input">
                  <option value="keyId">虚拟 Key（通过 keyId 引用）</option>
                  <option value="apiKey">明文 API Key</option>
                </select>
              </label>
              <label v-if="chatForm.credentialMode === 'keyId'" class="field">
                <span class="field-label">虚拟 Key（必填）</span>
                <select v-model="chatForm.keyId" class="input">
                  <option value="" disabled>请选择虚拟 Key</option>
                  <option v-for="key in llmStore.keys" :key="key.keyId" :value="key.keyId">
                    {{ key.keyId }} · {{ key.maskedKey }} · {{ key.enabled ? '启用' : '已停用' }}
                  </option>
                </select>
              </label>
              <label v-else class="field">
                <span class="field-label">明文 API Key（必填）</span>
                <input
                  v-model="chatForm.apiKey"
                  class="input"
                  type="password"
                  autocomplete="off"
                  spellcheck="false"
                  placeholder="签发时展示的明文 apiKey"
                />
              </label>
            </div>
            <div class="field-grid">
              <label class="field">
                <span class="field-label">逻辑模型 logicalModel（必填）</span>
                <select
                  v-model="builtinModelSelection"
                  class="input"
                  data-testid="llm-builtin-model-select"
                >
                  <option value="" disabled>
                    {{ isCustomLogicalModel ? '已选择自定义模型（见下方模型选择器）' : '请选择逻辑模型' }}
                  </option>
                  <option v-for="name in modelNames" :key="name" :value="name">{{ name }}</option>
                </select>
                <span v-if="isCustomLogicalModel" class="field-hint">
                  当前使用自定义模型 <code class="inline-code">{{ chatForm.logicalModel }}</code>；
                  选择内置逻辑模型或在右下角选择器切换「平台默认」可恢复。
                </span>
              </label>
              <label class="field">
                <span class="field-label">场景 scene（可选）</span>
                <input
                  v-model="chatForm.scene"
                  class="input"
                  list="llm-scene-options"
                  spellcheck="false"
                  placeholder="如 report-gen，留空使用默认"
                />
              </label>
            </div>
            <label class="field">
              <span class="field-label">系统提示 system（可选）</span>
              <textarea
                v-model="chatForm.systemPrompt"
                class="input textarea"
                rows="2"
                spellcheck="false"
                placeholder="作为 messages 第一条 system 消息发送"
              ></textarea>
            </label>
            <label class="field">
              <span class="field-label">用户消息 user（必填）</span>
              <textarea
                v-model="chatForm.userMessage"
                class="input textarea"
                rows="3"
                spellcheck="false"
                placeholder="输入要发送给模型的用户消息"
              ></textarea>
            </label>
            <div class="input-picker-row">
              <span class="field-hint">
                模型选择：选择自定义模型将覆盖上方内置逻辑模型；选择「平台默认」恢复。
              </span>
              <ModelPicker
                :model-value="chatForm.logicalModel"
                @update:model-value="handlePickerModelChange"
              />
            </div>
            <div class="field-grid">
              <label class="field">
                <span class="field-label">temperature（可选）</span>
                <input
                  v-model="chatForm.temperature"
                  class="input"
                  inputmode="decimal"
                  placeholder="默认 0.7（0~2）"
                />
              </label>
              <label class="field">
                <span class="field-label">maxTokens（可选）</span>
                <input
                  v-model="chatForm.maxTokens"
                  class="input"
                  inputmode="numeric"
                  placeholder="默认 1024"
                />
              </label>
            </div>
            <div v-if="chatFormError" class="inline-warning">{{ chatFormError }}</div>
            <StatePanel
              v-if="llmStore.chatError"
              compact
              :error="llmStore.chatError"
              error-title="对话请求失败"
              :show-retry="false"
            />
            <div class="form-actions">
              <button type="submit" class="btn btn--primary" :disabled="llmStore.chatLoading">
                {{ llmStore.chatLoading ? '发送中…' : '发送对话' }}
              </button>
              <span class="panel-hint">发送后自动刷新缓存统计、配额与计量</span>
            </div>
          </form>
        </section>
      </div>

      <div class="panel-column">
        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>对话结果</h3>
              <span class="panel-hint">展示实际后端、sceneMatched、cacheHit、degraded、Token 与计量</span>
            </div>
            <button
              type="button"
              class="btn btn--sm"
              :disabled="llmStore.chatHistory.length === 0"
              @click="handleClearChatHistory"
            >
              清空历史
            </button>
          </header>
          <template v-if="displayedChat">
            <div class="chip-row">
              <span class="chip chip--mono">
                {{ displayedChat.x_harness?.logicalModel ?? displayedChat.model ?? '未知模型' }}
              </span>
              <StatusTag
                :status="displayedChat.x_harness?.cacheHit ? 'cache-hit' : 'cache-miss'"
                :label="displayedChat.x_harness?.cacheHit ? '缓存命中 cacheHit' : '未命中缓存'"
                :tone="displayedChat.x_harness?.cacheHit ? 'success' : 'neutral'"
                size="sm"
              />
              <span v-if="displayedChat.x_harness?.degraded" class="chip chip--warning">降级 degraded</span>
              <span
                v-if="displayedChat.x_harness"
                :class="[
                  'chip',
                  displayedChat.x_harness.sceneMatched ? 'chip--success' : 'chip--warning',
                ]"
              >
                {{
                  displayedChat.x_harness.sceneMatched
                    ? '场景命中 sceneMatched'
                    : '场景未命中（回退默认路由）'
                }}
              </span>
              <span v-if="displayedChat.finishReason" class="chip">
                finishReason {{ displayedChat.finishReason }}
              </span>
            </div>
            <pre class="chat-content">{{ displayedChat.content }}</pre>
            <template v-if="chatHarnessItems.length > 0">
              <div class="sub-title">路由与执行（x_harness）</div>
              <KeyValueList :items="chatHarnessItems" :columns="2" />
            </template>
            <template v-if="chatUsageItems.length > 0">
              <div class="sub-title">Token 用量（usage）</div>
              <KeyValueList :items="chatUsageItems" :columns="3" />
            </template>
            <JsonViewer
              :value="displayedChat"
              title="完整响应 JSON（含 x_harness / metering）"
              :max-height="240"
            />
          </template>
          <p v-else class="empty-hint">填写左侧表单并点击「发送对话」，响应与实际路由信息将展示在此处。</p>

          <template v-if="llmStore.chatHistory.length > 0">
            <hr class="divider" />
            <div class="sub-title">最近发送（最新在前，点击切换查看）</div>
            <div class="list-stack">
              <button
                v-for="(item, index) in llmStore.chatHistory"
                :key="`${index}-${item.id ?? ''}`"
                type="button"
                class="list-item"
                :class="{ 'is-active': selectedHistoryIndex === index }"
                @click="selectHistory(index)"
              >
                <span class="list-item-head">
                  <StatusTag
                    :status="item.x_harness?.cacheHit ? 'cache-hit' : 'cache-miss'"
                    :label="item.x_harness?.cacheHit ? '缓存命中' : '未命中'"
                    :tone="item.x_harness?.cacheHit ? 'success' : 'neutral'"
                    size="sm"
                  />
                  <span class="chip chip--mono">
                    {{ item.x_harness?.logicalModel ?? item.model ?? '未知模型' }}
                  </span>
                  <span v-if="item.x_harness?.scene" class="chip">场景 {{ item.x_harness.scene }}</span>
                  <span v-if="item.x_harness?.degraded" class="chip chip--warning">降级</span>
                </span>
                <span class="list-item-sub">
                  实际模型 {{ item.x_harness?.actualModel ?? item.model ?? '-' }} · savedTokens
                  {{ formatNumber(item.x_harness?.savedTokens ?? 0) }} · 成本
                  {{ formatCost(item.x_harness?.cost) }}
                </span>
                <span class="list-item-sub">{{ truncate(item.content) }}</span>
              </button>
            </div>
          </template>
        </section>
      </div>
    </div>

    <!-- 缓存统计 与 配额仪表 -->
    <div class="panel-grid--even panel-grid">
      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>语义缓存统计</h3>
            <span class="panel-hint">连续发送相同对话后观察命中与节省 Token 增长</span>
          </div>
          <button
            type="button"
            class="btn btn--sm"
            :disabled="llmStore.cacheStatsLoading"
            @click="llmStore.loadCacheStats()"
          >
            刷新缓存统计
          </button>
        </header>
        <StatePanel
          :loading="llmStore.cacheStatsLoading"
          :error="llmStore.cacheStatsError"
          :empty="!cacheStats"
          loading-text="正在加载缓存统计…"
          empty-text="暂无缓存统计"
          @retry="llmStore.loadCacheStats()"
        >
          <div v-if="cacheStats" class="metric-grid">
            <div class="metric-card">
              <span class="metric-label">命中 hits</span>
              <span class="metric-value">{{ formatNumber(cacheStats.hits) }}</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">未命中 misses</span>
              <span class="metric-value">{{ formatNumber(cacheStats.misses) }}</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">写入 writes</span>
              <span class="metric-value">{{ formatNumber(cacheStats.writes) }}</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">节省调用 savedCalls</span>
              <span class="metric-value">{{ formatNumber(cacheStats.savedCalls) }}</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">节省 Token savedTokens</span>
              <span class="metric-value">{{ formatNumber(cacheStats.savedTokens) }}</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">命中率 hitRate</span>
              <span class="metric-value">{{ formatRatio(cacheStats.hitRate) }}</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">缓存条目 totalEntries</span>
              <span class="metric-value">{{ formatNumber(cacheStats.totalEntries) }}</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">相似度阈值 threshold</span>
              <span class="metric-value">{{ cacheStats.threshold }}</span>
            </div>
          </div>
        </StatePanel>
      </section>

      <section class="panel">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3>配额仪表</h3>
            <span class="panel-hint">RPM 与月度 Token 配额</span>
          </div>
          <button
            type="button"
            class="btn btn--sm"
            :disabled="llmStore.quotaLoading"
            @click="llmStore.loadQuota()"
          >
            刷新配额
          </button>
        </header>
        <StatePanel
          :loading="llmStore.quotaLoading"
          :error="llmStore.quotaError"
          :empty="!quota"
          loading-text="正在加载配额…"
          empty-text="暂无配额数据"
          @retry="llmStore.loadQuota()"
        >
          <template v-if="quota">
            <div class="gauge">
              <div class="gauge-head">
                <span>RPM 配额</span>
                <strong class="mono">{{ quota.rpmUsed }} / {{ quota.rpmLimit }}</strong>
              </div>
              <div class="gauge-track">
                <div
                  class="gauge-fill"
                  :class="gaugeTone(quota.rpmUtilization)"
                  :style="{ width: clampPercent(quota.rpmUtilization) + '%' }"
                ></div>
              </div>
              <span class="panel-hint">
                利用率 {{ formatRatio(quota.rpmUtilization) }} · 剩余 {{ formatNumber(quota.rpmRemaining) }} ·
                滑动窗口 {{ quota.windowMillis }} ms
              </span>
            </div>
            <div class="gauge">
              <div class="gauge-head">
                <span>月度 Token 配额</span>
                <strong class="mono">{{ formatNumber(quota.usedTokens) }} / {{ formatNumber(quota.monthlyTokenLimit) }}</strong>
              </div>
              <div class="gauge-track">
                <div
                  class="gauge-fill"
                  :class="gaugeTone(quota.tokenUtilization)"
                  :style="{ width: clampPercent(quota.tokenUtilization) + '%' }"
                ></div>
              </div>
              <span class="panel-hint">
                利用率 {{ formatRatio(quota.tokenUtilization) }} · 剩余
                {{ formatNumber(quota.monthlyTokensRemaining) }} Token · 租户 {{ quota.tenantId }}
              </span>
            </div>
            <div class="metric-grid">
              <div class="metric-card">
                <span class="metric-label">rpmRemaining</span>
                <span class="metric-value">{{ formatNumber(quota.rpmRemaining) }}</span>
              </div>
              <div class="metric-card">
                <span class="metric-label">monthlyTokensRemaining</span>
                <span class="metric-value">{{ formatNumber(quota.monthlyTokensRemaining) }}</span>
              </div>
            </div>
          </template>
        </StatePanel>
      </section>
    </div>

    <!-- 计量汇总与明细 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>计量汇总与明细</h3>
          <span class="panel-hint">
            记录总数 {{ formatNumber(metering?.totalRecords ?? 0) }}；from/to 支持 ISO-8601（如
            2026-01-01T00:00:00Z）
          </span>
        </div>
        <button
          type="button"
          class="btn btn--sm"
          :disabled="llmStore.meteringLoading"
          @click="llmStore.loadMetering()"
        >
          刷新计量
        </button>
      </header>

      <form class="toolbar" @submit.prevent="handleQueryMetering">
        <label class="field">
          <span class="field-label">起始时间 from（可选）</span>
          <input v-model="meteringForm.from" class="input" spellcheck="false" placeholder="如 2026-01-01T00:00:00Z" />
        </label>
        <label class="field">
          <span class="field-label">结束时间 to（可选）</span>
          <input v-model="meteringForm.to" class="input" spellcheck="false" placeholder="如 2026-12-31T23:59:59Z" />
        </label>
        <label class="field">
          <span class="field-label">逻辑模型 model（可选）</span>
          <input v-model="meteringForm.model" class="input" list="llm-model-options" spellcheck="false" placeholder="留空查询全部模型" />
        </label>
        <label class="field">
          <span class="field-label">返回条数 limit（1~500）</span>
          <input v-model="meteringForm.limit" class="input" inputmode="numeric" placeholder="默认 50" />
        </label>
        <div class="form-actions">
          <button type="submit" class="btn btn--primary" :disabled="llmStore.meteringLoading">
            {{ llmStore.meteringLoading ? '查询中…' : '查询计量' }}
          </button>
          <button type="button" class="btn" :disabled="llmStore.meteringLoading" @click="resetMeteringQuery">
            重置查询
          </button>
        </div>
      </form>
      <datalist id="llm-model-options">
        <option v-for="name in modelNames" :key="name" :value="name"></option>
      </datalist>
      <div v-if="meteringFormError" class="inline-warning">{{ meteringFormError }}</div>
      <StatePanel
        v-if="llmStore.meteringError"
        compact
        :error="llmStore.meteringError"
        error-title="计量查询失败"
        :show-retry="false"
      />

      <StatePanel
        :loading="llmStore.meteringLoading"
        :empty="!metering"
        loading-text="正在加载计量数据…"
        empty-text="暂无计量数据"
        @retry="llmStore.loadMetering()"
      >
        <template v-if="metering">
          <div class="metric-grid">
            <div class="metric-card">
              <span class="metric-label">调用次数 calls</span>
              <span class="metric-value">{{ formatNumber(metering.summary.calls) }}</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">缓存命中 cacheHits</span>
              <span class="metric-value">{{ formatNumber(metering.summary.cacheHits) }}</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">输入 Tokens</span>
              <span class="metric-value">{{ formatNumber(metering.summary.inputTokens) }}</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">输出 Tokens</span>
              <span class="metric-value">{{ formatNumber(metering.summary.outputTokens) }}</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">总 Tokens</span>
              <span class="metric-value">{{ formatNumber(metering.summary.totalTokens) }}</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">节省 Tokens savedTokens</span>
              <span class="metric-value">{{ formatNumber(metering.summary.savedTokens) }}</span>
            </div>
            <div class="metric-card">
              <span class="metric-label">总成本 totalCost</span>
              <span class="metric-value">{{ formatCost(metering.summary.totalCost) }}</span>
            </div>
          </div>

          <div class="sub-title">按逻辑模型聚合（summary.byModel）</div>
          <div v-if="modelUsageRows.length > 0" class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>逻辑模型</th>
                  <th>调用次数</th>
                  <th>缓存命中</th>
                  <th>输入 Tokens</th>
                  <th>输出 Tokens</th>
                  <th>总 Tokens</th>
                  <th>成本</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in modelUsageRows" :key="row.model">
                  <td class="mono">{{ row.model }}</td>
                  <td>{{ formatNumber(row.usage.calls) }}</td>
                  <td>{{ formatNumber(row.usage.cacheHits) }}</td>
                  <td>{{ formatNumber(row.usage.inputTokens) }}</td>
                  <td>{{ formatNumber(row.usage.outputTokens) }}</td>
                  <td>{{ formatNumber(row.usage.totalTokens) }}</td>
                  <td>{{ formatCost(row.usage.cost) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="empty-hint">当前查询范围内没有按模型聚合的用量数据。</p>

          <div class="sub-title">
            计量明细（{{ formatNumber(metering.records.length) }} 条，按时间倒序）
          </div>
          <div v-if="metering.records.length > 0" class="table-wrap scroll-box">
            <table class="data-table">
              <thead>
                <tr>
                  <th>时间</th>
                  <th>逻辑模型</th>
                  <th>实际模型 / 后端</th>
                  <th>输入/输出/总计 Tokens</th>
                  <th>缓存命中</th>
                  <th>节省 Tokens</th>
                  <th>降级</th>
                  <th>成本</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="record in metering.records" :key="record.id">
                  <td>{{ formatTimestamp(record.timestamp) }}</td>
                  <td class="mono">{{ record.logicalModel }}</td>
                  <td>
                    <div class="chip-row">
                      <span class="chip chip--mono">{{ record.actualModel ?? '-' }}</span>
                      <span v-if="record.backendId" class="chip chip--mono">{{ record.backendId }}</span>
                    </div>
                  </td>
                  <td>{{ formatNumber(record.inputTokens) }} / {{ formatNumber(record.outputTokens) }} / {{ formatNumber(record.totalTokens) }}</td>
                  <td>
                    <StatusTag
                      :status="record.cacheHit ? 'cache-hit' : 'cache-miss'"
                      :label="record.cacheHit ? '命中' : '未命中'"
                      :tone="record.cacheHit ? 'success' : 'neutral'"
                      size="sm"
                    />
                  </td>
                  <td>{{ formatNumber(record.savedTokens) }}</td>
                  <td>
                    <StatusTag
                      :status="record.degraded ? 'degraded' : 'normal'"
                      :label="record.degraded ? '降级' : '正常'"
                      :tone="record.degraded ? 'warning' : 'neutral'"
                      size="sm"
                    />
                  </td>
                  <td>{{ formatCost(record.cost) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="empty-hint">当前查询条件下暂无计量记录。</p>
        </template>
      </StatePanel>
    </section>

    <!-- 签发虚拟 Key 弹窗 -->
    <div
      v-if="issueModalOpen"
      class="modal-overlay"
      role="dialog"
      aria-modal="true"
      aria-labelledby="llm-issue-title"
      @click.self="closeIssueModal"
    >
      <div class="modal-card">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3 id="llm-issue-title">签发虚拟 Key</h3>
            <span v-if="!issuedKey" class="panel-hint">明文仅展示一次</span>
          </div>
          <button type="button" class="btn btn--sm btn--ghost" @click="closeIssueModal">关闭</button>
        </header>

        <template v-if="issuedKey">
          <div class="secret-box">
            <div class="chip-row">
              <strong class="chip chip--warning">明文仅展示一次，请立即保存</strong>
              <span class="chip chip--mono">keyId {{ issuedKey.keyId }}</span>
              <span class="chip chip--mono">掩码 {{ issuedKey.maskedKey }}</span>
            </div>
            <p class="field-hint">
              明文 API Key 只在本次弹窗中展示；关闭弹窗后将清除内存中的明文，之后列表中仅能看到掩码。
              请复制并妥善保存到安全位置。
            </p>
            <div class="secret-value">{{ issuedKey.apiKey }}</div>
            <div class="chip-row">
              <span class="chip chip--mono">租户 {{ issuedKey.tenantId }}</span>
              <span
                v-for="model in issuedKey.allowedLogicalModels"
                :key="`issued-${model}`"
                class="chip chip--mono"
              >
                允许模型 {{ allowedModelLabel(model) }}
              </span>
              <span v-if="issuedKey.createdAt" class="chip">创建 {{ formatTimestamp(issuedKey.createdAt) }}</span>
            </div>
            <p v-if="issuedKey.notice" class="field-hint">{{ issuedKey.notice }}</p>
            <div class="form-actions">
              <button type="button" class="btn btn--primary" @click="copyIssuedKey">
                {{ copyFeedback || '复制明文 Key' }}
              </button>
              <button type="button" class="btn" @click="closeIssueModal">我已保存，关闭弹窗</button>
            </div>
          </div>
        </template>

        <template v-else>
          <p class="panel-hint">
            选择允许访问的逻辑模型（不勾选表示允许全部模型 <code class="inline-code">*</code>）；
            确认签发后明文只在弹窗中出现一次，请勿遗漏保存。
          </p>
          <StatePanel
            :empty="logicalModels.length === 0"
            empty-text="暂无可选逻辑模型，可先刷新模型数据"
          >
            <div class="checkbox-row issue-model-list">
              <label v-for="model in logicalModels" :key="`issue-${model.logicalModel}`" class="checkbox-field">
                <input v-model="issueAllowedModels" type="checkbox" :value="model.logicalModel" />
                <span class="mono">{{ model.logicalModel }}</span>
              </label>
            </div>
          </StatePanel>
          <p class="field-hint">
            当前选择：
            {{ issueAllowedModels.length > 0 ? issueAllowedModels.join('、') : '全部模型 (*)' }}
          </p>
          <StatePanel
            v-if="llmStore.issueKeyError"
            compact
            :error="llmStore.issueKeyError"
            error-title="签发失败"
            :show-retry="false"
          />
          <div class="form-actions">
            <button
              type="button"
              class="btn btn--primary"
              :disabled="llmStore.issueKeyLoading"
              @click="submitIssue"
            >
              {{ llmStore.issueKeyLoading ? '签发中…' : '确认签发' }}
            </button>
            <button
              type="button"
              class="btn"
              :disabled="llmStore.issueKeyLoading"
              @click="closeIssueModal"
            >
              取消
            </button>
          </div>
        </template>
      </div>
    </div>
  </section>
</template>

<style scoped>
.llm-panel {
  min-width: 0;
}

.modal-overlay {
  position: fixed;
  inset: 0;
  z-index: 60;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background: rgba(15, 23, 42, 0.45);
}

.modal-card {
  display: flex;
  flex-direction: column;
  gap: 12px;
  width: min(580px, 100%);
  max-height: 86vh;
  overflow-y: auto;
  padding: 18px;
  border: 1px solid var(--harness-border);
  border-radius: var(--harness-radius);
  background: var(--harness-surface);
  box-shadow: 0 20px 45px rgba(15, 23, 42, 0.25);
}

.issue-model-list {
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
}

.model-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.model-card {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #ffffff;
}

.model-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.chat-form {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.input-picker-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.chat-content {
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
  max-height: 260px;
  overflow-y: auto;
}

.gauge {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.gauge-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 13px;
  color: var(--harness-text);
}

.gauge-track {
  height: 10px;
  border-radius: 999px;
  background: #e2e8f0;
  overflow: hidden;
}

.gauge-fill {
  height: 100%;
  border-radius: 999px;
  background: var(--harness-primary);
  transition: width 0.2s ease;
}

.gauge-fill.is-warning {
  background: #d97706;
}

.gauge-fill.is-danger {
  background: var(--harness-danger);
}
</style>
