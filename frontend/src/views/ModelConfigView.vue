<script setup lang="ts">
/**
 * 大模型配置管理页（入口 /models）：
 * - 管理当前租户的自定义大模型配置：列表表格（掩码 API Key、状态、逻辑模型 ID 可复制）、
 *   新建/编辑弹窗（Provider 预设切换联动默认 baseUrl、openai-compatible 必填 baseUrl、
 *   编辑留空保留原 API Key）、测试连接、启停与删除二次确认；
 * - API Key 仅保存在表单响应式状态，提交/关闭即清空，不写入 localStorage、URL 或日志；
 * - 顶部「平台默认调用模式」设置区：分段切换 stub / openai-compatible，远端模式仅允许选择
 *   已启用且 provider 非 local-stub 的配置，无可用配置时禁用保存并引导新建；保存调用
 *   updateLlmMode 并刷新 store，后端自动回退时提示并重新 loadMode()。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import StatePanel from '../components/common/StatePanel.vue'
import StatusTag from '../components/common/StatusTag.vue'
import { formatTimestamp } from '../components/common/types'
import {
  createModelConfig,
  deleteModelConfig,
  disableModelConfig,
  enableModelConfig,
  testModelConfig,
  updateModelConfig,
} from '../api/console'
import { normalizeApiError, type HarnessApiError } from '../api/http'
import type {
  LlmCallMode,
  LlmModePayload,
  ModelConfig,
  ModelConfigPayload,
  ModelConfigTestResult,
} from '../api/types'
import { useContextStore } from '../stores/context'
import { useModelConfigsStore } from '../stores/modelConfigs'

const modelConfigsStore = useModelConfigsStore()
const contextStore = useContextStore()

// ---------------------------------------------------------------------------
// Provider 预设
// ---------------------------------------------------------------------------

interface ProviderPreset {
  value: string
  label: string
  /** 空字符串表示该 Provider 必须由用户显式填写 Base URL。 */
  defaultBaseUrl: string
  modelPlaceholder: string
}

const PROVIDER_PRESETS: ProviderPreset[] = [
  {
    value: 'deepseek',
    label: 'DeepSeek',
    defaultBaseUrl: 'https://api.deepseek.com/v1',
    modelPlaceholder: 'deepseek-chat',
  },
  {
    value: 'qwen',
    label: '通义千问（Qwen）',
    defaultBaseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1',
    modelPlaceholder: 'qwen-plus',
  },
  {
    value: 'openai-compatible',
    label: 'OpenAI 兼容（自定义 Base URL）',
    defaultBaseUrl: '',
    modelPlaceholder: '例如 gpt-4o-mini',
  },
  {
    value: 'sglang-triton',
    label: 'SGLang / Triton',
    defaultBaseUrl: 'http://localhost:8000/v1',
    modelPlaceholder: '例如 qwen2.5-7b-instruct',
  },
  {
    value: 'local-stub',
    label: '本地确定性桩（local-stub，免 Key）',
    defaultBaseUrl: 'stub://local',
    modelPlaceholder: 'local-stub',
  },
]

function providerPreset(value: string): ProviderPreset | undefined {
  return PROVIDER_PRESETS.find((preset) => preset.value === value)
}

function providerLabel(value: string): string {
  return providerPreset(value)?.label ?? value
}

// ---------------------------------------------------------------------------
// 页面级提示、复制与刷新
// ---------------------------------------------------------------------------

const pageFeedback = ref('')
let pageFeedbackTimer: ReturnType<typeof setTimeout> | undefined

function setPageFeedback(text: string): void {
  pageFeedback.value = text
  if (pageFeedbackTimer) {
    clearTimeout(pageFeedbackTimer)
  }
  pageFeedbackTimer = setTimeout(() => {
    pageFeedback.value = ''
  }, 4000)
}

const copyFeedback = reactive<Record<string, string>>({})
const copyTimers = new Map<string, ReturnType<typeof setTimeout>>()

function setCopyFeedback(configId: string, text: string): void {
  copyFeedback[configId] = text
  const existing = copyTimers.get(configId)
  if (existing) {
    clearTimeout(existing)
  }
  copyTimers.set(
    configId,
    setTimeout(() => {
      delete copyFeedback[configId]
      copyTimers.delete(configId)
    }, 2500),
  )
}

/** 复制逻辑模型 ID；不支持的浏览器环境提示手动选中复制。 */
async function copyLogicalModelId(config: ModelConfig): Promise<void> {
  const id = config.logicalModelId
  try {
    if (
      typeof navigator !== 'undefined' &&
      navigator.clipboard &&
      typeof navigator.clipboard.writeText === 'function'
    ) {
      await navigator.clipboard.writeText(id)
      setCopyFeedback(config.configId, '已复制')
    } else {
      setCopyFeedback(config.configId, '请手动复制')
    }
  } catch {
    setCopyFeedback(config.configId, '复制失败')
  }
}

