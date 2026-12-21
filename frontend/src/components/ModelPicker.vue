<script setup lang="ts">
/**
 * 输入区大模型选择器（参考 DeerFlow model-picker-content 交互，纯手写实现）：
 * - 触发器显示当前模型名（自定义模型为配置 name，未选择或失效时为「平台默认」）；
 * - 弹出层向上右对齐，含搜索（匹配 name/model/provider）、Provider 过滤、分组（最近使用/我的模型/平台默认）、
 *   当前项勾选、↑/↓/Enter/Esc 键盘交互、无匹配与无配置空态、底部「管理大模型配置」链接；
 * - 选择自定义模型时写入 modelConfigs store（含最近使用），选平台默认时回退 null；
 * - 支持可选 v-model（受控模式）：未传 modelValue 时直接使用 store.selectedLogicalModel，
 *   传入时非 custom: 前缀值一律视为「平台默认」。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import type { ModelConfig } from '../api/types'
import { useModelConfigsStore } from '../stores/modelConfigs'

const props = defineProps<{
  /** 受控值：custom:... 表示自定义模型覆盖，其他值或 null 表示平台默认；不传则使用 store 选中值 */
  modelValue?: string | null
}>()

const emit = defineEmits<{
  (event: 'update:modelValue', value: string | null): void
  (event: 'select', payload: { logicalModelId: string | null; config: ModelConfig | null }): void
}>()

const store = useModelConfigsStore()

interface PickerOption {
  key: string
  logicalModelId: string
  name: string
  provider: string
  model: string
  selected: boolean
  config: ModelConfig
}

const open = ref(false)
const searchQuery = ref('')
const providerFilter = ref('')
const activeKey = ref('')
const rootRef = ref<HTMLElement | null>(null)
const triggerRef = ref<HTMLButtonElement | null>(null)
const searchInputRef = ref<HTMLInputElement | null>(null)

function isCustomLogicalModelId(value: string | null | undefined): value is string {
  return typeof value === 'string' && value.trim().startsWith('custom:')
}

/** 当前生效的模型覆盖：受控模式仅识别 custom: 前缀，否则使用 store 选中值。 */
const effectiveSelectedId = computed<string | null>(() => {
  if (props.modelValue !== undefined) {
    return isCustomLogicalModelId(props.modelValue) ? props.modelValue.trim() : null
  }
  return store.selectedLogicalModel
})

const effectiveSelectedConfig = computed<ModelConfig | null>(() => {
  const id = effectiveSelectedId.value
  if (!id) {
    return null
  }
  return (
    store.enabledItems.find((item) => item.logicalModelId === id) ??
    store.items.find((item) => item.logicalModelId === id) ??
    null
  )
})

const triggerLabel = computed<string>(() => effectiveSelectedConfig.value?.name ?? '平台默认')

const providerOptions = computed<string[]>(() => {
  const providers: string[] = []
  for (const item of store.enabledItems) {
    if (!providers.includes(item.provider)) {
      providers.push(item.provider)
    }
  }
  return providers
})

const showProviderFilter = computed<boolean>(() => providerOptions.value.length >= 2)

function matchesFilters(config: ModelConfig): boolean {
  if (providerFilter.value && config.provider !== providerFilter.value) {
    return false
  }
  const query = searchQuery.value.trim().toLowerCase()
  if (!query) {
    return true
  }
  return (
    config.name.toLowerCase().includes(query) ||
    config.model.toLowerCase().includes(query) ||
    config.provider.toLowerCase().includes(query)
  )
}

function toOption(prefix: string, config: ModelConfig): PickerOption {
  return {
    key: `${prefix}-${config.logicalModelId}`,
    logicalModelId: config.logicalModelId,
    name: config.name,
    provider: config.provider,
    model: config.model,
    selected: effectiveSelectedId.value === config.logicalModelId,
    config,
  }
}

const recentOptions = computed<PickerOption[]>(() =>
  store.recentItems.filter(matchesFilters).map((config) => toOption('recent', config)),
)

const myModelOptions = computed<PickerOption[]>(() =>
  store.enabledItems.filter(matchesFilters).map((config) => toOption('mine', config)),
)

interface FlatOption {
  key: string
  logicalModelId: string | null
  config: ModelConfig | null
}

