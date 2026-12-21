/**
 * 用户自定义大模型配置与平台默认调用模式 store：
 * - items/enabledItems 保存当前租户配置，selectedLogicalModel 为 null 表示平台默认；
 * - 选中值与最近使用（最多 5 个）按租户写入 localStorage，不保存任何 API Key；
 * - 租户切换时重新加载并恢复该租户的选中值，选中项停用/删除时自动回退 null 并记录提示；
 * - modeSetting 为进程级全局平台默认调用模式，保存成功后同步并刷新配置列表。
 */
import { defineStore } from 'pinia'
import { computed, ref, watch } from 'vue'
import { getLlmMode, listModelConfigs, updateLlmMode } from '../api/console'
import { normalizeApiError, type ApiCallOptions, type HarnessApiError } from '../api/http'
import type { LlmModePayload, LlmModeSetting, ModelConfig } from '../api/types'
import { useContextStore } from './context'
import { createRequestState, runTracked } from './helpers'

export const MODEL_CONFIG_SELECTED_PREFIX = 'harness:model-config:selected:'
export const MODEL_CONFIG_RECENT_PREFIX = 'harness:model-config:recent:'
export const RECENT_MODEL_LIMIT = 5
export const MODEL_FALLBACK_NOTICE = '所选模型已停用或删除，已切换为平台默认'
export const MODE_FALLBACK_NOTICE = '平台默认调用模式已自动回退为 stub，请确认远端配置是否停用或删除'

function getStorage(): Storage | null {
  try {
    if (typeof window !== 'undefined' && window.localStorage) {
      return window.localStorage
    }
  } catch {
    // 隐私模式或禁用存储时回退为无持久化
  }
  return null
}

function readSelectedModel(tenantId: string): string | null {
  const storage = getStorage()
  if (!storage || !tenantId) {
    return null
  }
  try {
    const raw = storage.getItem(`${MODEL_CONFIG_SELECTED_PREFIX}${tenantId}`)
    return raw && raw.trim() !== '' ? raw : null
  } catch {
    return null
  }
}

function writeSelectedModel(tenantId: string, logicalModel: string | null): void {
  const storage = getStorage()
  if (!storage || !tenantId) {
    return
  }
  try {
    const key = `${MODEL_CONFIG_SELECTED_PREFIX}${tenantId}`
    if (logicalModel && logicalModel.trim() !== '') {
      storage.setItem(key, logicalModel)
    } else {
      storage.removeItem(key)
    }
  } catch {
    // 存储失败不影响内存状态
  }
}

function readRecentModels(tenantId: string): string[] {
  const storage = getStorage()
  if (!storage || !tenantId) {
    return []
  }
  try {
    const raw = storage.getItem(`${MODEL_CONFIG_RECENT_PREFIX}${tenantId}`)
    if (!raw) {
      return []
    }
    const parsed: unknown = JSON.parse(raw)
    if (!Array.isArray(parsed)) {
      return []
    }
    const ids: string[] = []
    for (const item of parsed) {
      if (typeof item === 'string' && item.trim() !== '' && !ids.includes(item)) {
        ids.push(item)
      }
      if (ids.length >= RECENT_MODEL_LIMIT) {
        break
      }
    }
    return ids
  } catch {
    return []
  }
}

function writeRecentModels(tenantId: string, logicalModels: string[]): void {
  const storage = getStorage()
  if (!storage || !tenantId) {
    return
  }
  try {
    const key = `${MODEL_CONFIG_RECENT_PREFIX}${tenantId}`
    if (logicalModels.length === 0) {
      storage.removeItem(key)
    } else {
      storage.setItem(key, JSON.stringify(logicalModels))
    }
  } catch {
    // 存储失败不影响内存状态
  }
}