async function handleRefresh(): Promise<void> {
  pageFeedback.value = ''
  modeFeedback.value = ''
  modelConfigsStore.clearModeError()
  await Promise.all([modelConfigsStore.refresh(), modelConfigsStore.loadMode()])
}

// ---------------------------------------------------------------------------
// 新建 / 编辑弹窗
// ---------------------------------------------------------------------------

interface ModelConfigFormState {
  name: string
  provider: string
  baseUrl: string
  model: string
  apiKey: string
  enabled: boolean
}

const formModalOpen = ref(false)
const editingConfig = ref<ModelConfig | null>(null)
const previousProvider = ref('')
const form = reactive<ModelConfigFormState>({
  name: '',
  provider: 'deepseek',
  baseUrl: '',
  model: '',
  apiKey: '',
  enabled: true,
})
const formValidationError = ref('')
const formServerError = ref<HarnessApiError | null>(null)
const submitting = ref(false)

const isEditing = computed(() => editingConfig.value !== null)

/** Provider 下拉候选：兼容编辑历史配置时出现未知 provider 的场景。 */
const providerOptions = computed<ProviderPreset[]>(() => {
  if (PROVIDER_PRESETS.some((preset) => preset.value === form.provider)) {
    return PROVIDER_PRESETS
  }
  return [
    ...PROVIDER_PRESETS,
    {
      value: form.provider,
      label: form.provider,
      defaultBaseUrl: '',
      modelPlaceholder: '模型名称',
    },
  ]
})

const formPreset = computed(() => providerPreset(form.provider))
const modelPlaceholder = computed(() => formPreset.value?.modelPlaceholder ?? '模型名称')
const baseUrlPlaceholder = computed(
  () => formPreset.value?.defaultBaseUrl || 'https://example.com/v1',
)
const apiKeyRequired = computed(
  () => form.provider !== 'local-stub' && (!isEditing.value || !editingConfig.value?.hasApiKey),
)

const apiKeyPlaceholder = computed(() => {
  const editing = editingConfig.value
  if (editing) {
    return editing.hasApiKey && editing.maskedApiKey ? editing.maskedApiKey : '未设置'
  }
  if (form.provider === 'local-stub') {
    return 'local-stub 无需填写 API Key'
  }
  return '输入 API Key（仅提交，不回显）'
})

const apiKeyHint = computed(() => {
  if (editingConfig.value) {
    return '留空保留原 API Key，填写则覆盖原值；API Key 只写入不回显，提交后立即从表单清除。'
  }
  if (form.provider === 'local-stub') {
    return 'local-stub 为本地确定性桩，无需 API Key。'
  }
  return 'API Key 仅保存在本次表单中，提交后立即清除，不写入浏览器存储或 URL。'
})

function openCreateModal(): void {
  const preset = PROVIDER_PRESETS[0]
  editingConfig.value = null
  previousProvider.value = preset.value
  form.name = ''
  form.provider = preset.value
  form.baseUrl = preset.defaultBaseUrl
  form.model = ''
  form.apiKey = ''
  form.enabled = true
  formValidationError.value = ''
  formServerError.value = null
  formModalOpen.value = true
}

function openEditModal(config: ModelConfig): void {
  editingConfig.value = config
  previousProvider.value = config.provider
  form.name = config.name
  form.provider = config.provider
  form.baseUrl = config.baseUrl ?? ''
  form.model = config.model
  form.apiKey = ''
  form.enabled = config.enabled
  formValidationError.value = ''
  formServerError.value = null
  formModalOpen.value = true
}

/** 切换 Provider：baseUrl 为空或仍等于上一预设默认值时联动填充新预设默认 baseUrl。 */
function handleProviderChange(event: Event): void {
  const nextProvider = (event.target as HTMLSelectElement).value
  const nextDefault = providerPreset(nextProvider)?.defaultBaseUrl ?? ''
  const prevDefault = providerPreset(previousProvider.value)?.defaultBaseUrl ?? ''
  const current = form.baseUrl.trim()
  if (!current || current === prevDefault) {
    form.baseUrl = nextDefault
  }
  form.provider = nextProvider
  previousProvider.value = nextProvider
  formValidationError.value = ''
}

function clearFormSecret(): void {
  form.apiKey = ''
}

function closeFormModal(): void {
  if (submitting.value) {
    return
  }
  clearFormSecret()
  formModalOpen.value = false
  editingConfig.value = null
  previousProvider.value = ''
  formValidationError.value = ''
  formServerError.value = null
}