const flatOptions = computed<FlatOption[]>(() => {
  const list: FlatOption[] = []
  for (const option of recentOptions.value) {
    list.push({ key: option.key, logicalModelId: option.logicalModelId, config: option.config })
  }
  for (const option of myModelOptions.value) {
    list.push({ key: option.key, logicalModelId: option.logicalModelId, config: option.config })
  }
  // 平台默认始终存在（不受搜索与 Provider 过滤影响）
  list.push({ key: 'default', logicalModelId: null, config: null })
  return list
})

function isOptionActive(key: string): boolean {
  return activeKey.value === key
}

function resetActiveToSelected(): void {
  const options = flatOptions.value
  if (options.length === 0) {
    activeKey.value = ''
    return
  }
  const selectedId = effectiveSelectedId.value
  const found = options.find((option) =>
    selectedId === null ? option.logicalModelId === null : option.logicalModelId === selectedId,
  )
  activeKey.value = found?.key ?? options[0].key
}

function openPicker(): void {
  searchQuery.value = ''
  providerFilter.value = ''
  open.value = true
  resetActiveToSelected()
  void nextTick(() => {
    searchInputRef.value?.focus()
  })
}

function closePicker(): void {
  if (!open.value) {
    return
  }
  open.value = false
  searchQuery.value = ''
  providerFilter.value = ''
  activeKey.value = ''
  triggerRef.value?.focus()
}

function togglePicker(): void {
  if (open.value) {
    closePicker()
  } else {
    openPicker()
  }
}

function chooseOption(logicalModelId: string | null, config: ModelConfig | null): void {
  if (logicalModelId) {
    const resolved =
      config ??
      store.enabledItems.find((item) => item.logicalModelId === logicalModelId) ??
      null
    if (!resolved) {
      return
    }
    if (!store.selectModel(logicalModelId)) {
      return
    }
    emit('update:modelValue', logicalModelId)
    emit('select', { logicalModelId, config: resolved })
  } else {
    store.selectModel(null)
    emit('update:modelValue', null)
    emit('select', { logicalModelId: null, config: null })
  }
  closePicker()
}

function moveActive(step: 1 | -1): void {
  const options = flatOptions.value
  if (options.length === 0) {
    activeKey.value = ''
    return
  }
  const current = options.findIndex((option) => option.key === activeKey.value)
  let next: number
  if (current < 0) {
    next = step > 0 ? 0 : options.length - 1
  } else {
    next = (current + step + options.length) % options.length
  }
  activeKey.value = options[next].key
  void nextTick(() => {
    const selector = `[data-option-key="${options[next].key}"]`
    const el = rootRef.value?.querySelector<HTMLElement>(selector)
    el?.scrollIntoView?.({ block: 'nearest' })
  })
}

function chooseActive(): void {
  const found = flatOptions.value.find((option) => option.key === activeKey.value)
  if (!found) {
    return
  }
  chooseOption(found.logicalModelId, found.config)
}

function handleKeydown(event: KeyboardEvent): void {
  const target = event.target as HTMLElement | null
  // Provider 下拉聚焦时保留原生键盘行为
  if (target && target.tagName === 'SELECT') {
    if (event.key === 'Escape') {
      event.preventDefault()
      closePicker()
    }
    return
  }
  if (!open.value) {
    if (event.key === 'ArrowDown') {
      event.preventDefault()
      openPicker()
    }
    return
  }
  if (event.key === 'ArrowDown') {
    event.preventDefault()
    moveActive(1)
    return
  }
  if (event.key === 'ArrowUp') {
    event.preventDefault()
    moveActive(-1)
    return
  }
  if (event.key === 'Escape') {
    event.preventDefault()
    closePicker()
    return
  }
  if (event.key === 'Enter') {
    const isOption = target?.classList.contains('picker-option') ?? false
    const isSearch = target?.classList.contains('picker-search') ?? false
    const isTrigger = target?.classList.contains('picker-trigger') ?? false
    if (!isOption && !isSearch && !isTrigger) {
      // 允许底部链接与其他按钮响应原生 Enter
      return
    }
    event.preventDefault()
    chooseActive()
  }
}

function handleDocumentMousedown(event: MouseEvent): void {
  if (!open.value) {
    return
  }
  const root = rootRef.value
  if (root && event.target instanceof Node && root.contains(event.target)) {
    return
  }
  closePicker()
}

watch([searchQuery, providerFilter], () => {
  if (!open.value) {
    return
  }
  activeKey.value = flatOptions.value[0]?.key ?? ''
})

watch(
  () => store.items,
  () => {
    if (open.value && !flatOptions.value.some((option) => option.key === activeKey.value)) {
      activeKey.value = flatOptions.value[0]?.key ?? ''
    }
  },
)