export const useModelConfigsStore = defineStore('modelConfigs', () => {
  const contextStore = useContextStore()

  const items = ref<ModelConfig[]>([])
  const selectedLogicalModel = ref<string | null>(readSelectedModel(contextStore.tenantId))
  const recentLogicalModels = ref<string[]>(readRecentModels(contextStore.tenantId))
  const fallbackNotice = ref<string | null>(null)

  const modeSetting = ref<LlmModeSetting | null>(null)
  const modeSaving = ref(false)
  const modeError = ref<HarnessApiError | null>(null)
  const modeFallbackNotice = ref<string | null>(null)

  const itemsState = createRequestState()
  const modeState = createRequestState()

  const enabledItems = computed<ModelConfig[]>(() => items.value.filter((item) => item.enabled))

  const recentItems = computed<ModelConfig[]>(() => {
    const enabledById = new Map(enabledItems.value.map((item) => [item.logicalModelId, item]))
    const result: ModelConfig[] = []
    for (const id of recentLogicalModels.value) {
      const found = enabledById.get(id)
      if (found) {
        result.push(found)
      }
    }
    return result
  })

  const selectedConfig = computed<ModelConfig | null>(() => {
    const id = selectedLogicalModel.value
    if (!id) {
      return null
    }
    return enabledItems.value.find((item) => item.logicalModelId === id) ?? null
  })

  /** 触发按钮显示文本：自定义模型取配置名称，未选中或失效时为「平台默认」。 */
  const selectedModelName = computed<string>(() => selectedConfig.value?.name ?? '平台默认')

  /** 平台默认远端模式下可选的配置：已启用且 provider 非 local-stub。 */
  const remoteCapableItems = computed<ModelConfig[]>(() =>
    enabledItems.value.filter((item) => item.provider !== 'local-stub'),
  )

  /** 校验当前选中项是否仍在启用列表中，失效则回退平台默认并记录提示。 */
  function validateSelection(): void {
    const id = selectedLogicalModel.value
    if (!id) {
      return
    }
    if (!enabledItems.value.some((item) => item.logicalModelId === id)) {
      selectedLogicalModel.value = null
      writeSelectedModel(contextStore.tenantId, null)
      fallbackNotice.value = MODEL_FALLBACK_NOTICE
    }
  }

  async function load(options?: ApiCallOptions) {
    const requestTenant = contextStore.tenantId
    return runTracked(
      itemsState,
      () => listModelConfigs(options),
      (data) => {
        if (contextStore.tenantId !== requestTenant) {
          return
        }
        items.value = data.items ?? []
        validateSelection()
      },
    )
  }

  function refresh(options?: ApiCallOptions) {
    return load(options)
  }

  /** 选择模型：null 表示平台默认；仅允许选择当前已启用配置，选中自定义模型时记录最近使用。 */
  function selectModel(logicalModel: string | null): boolean {
    const tenantId = contextStore.tenantId
    if (!logicalModel) {
      selectedLogicalModel.value = null
      writeSelectedModel(tenantId, null)
      fallbackNotice.value = null
      return true
    }
    const exists = enabledItems.value.some((item) => item.logicalModelId === logicalModel)
    if (!exists) {
      return false
    }
    selectedLogicalModel.value = logicalModel
    writeSelectedModel(tenantId, logicalModel)
    recordRecent(logicalModel)
    fallbackNotice.value = null
    return true
  }

  /** 记录最近使用的自定义模型标识（去重置顶，最多 5 个，按租户持久化）。 */
  function recordRecent(logicalModel: string): void {
    const id = logicalModel.trim()
    if (!id) {
      return
    }
    const next = [id, ...recentLogicalModels.value.filter((item) => item !== id)].slice(
      0,
      RECENT_MODEL_LIMIT,
    )
    recentLogicalModels.value = next
    writeRecentModels(contextStore.tenantId, next)
  }

  function clearFallbackNotice(): void {
    fallbackNotice.value = null
  }

  async function loadMode(options?: ApiCallOptions) {
    const previousMode = modeSetting.value?.mode ?? null
    return runTracked(
      modeState,
      () => getLlmMode(options),
      (data) => {
        modeSetting.value = data
        if (data.mode === 'stub' && previousMode === 'openai-compatible') {
          modeFallbackNotice.value = MODE_FALLBACK_NOTICE
        } else if (data.mode === 'openai-compatible') {
          modeFallbackNotice.value = null
        }
      },
    )
  }

  /** 保存平台默认调用模式：成功后同步 modeSetting 并刷新配置列表；失败记录统一错误体。 */
  async function saveMode(payload: LlmModePayload, options?: ApiCallOptions) {
    modeSaving.value = true
    modeError.value = null
    modeFallbackNotice.value = null
    try {
      const result = await updateLlmMode(payload, options)
      modeSetting.value = result
      if (result.mode !== payload.mode) {
        modeFallbackNotice.value = MODE_FALLBACK_NOTICE
      }
      await load(options)
      return result
    } catch (caught) {
      modeError.value = normalizeApiError(caught)
      return undefined
    } finally {
      modeSaving.value = false
    }
  }

  function clearModeError(): void {
    modeError.value = null
  }

  function clearModeFallbackNotice(): void {
    modeFallbackNotice.value = null
  }

  function reset(): void {
    itemsState.reset()
    modeState.reset()
    items.value = []
    fallbackNotice.value = null
    modeSetting.value = null
    modeSaving.value = false
    modeError.value = null
    modeFallbackNotice.value = null
  }

  // 租户切换：清空旧租户列表并恢复新租户的选中值与最近使用，然后重新加载
  watch(
    () => contextStore.tenantId,
    (nextTenant, previousTenant) => {
      if (!nextTenant || nextTenant === previousTenant) {
        return
      }
      items.value = []
      fallbackNotice.value = null
      itemsState.reset()
      selectedLogicalModel.value = readSelectedModel(nextTenant)
      recentLogicalModels.value = readRecentModels(nextTenant)
      void load()
    },
  )

  return {
    items,
    enabledItems,
    recentItems,
    recentLogicalModels,
    selectedLogicalModel,
    selectedConfig,
    selectedModelName,
    remoteCapableItems,
    fallbackNotice,
    loading: itemsState.loading,
    error: itemsState.error,
    modeSetting,
    modeLoading: modeState.loading,
    modeError,
    modeSaving,
    modeFallbackNotice,
    load,
    refresh,
    selectModel,
    recordRecent,
    clearFallbackNotice,
    loadMode,
    saveMode,
    clearModeError,
    clearModeFallbackNotice,
    reset,
  }
})