async function submitForm(): Promise<void> {
  if (submitting.value) {
    return
  }
  formValidationError.value = ''
  formServerError.value = null

  const name = form.name.trim()
  const provider = form.provider
  const baseUrl = form.baseUrl.trim()
  const model = form.model.trim()
  const apiKey = form.apiKey.trim()
  const editing = editingConfig.value

  if (!name) {
    formValidationError.value = '请填写配置名称'
    return
  }
  if (!provider) {
    formValidationError.value = '请选择 Provider'
    return
  }
  if (provider === 'openai-compatible' && !baseUrl) {
    formValidationError.value = 'openai-compatible 必须提供 Base URL'
    return
  }
  if (provider !== 'local-stub' && baseUrl && !/^https?:\/\//i.test(baseUrl)) {
    formValidationError.value = 'Base URL 必须以 http:// 或 https:// 开头'
    return
  }
  if (!model) {
    formValidationError.value = '请填写模型名称'
    return
  }
  if (!editing && provider !== 'local-stub' && !apiKey) {
    formValidationError.value = '非 local-stub 配置必须填写 API Key'
    return
  }
  if (editing && provider !== 'local-stub' && !editing.hasApiKey && !apiKey) {
    formValidationError.value = '当前配置未设置 API Key，请填写新的 API Key'
    return
  }

  const payload: ModelConfigPayload = {
    name,
    provider,
    model,
    enabled: form.enabled,
  }
  if (baseUrl) {
    payload.baseUrl = baseUrl
  }
  // 编辑且 apiKey 为空时不携带 apiKey，由后端保留原值
  if (apiKey) {
    payload.apiKey = apiKey
  }
  // 提交即从表单响应式状态清除明文 API Key，失败重试需重新输入
  clearFormSecret()

  submitting.value = true
  try {
    const saved = editing
      ? await updateModelConfig(editing.configId, payload)
      : await createModelConfig(payload)
    const successText = editing
      ? `已更新配置「${saved.name}」`
      : `已创建配置「${saved.name}」`
    formModalOpen.value = false
    editingConfig.value = null
    previousProvider.value = ''
    await Promise.all([modelConfigsStore.refresh(), modelConfigsStore.loadMode()])
    setPageFeedback(successText)
  } catch (caught) {
    formServerError.value = normalizeApiError(caught)
  } finally {
    submitting.value = false
  }
}

// ---------------------------------------------------------------------------
// 行操作：测试连接、启用/停用、删除二次确认
// ---------------------------------------------------------------------------

type RowAction = 'toggle' | 'delete' | 'test'

interface RowTestState {
  loading: boolean
  result: ModelConfigTestResult | null
  error: HarnessApiError | null
}

const rowBusy = reactive<Record<string, RowAction | undefined>>({})
const rowActionError = reactive<Record<string, HarnessApiError | undefined>>({})
const rowTests = reactive<Record<string, RowTestState | undefined>>({})

function isRowBusy(configId: string): boolean {
  return Boolean(rowBusy[configId])
}

function testLoadingOf(configId: string): boolean {
  return Boolean(rowTests[configId]?.loading)
}

function testResultOf(configId: string): ModelConfigTestResult | null {
  return rowTests[configId]?.result ?? null
}

function testErrorOf(configId: string): HarnessApiError | null {
  return rowTests[configId]?.error ?? null
}

function actionErrorOf(configId: string): HarnessApiError | null {
  return rowActionError[configId] ?? null
}

function hasRowDetail(configId: string): boolean {
  return Boolean(rowTests[configId]) || Boolean(rowActionError[configId])
}

async function handleTest(config: ModelConfig): Promise<void> {
  if (rowBusy[config.configId]) {
    return
  }
  rowBusy[config.configId] = 'test'
  delete rowActionError[config.configId]
  rowTests[config.configId] = { loading: true, result: null, error: null }
  try {
    const result = await testModelConfig(config.configId)
    rowTests[config.configId] = { loading: false, result, error: null }
  } catch (caught) {
    rowTests[config.configId] = {
      loading: false,
      result: null,
      error: normalizeApiError(caught),
    }
  } finally {
    delete rowBusy[config.configId]
  }
}

async function handleToggle(config: ModelConfig): Promise<void> {
  if (rowBusy[config.configId]) {
    return
  }
  rowBusy[config.configId] = 'toggle'
  delete rowActionError[config.configId]
  try {
    if (config.enabled) {
      await disableModelConfig(config.configId)
    } else {
      await enableModelConfig(config.configId)
    }
    await Promise.all([modelConfigsStore.refresh(), modelConfigsStore.loadMode()])
    setPageFeedback(config.enabled ? `已停用「${config.name}」` : `已启用「${config.name}」`)
  } catch (caught) {
    rowActionError[config.configId] = normalizeApiError(caught)
  } finally {
    delete rowBusy[config.configId]
  }
}

const deleteTarget = ref<ModelConfig | null>(null)
const deleteSubmitting = ref(false)
const deleteError = ref<HarnessApiError | null>(null)

function openDeleteConfirm(config: ModelConfig): void {
  deleteTarget.value = config
  deleteError.value = null
}