onMounted(() => {
  if (typeof document !== 'undefined') {
    document.addEventListener('mousedown', handleDocumentMousedown)
  }
  if (store.items.length === 0 && !store.loading) {
    void store.load()
  }
})

onBeforeUnmount(() => {
  if (typeof document !== 'undefined') {
    document.removeEventListener('mousedown', handleDocumentMousedown)
  }
})
</script>

<template>
  <div ref="rootRef" class="model-picker" @keydown="handleKeydown">
    <div
      v-if="store.fallbackNotice && !open"
      class="picker-notice"
      role="status"
      data-testid="model-picker-fallback-notice"
    >
      <span>{{ store.fallbackNotice }}</span>
      <button type="button" class="btn btn--sm btn--ghost" @click="store.clearFallbackNotice()">
        知道了
      </button>
    </div>

    <button
      ref="triggerRef"
      type="button"
      class="btn btn--sm picker-trigger"
      data-testid="model-picker-trigger"
      aria-haspopup="dialog"
      :aria-expanded="open"
      @click="togglePicker"
    >
      <span class="picker-trigger-label" data-testid="model-picker-trigger-label">
        {{ triggerLabel }}
      </span>
      <span class="picker-trigger-caret" aria-hidden="true">▾</span>
    </button>

    <div
      v-if="open"
      class="picker-popover"
      role="dialog"
      aria-label="选择模型"
      data-testid="model-picker-popover"
    >
      <div class="picker-search-row">
        <input
          ref="searchInputRef"
          v-model="searchQuery"
          type="search"
          class="input picker-search"
          placeholder="搜索模型名称、模型或 Provider"
          aria-label="搜索模型"
          data-testid="model-picker-search"
        />
        <select
          v-if="showProviderFilter"
          v-model="providerFilter"
          class="input picker-provider"
          aria-label="按 Provider 过滤"
          data-testid="model-picker-provider"
        >
          <option value="">全部 Provider</option>
          <option v-for="provider in providerOptions" :key="provider" :value="provider">
            {{ provider }}
          </option>
        </select>
      </div>

      <div class="picker-body" role="listbox">
        <div
          v-if="store.fallbackNotice"
          class="inline-warning picker-inline-notice"
          role="status"
        >
          <span>{{ store.fallbackNotice }}</span>
          <button
            type="button"
            class="btn btn--sm btn--ghost"
            @click="store.clearFallbackNotice()"
          >
            知道了
          </button>
        </div>

        <template v-if="store.enabledItems.length === 0">
          <div class="picker-empty" data-testid="model-picker-empty">
            <p class="picker-empty-text">还没有已启用的自定义模型，前往配置后可在此选择。</p>
            <RouterLink
              to="/models"
              class="btn btn--primary btn--sm"
              data-testid="model-picker-empty-link"
              @click="closePicker"
            >
              前往配置大模型
            </RouterLink>
          </div>
        </template>

        <template v-else>
          <div
            v-if="recentOptions.length > 0"
            class="picker-group"
            data-testid="model-picker-group-recent"
          >
            <div class="picker-group-title">最近使用</div>
            <button
              v-for="option in recentOptions"
              :key="option.key"
              type="button"
              class="picker-option"
              :class="{ 'is-active': isOptionActive(option.key), 'is-selected': option.selected }"
              role="option"
              :aria-selected="option.selected"
              :data-option-key="option.key"
              :data-testid="`model-option-recent-${option.logicalModelId}`"
              @mouseenter="activeKey = option.key"
              @click="chooseOption(option.logicalModelId, option.config)"
            >
              <span class="picker-option-main">
                <span class="picker-option-title">{{ option.name }}</span>
                <span class="picker-option-sub">{{ option.provider }} · {{ option.model }}</span>
              </span>
              <span v-if="option.selected" class="picker-check" aria-hidden="true">✓</span>
            </button>
          </div>

          <div class="picker-group" data-testid="model-picker-group-mine">
            <div class="picker-group-title">我的模型</div>
            <template v-if="myModelOptions.length > 0">
              <button
                v-for="option in myModelOptions"
                :key="option.key"
                type="button"
                class="picker-option"
                :class="{ 'is-active': isOptionActive(option.key), 'is-selected': option.selected }"
                role="option"
                :aria-selected="option.selected"
                :data-option-key="option.key"
                :data-testid="`model-option-${option.logicalModelId}`"
                @mouseenter="activeKey = option.key"
                @click="chooseOption(option.logicalModelId, option.config)"
              >
                <span class="picker-option-main">
                  <span class="picker-option-title">{{ option.name }}</span>
                  <span class="picker-option-sub">{{ option.provider }} · {{ option.model }}</span>
                </span>
                <span v-if="option.selected" class="picker-check" aria-hidden="true">✓</span>
              </button>
            </template>
            <p v-else class="picker-empty-text" data-testid="model-picker-no-match">
              没有匹配的模型
            </p>
          </div>
        </template>

        <div class="picker-group" data-testid="model-picker-group-default">
          <div class="picker-group-title">平台默认</div>
          <button
            type="button"
            class="picker-option"
            :class="{
              'is-active': isOptionActive('default'),
              'is-selected': effectiveSelectedId === null,
            }"
            role="option"
            :aria-selected="effectiveSelectedId === null"
            data-option-key="default"
            data-testid="model-option-default"
            @mouseenter="activeKey = 'default'"
            @click="chooseOption(null, null)"
          >
            <span class="picker-option-main">
              <span class="picker-option-title">平台默认</span>
              <span class="picker-option-sub">不覆盖默认逻辑模型</span>
            </span>
            <span v-if="effectiveSelectedId === null" class="picker-check" aria-hidden="true">
              ✓
            </span>
          </button>
        </div>
      </div>

      <footer class="picker-footer">
        <RouterLink
          to="/models"
          class="picker-manage-link"
          data-testid="model-picker-manage-link"
          @click="closePicker"
        >
          管理大模型配置
        </RouterLink>
      </footer>
    </div>
  </div>