function closeDeleteConfirm(): void {
  if (deleteSubmitting.value) {
    return
  }
  deleteTarget.value = null
  deleteError.value = null
}

async function confirmDelete(): Promise<void> {
  const target = deleteTarget.value
  if (!target || deleteSubmitting.value) {
    return
  }
  deleteSubmitting.value = true
  deleteError.value = null
  try {
    await deleteModelConfig(target.configId)
    deleteTarget.value = null
    await Promise.all([modelConfigsStore.refresh(), modelConfigsStore.loadMode()])
    setPageFeedback(`已删除配置「${target.name}」`)
  } catch (caught) {
    deleteError.value = normalizeApiError(caught)
  } finally {
    deleteSubmitting.value = false
  }
}

// ---------------------------------------------------------------------------
// 平台默认调用模式设置区
// ---------------------------------------------------------------------------

const modeDraft = ref<LlmCallMode>('stub')
const modeConfigDraft = ref('')
const modeDirty = ref(false)
const modeFeedback = ref('')
let modeFeedbackTimer: ReturnType<typeof setTimeout> | undefined

function setModeFeedback(text: string): void {
  modeFeedback.value = text
  if (modeFeedbackTimer) {
    clearTimeout(modeFeedbackTimer)
  }
  modeFeedbackTimer = setTimeout(() => {
    modeFeedback.value = ''
  }, 4000)
}

function modeLabel(mode: LlmCallMode): string {
  return mode === 'stub' ? 'stub（本地确定性桩）' : 'openai-compatible（平台默认远端模型）'
}

const remoteCapableItems = computed<ModelConfig[]>(() => modelConfigsStore.remoteCapableItems)

const modeConfigValid = computed(() =>
  remoteCapableItems.value.some((item) => item.configId === modeConfigDraft.value),
)

const modeSaveDisabled = computed(
  () =>
    modelConfigsStore.modeSaving ||
    (modeDraft.value === 'openai-compatible' && !modeConfigValid.value),
)

const modeSaveHint = computed(() => {
  if (modeDraft.value !== 'openai-compatible') {
    return ''
  }
  if (remoteCapableItems.value.length === 0) {
    return '请先创建并启用非本地桩配置'
  }
  if (!modeConfigValid.value) {
    return '请选择平台默认调用的远端模型配置'
  }
  return ''
})

const currentModeLabel = computed(() => {
  const setting = modelConfigsStore.modeSetting
  if (!setting) {
    return modelConfigsStore.modeLoading ? '加载中…' : '未配置'
  }
  return modeLabel(setting.mode)
})

// 未修改草稿时随 store 同步当前持久化的模式与所选远端配置
watch(
  () => modelConfigsStore.modeSetting,
  (setting) => {
    if (!setting || modeDirty.value) {
      return
    }
    modeDraft.value = setting.mode
    modeConfigDraft.value = setting.platformModelConfigId ?? ''
  },
  { immediate: true },
)

function markModeDirty(): void {
  modeDirty.value = true
  modelConfigsStore.clearModeError()
}

function selectModeDraft(next: LlmCallMode): void {
  if (modelConfigsStore.modeSaving) {
    return
  }
  modeFeedback.value = ''
  modelConfigsStore.clearModeError()
  if (next === modeDraft.value) {
    return
  }
  modeDirty.value = true
  modeDraft.value = next
  if (next === 'openai-compatible' && !modeConfigValid.value) {
    const current = modelConfigsStore.modeSetting?.platformModelConfigId ?? ''
    const preferred =
      remoteCapableItems.value.find((item) => item.configId === current) ??
      remoteCapableItems.value[0]
    modeConfigDraft.value = preferred?.configId ?? ''
  }
}

async function handleSaveMode(): Promise<void> {
  if (modelConfigsStore.modeSaving) {
    return
  }
  modelConfigsStore.clearModeError()
  modeFeedback.value = ''
  if (modeDraft.value === 'openai-compatible' && !modeConfigValid.value) {
    return
  }
  const payload: LlmModePayload =
    modeDraft.value === 'openai-compatible'
      ? { mode: 'openai-compatible', platformModelConfigId: modeConfigDraft.value }
      : { mode: 'stub' }
  const result = await modelConfigsStore.saveMode(payload)
  if (!result) {
    return
  }
  modeDirty.value = false
  modeDraft.value = result.mode
  modeConfigDraft.value = result.platformModelConfigId ?? ''
  if (modelConfigsStore.modeFallbackNotice) {
    await modelConfigsStore.loadMode()
    return
  }
  setModeFeedback(`已保存平台默认调用模式：${modeLabel(result.mode)}`)
}

onMounted(() => {
  void Promise.all([modelConfigsStore.load(), modelConfigsStore.loadMode()])
})

onBeforeUnmount(() => {
  if (pageFeedbackTimer) {
    clearTimeout(pageFeedbackTimer)
  }
  if (modeFeedbackTimer) {
    clearTimeout(modeFeedbackTimer)
  }
  for (const timer of copyTimers.values()) {
    clearTimeout(timer)
  }
  copyTimers.clear()
})
</script>

<template>
  <section class="model-config-view">
    <header class="view-header">
      <div>
        <h2>大模型配置</h2>
        <p>
          管理当前租户（<code class="inline-code">{{ contextStore.tenantId }}</code>
          ）的自定义大模型：Provider 预设与默认 Base URL 联动，API Key 只写入不回显且不写入浏览器存储；
          配置仅用于本地演示与测试，持久化保存在后端本机配置文件。
        </p>
      </div>
      <div class="view-actions">
        <button type="button" class="btn btn--primary" @click="openCreateModal">新建配置</button>
        <button
          type="button"
          class="btn"
          :disabled="modelConfigsStore.loading"
          @click="handleRefresh"
        >
          {{ modelConfigsStore.loading ? '刷新中…' : '刷新' }}
        </button>
      </div>
    </header>

    <div v-if="modelConfigsStore.fallbackNotice" class="inline-warning notice-row" role="status">
      <span>{{ modelConfigsStore.fallbackNotice }}</span>
      <button
        type="button"
        class="btn btn--sm btn--ghost"
        @click="modelConfigsStore.clearFallbackNotice()"
      >
        知道了
      </button>
    </div>
    <div v-if="pageFeedback" class="inline-success" role="status">{{ pageFeedback }}</div>

    <!-- 平台默认调用模式设置区 -->
    <section
      class="panel mode-panel"
      data-testid="llm-mode-panel"
      aria-labelledby="llm-mode-panel-title"
    >
      <div class="panel-header">
        <div class="panel-title-row">
          <h3 id="llm-mode-panel-title">平台默认调用模式</h3>
          <span class="panel-hint">
            该设置全局生效，仅影响平台默认调用；对话框显式选择的模型不受影响。
          </span>
        </div>
      </div>

      <div class="mode-summary">
        <span class="chip">
          当前模式：
          <strong data-testid="llm-mode-current-mode">{{ currentModeLabel }}</strong>
        </span>
        <span class="chip">
          远端模型：
          <strong data-testid="llm-mode-current-config">
            {{ modelConfigsStore.modeSetting?.platformModelConfigName || '未选择' }}
          </strong>
        </span>
        <span class="chip">
          更新时间：
          <strong data-testid="llm-mode-current-updated">
            {{
              modelConfigsStore.modeSetting?.updatedAt
                ? formatTimestamp(modelConfigsStore.modeSetting.updatedAt)
                : '—'
            }}
          </strong>
        </span>
      </div>

      <div
        v-if="modelConfigsStore.modeFallbackNotice"
        class="inline-warning notice-row"
        role="status"
        data-testid="llm-mode-fallback-notice"
      >
        <span>{{ modelConfigsStore.modeFallbackNotice }}</span>
        <button
          type="button"
          class="btn btn--sm btn--ghost"
          @click="modelConfigsStore.clearModeFallbackNotice()"
        >
          知道了
        </button>
      </div>

      <div class="mode-segmented" role="radiogroup" aria-label="平台默认调用模式">
        <button
          type="button"
          class="mode-segment-btn"
          :class="{ 'is-active': modeDraft === 'stub' }"
          role="radio"
          :aria-checked="modeDraft === 'stub'"
          :disabled="modelConfigsStore.modeSaving"
          data-testid="llm-mode-option-stub"
          @click="selectModeDraft('stub')"
        >
          <span class="mode-segment-title">stub</span>
          <span class="mode-segment-desc">本地确定性桩</span>
        </button>
        <button
          type="button"
          class="mode-segment-btn"
          :class="{ 'is-active': modeDraft === 'openai-compatible' }"
          role="radio"
          :aria-checked="modeDraft === 'openai-compatible'"
          :disabled="modelConfigsStore.modeSaving"
          data-testid="llm-mode-option-openai-compatible"
          @click="selectModeDraft('openai-compatible')"
        >
          <span class="mode-segment-title">openai-compatible</span>
          <span class="mode-segment-desc">平台默认远端模型</span>
        </button>
      </div>

      <div v-if="modeDraft === 'openai-compatible'" class="mode-remote">
        <label class="field">
          <span class="field-label">平台默认远端模型配置 *</span>
          <select
            v-model="modeConfigDraft"
            class="input"
            data-testid="llm-mode-config-select"
            :disabled="remoteCapableItems.length === 0"
            @change="markModeDirty"
          >
            <option value="" disabled>请选择已启用的非本地桩配置</option>
            <option v-for="item in remoteCapableItems" :key="item.configId" :value="item.configId">
              {{ item.name }}（{{ item.provider }} · {{ item.model }}）
            </option>
          </select>
        </label>
        <div
          v-if="remoteCapableItems.length === 0"
          class="inline-warning notice-row"
          role="status"
          data-testid="llm-mode-no-remote"
        >
          <span>当前租户暂无已启用的非本地桩配置，请先创建并启用非本地桩配置。</span>
          <button
            type="button"
            class="btn btn--sm btn--primary"
            data-testid="llm-mode-new-config"
            @click="openCreateModal"
          >
            新建配置
          </button>
        </div>
        <p v-else-if="modeSaveHint" class="field-hint" data-testid="llm-mode-save-hint">
          {{ modeSaveHint }}
        </p>
      </div>

      <div
        v-if="modeFeedback"
        class="inline-success"
        role="status"
        data-testid="llm-mode-feedback"
      >
        {{ modeFeedback }}
      </div>

      <StatePanel
        v-if="modelConfigsStore.modeError"
        compact
        :error="modelConfigsStore.modeError"
        error-title="保存平台默认调用模式失败"
        :show-retry="false"
      />

      <div class="form-actions">
        <button
          type="button"
          class="btn btn--primary"
          :disabled="modeSaveDisabled"
          data-testid="llm-mode-save"
          @click="handleSaveMode"
        >
          {{ modelConfigsStore.modeSaving ? '保存中…' : '保存调用模式' }}
        </button>
        <span class="field-hint">
          保存成功后同步刷新模式与配置列表；后端自动回退时会在此提示。
        </span>
      </div>
    </section>

    <div class="panel">
      <div class="panel-header">
        <div class="panel-title-row">
          <h3>我的模型</h3>
          <span class="panel-hint">
            共 {{ modelConfigsStore.items.length }} 个配置，其中
            {{ modelConfigsStore.enabledItems.length }} 个已启用
          </span>
        </div>
      </div>

      <StatePanel
        :loading="modelConfigsStore.loading"
        :error="modelConfigsStore.error"
        :empty="modelConfigsStore.items.length === 0"
        loading-text="正在加载大模型配置…"
        empty-text="当前租户暂无大模型配置，点击右上角「新建配置」添加第一个模型"
        @retry="handleRefresh"
      >
        <div class="table-wrap">
          <table class="data-table model-config-table">
            <thead>
              <tr>
                <th>名称</th>
                <th>Provider</th>
                <th>模型</th>
                <th>Base URL</th>
                <th>API Key</th>
                <th>状态</th>
                <th>逻辑模型 ID</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <template v-for="config in modelConfigsStore.items" :key="config.configId">
                <tr>
                  <td>
                    <div class="cell-name">{{ config.name }}</div>
                    <div v-if="config.updatedAt" class="cell-sub">
                      更新 {{ formatTimestamp(config.updatedAt) }}
                    </div>
                  </td>
                  <td>
                    <div>{{ providerLabel(config.provider) }}</div>
                    <div class="cell-sub mono">{{ config.provider }}</div>
                  </td>
                  <td>
                    <span class="mono">{{ config.model }}</span>
                  </td>
                  <td>
                    <span class="cell-ellipsis mono" :title="config.baseUrl">
                      {{ config.baseUrl || '—' }}
                    </span>
                  </td>
                  <td>
                    <span v-if="config.hasApiKey && config.maskedApiKey" class="mono">
                      {{ config.maskedApiKey }}
                    </span>
                    <span v-else class="cell-sub">未设置</span>
                  </td>
                  <td>
                    <StatusTag
                      :status="config.enabled ? 'ENABLED' : 'DISABLED'"
                      :label="config.enabled ? '启用' : '停用'"
                      :tone="config.enabled ? 'success' : 'neutral'"
                      size="sm"
                    />
                  </td>
                  <td>
                    <div class="logical-id-cell">
                      <code class="inline-code">{{ config.logicalModelId }}</code>
                      <button
                        type="button"
                        class="btn btn--sm btn--ghost"
                        @click="copyLogicalModelId(config)"
                      >
                        {{ copyFeedback[config.configId] || '复制' }}
                      </button>
                    </div>
                  </td>
                  <td>
                    <div class="row-actions">
                      <button
                        type="button"
                        class="btn btn--sm"
                        :disabled="isRowBusy(config.configId)"
                        @click="handleTest(config)"
                      >
                        {{ rowBusy[config.configId] === 'test' ? '测试中…' : '测试连接' }}
                      </button>
                      <button
                        type="button"
                        class="btn btn--sm"
                        :disabled="isRowBusy(config.configId)"
                        @click="openEditModal(config)"
                      >
                        编辑
                      </button>
                      <button
                        type="button"
                        class="btn btn--sm"
                        :disabled="isRowBusy(config.configId)"
                        @click="handleToggle(config)"
                      >
                        {{
                          rowBusy[config.configId] === 'toggle'
                            ? '处理中…'
                            : config.enabled
                              ? '停用'
                              : '启用'
                        }}
                      </button>
                      <button
                        type="button"
                        class="btn btn--sm btn--danger"
                        :disabled="isRowBusy(config.configId)"
                        @click="openDeleteConfirm(config)"
                      >
                        删除
                      </button>
                    </div>
                  </td>
                </tr>
                <tr v-if="hasRowDetail(config.configId)" class="row-detail">
                  <td colspan="8">
                    <div v-if="testLoadingOf(config.configId)" class="inline-hint">
                      正在测试连接…
                    </div>
                    <template v-else-if="testResultOf(config.configId)">
                      <div v-if="testResultOf(config.configId)?.ok" class="inline-success">
                        连接成功 · 耗时 {{ testResultOf(config.configId)?.durationMs }}ms · 实际模型
                        <code class="inline-code">
                          {{ testResultOf(config.configId)?.actualModel || '—' }}
                        </code>
                        <template v-if="testResultOf(config.configId)?.backendId">
                          · 后端
                          <code class="inline-code">
                            {{ testResultOf(config.configId)?.backendId }}
                          </code>
                        </template>
                      </div>
                      <div v-else class="inline-warning">
                        连接失败 · 耗时 {{ testResultOf(config.configId)?.durationMs }}ms
                        <template v-if="testResultOf(config.configId)?.errorCode">
                          ·
                          <code class="inline-code">
                            {{ testResultOf(config.configId)?.errorCode }}
                          </code>
                        </template>
                        · {{ testResultOf(config.configId)?.message || '未返回错误信息' }}
                      </div>
                    </template>
                    <StatePanel
                      v-if="testErrorOf(config.configId)"
                      compact
                      :error="testErrorOf(config.configId)"
                      error-title="测试连接请求失败"
                      :show-retry="false"
                    />
                    <StatePanel
                      v-if="actionErrorOf(config.configId)"
                      compact
                      :error="actionErrorOf(config.configId)"
                      error-title="操作失败"
                      :show-retry="false"
                    />
                  </td>
                </tr>
              </template>
            </tbody>
          </table>
        </div>
      </StatePanel>
    </div>

    <!-- 新建 / 编辑弹窗 -->
    <div
      v-if="formModalOpen"
      class="modal-overlay"
      role="dialog"
      aria-modal="true"
      aria-labelledby="model-config-form-title"
      @click.self="closeFormModal"
    >
      <div class="modal-card">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3 id="model-config-form-title">
              {{ isEditing ? '编辑大模型配置' : '新建大模型配置' }}
            </h3>
            <span class="panel-hint">API Key 只写入不回显</span>
          </div>
          <button type="button" class="btn btn--sm btn--ghost" @click="closeFormModal">关闭</button>
        </header>

        <form class="config-form" novalidate @submit.prevent="submitForm">
          <div class="field-grid">
            <label class="field">
              <span class="field-label">名称 *</span>
              <input
                v-model="form.name"
                class="input"
                type="text"
                name="name"
                placeholder="例如：DeepSeek 对话"
                maxlength="64"
                autocomplete="off"
              />
            </label>
            <label class="field">
              <span class="field-label">Provider *</span>
              <select
                class="input"
                name="provider"
                :value="form.provider"
                @change="handleProviderChange"
              >
                <option v-for="preset in providerOptions" :key="preset.value" :value="preset.value">
                  {{ preset.label }}
                </option>
              </select>
            </label>
            <label class="field">
              <span class="field-label">
                Base URL<span v-if="form.provider === 'openai-compatible'"> *</span>
              </span>
              <input
                v-model="form.baseUrl"
                class="input"
                type="text"
                name="baseUrl"
                :placeholder="baseUrlPlaceholder"
                autocomplete="off"
              />
              <p class="field-hint">
                切换 Provider 且未自定义时自动联动默认 Base URL；openai-compatible 必填。
              </p>
            </label>
            <label class="field">
              <span class="field-label">模型 *</span>
              <input
                v-model="form.model"
                class="input"
                type="text"
                name="model"
                :placeholder="modelPlaceholder"
                autocomplete="off"
              />
            </label>
          </div>

          <label class="field">
            <span class="field-label">API Key<span v-if="apiKeyRequired"> *</span></span>
            <input
              v-model="form.apiKey"
              class="input"
              type="password"
              name="apiKey"
              autocomplete="new-password"
              :placeholder="apiKeyPlaceholder"
            />
            <p class="field-hint">{{ apiKeyHint }}</p>
          </label>

          <label class="switch-field">
            <input v-model="form.enabled" class="switch-input" type="checkbox" name="enabled" />
            <span class="switch-track" aria-hidden="true"></span>
            <span>启用该配置（启用即注册路由，可在输入区模型选择器中选择）</span>
          </label>

          <p v-if="formValidationError" class="inline-warning" role="alert">
            {{ formValidationError }}
          </p>
          <StatePanel
            v-if="formServerError"
            compact
            :error="formServerError"
            error-title="保存失败"
            :show-retry="false"
          />

          <div class="form-actions">
            <button type="submit" class="btn btn--primary" :disabled="submitting">
              {{ submitting ? '保存中…' : '保存' }}
            </button>
            <button type="button" class="btn" :disabled="submitting" @click="closeFormModal">
              取消
            </button>
          </div>
        </form>
      </div>
    </div>

    <!-- 删除二次确认弹窗 -->
    <div
      v-if="deleteTarget"
      class="modal-overlay"
      role="dialog"
      aria-modal="true"
      aria-labelledby="model-config-delete-title"
      @click.self="closeDeleteConfirm"
    >
      <div class="modal-card modal-card--narrow">
        <header class="panel-header">
          <div class="panel-title-row">
            <h3 id="model-config-delete-title">删除大模型配置</h3>
          </div>
          <button
            type="button"
            class="btn btn--sm btn--ghost"
            :disabled="deleteSubmitting"
            @click="closeDeleteConfirm"
          >
            关闭
          </button>
        </header>
        <p class="panel-hint">
          确认删除配置「{{ deleteTarget.name }}」（<code class="inline-code">{{ deleteTarget.model }}</code>
          ）？删除后该配置的路由立即注销，使用其逻辑模型 ID
          <code class="inline-code">{{ deleteTarget.logicalModelId }}</code> 的调用将失败，且不可恢复。
        </p>
        <StatePanel
          v-if="deleteError"
          compact
          :error="deleteError"
          error-title="删除失败"
          :show-retry="false"
        />
        <div class="form-actions">
          <button
            type="button"
            class="btn btn--danger"
            :disabled="deleteSubmitting"
            @click="confirmDelete"
          >
            {{ deleteSubmitting ? '删除中…' : '确认删除' }}
          </button>
          <button
            type="button"
            class="btn"
            :disabled="deleteSubmitting"
            @click="closeDeleteConfirm"
          >
            取消
          </button>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.model-config-view {
  display: flex;
  flex-direction: column;
  gap: 16px;
  min-width: 0;
}