</template>

<style scoped>
.model-picker {
  position: relative;
  display: inline-flex;
  align-items: center;
}

.picker-trigger {
  gap: 4px;
  max-width: 220px;
}

.picker-trigger-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.picker-trigger-caret {
  font-size: 10px;
  color: var(--harness-text-muted);
}

.picker-popover {
  position: absolute;
  bottom: calc(100% + 8px);
  right: 0;
  z-index: 45;
  display: flex;
  flex-direction: column;
  width: 320px;
  max-width: calc(100vw - 32px);
  max-height: 420px;
  border: 1px solid var(--harness-border);
  border-radius: var(--harness-radius);
  background: var(--harness-surface);
  box-shadow: 0 14px 32px rgba(15, 23, 42, 0.18);
  overflow: hidden;
}

.picker-search-row {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px;
  border-bottom: 1px solid var(--harness-border);
}

.picker-search {
  flex: 1 1 auto;
}

.picker-provider {
  flex: 0 0 auto;
  width: 120px;
}

.picker-body {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 6px;
  overflow-y: auto;
}

.picker-group {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.picker-group-title {
  padding: 4px 6px 2px;
  font-size: 11px;
  font-weight: 600;
  color: var(--harness-text-muted);
}

.picker-option {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  width: 100%;
  padding: 6px 8px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  color: var(--harness-text);
  text-align: left;
  cursor: pointer;
}

.picker-option:hover,
.picker-option.is-active {
  border-color: #bfdbfe;
  background: #eff6ff;
}

.picker-option.is-selected {
  border-color: var(--harness-primary);
  background: #eff6ff;
}

.picker-option-main {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

.picker-option-title {
  font-size: 13px;
  color: var(--harness-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.picker-option-sub {
  font-size: 11px;
  color: var(--harness-text-muted);
  font-family: var(--harness-font-mono);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.picker-check {
  flex: 0 0 auto;
  color: var(--harness-primary);
  font-size: 13px;
  font-weight: 700;
}

.picker-empty {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 8px;
}

.picker-empty-text {
  margin: 0;
  padding: 6px 8px;
  font-size: 12px;
  color: var(--harness-text-muted);
}

.picker-inline-notice {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 8px;
  font-size: 12px;
}

.picker-footer {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  padding: 8px 10px;
  border-top: 1px solid var(--harness-border);
  background: #f8fafc;
}

.picker-manage-link {
  font-size: 12px;
}

.picker-notice {
  position: absolute;
  right: 0;
  bottom: calc(100% + 8px);
  z-index: 35;
  display: flex;
  align-items: center;
  gap: 8px;
  width: max-content;
  max-width: 300px;
  padding: 6px 8px 6px 10px;
  border: 1px solid #fde68a;
  border-radius: 6px;
  background: #fffbeb;
  color: #b45309;
  font-size: 12px;
  line-height: 1.5;
  box-shadow: 0 8px 20px rgba(15, 23, 42, 0.12);
}
</style>