.notice-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.mode-summary {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.mode-segmented {
  display: inline-flex;
  flex-wrap: wrap;
  gap: 8px;
}

.mode-segment-btn {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 2px;
  padding: 8px 14px;
  border: 1px solid var(--harness-border);
  border-radius: var(--harness-radius);
  background: var(--harness-surface);
  color: var(--harness-text);
  text-align: left;
  cursor: pointer;
}

.mode-segment-btn.is-active {
  border-color: var(--harness-primary);
  background: rgba(37, 99, 235, 0.08);
  box-shadow: 0 0 0 1px var(--harness-primary);
}

.mode-segment-btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.mode-segment-title {
  font-size: 13px;
  font-weight: 600;
}

.mode-segment-desc {
  font-size: 12px;
  color: var(--harness-text-muted);
}

.mode-remote {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.cell-name {
  font-weight: 600;
  color: var(--harness-text);
}

.cell-sub {
  font-size: 12px;
  color: var(--harness-text-muted);
  word-break: break-word;
}

.cell-ellipsis {
  display: inline-block;
  max-width: 220px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  vertical-align: bottom;
}

.logical-id-cell {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.row-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.row-detail td {
  background: #f8fafc;
}

.inline-hint {
  font-size: 13px;
  color: var(--harness-text-muted);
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
  width: min(640px, 100%);
  max-height: 86vh;
  overflow-y: auto;
  padding: 18px;
  border: 1px solid var(--harness-border);
  border-radius: var(--harness-radius);
  background: var(--harness-surface);
  box-shadow: 0 20px 45px rgba(15, 23, 42, 0.25);
}

.modal-card--narrow {
  width: min(460px, 100%);
}

.config-form {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.switch-field {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: var(--harness-text);
  cursor: pointer;
}

.switch-input {
  position: absolute;
  opacity: 0;
  width: 0;
  height: 0;
}

.switch-track {
  position: relative;
  flex: none;
  width: 34px;
  height: 20px;
  border-radius: 999px;
  background: #cbd5e1;
  transition: background 0.15s ease;
}

.switch-track::after {
  content: '';
  position: absolute;
  top: 2px;
  left: 2px;
  width: 16px;
  height: 16px;
  border-radius: 50%;
  background: #ffffff;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.25);
  transition: transform 0.15s ease;
}

.switch-input:checked + .switch-track {
  background: var(--harness-primary);
}

.switch-input:checked + .switch-track::after {
  transform: translateX(14px);
}

.switch-input:focus-visible + .switch-track {
  box-shadow: 0 0 0 2px rgba(37, 99, 235, 0.35);
}
</style>
