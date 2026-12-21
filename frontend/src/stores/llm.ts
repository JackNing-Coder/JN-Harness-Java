/**
 * LLM 网关域 store：虚拟 Key（明文仅保留在内存，可显式清除）、模型与路由解释、
 * 缓存/配额/计量统计以及对话调试结果；后发请求优先。
 */
import { defineStore } from 'pinia'
import { ref } from 'vue'
import {
  chatWithLlm,
  disableLlmKey,
  enableLlmKey,
  explainLlmRoute,
  getLlmCacheStats,
  getLlmMetering,
  getLlmModels,
  getLlmOverview,
  getLlmQuota,
  issueLlmKey,
  listLlmKeys,
  type LlmMeteringQuery,
} from '../api/console'
import type { ApiCallOptions } from '../api/http'
import type {
  LlmCacheStatsDto,
  LlmChatRequest,
  LlmChatResponse,
  LlmIssuedKeyDto,
  LlmKeyDto,
  LlmKeyIssueRequest,
  LlmMeteringDto,
  LlmModelsDto,
  LlmOverviewDto,
  LlmQuotaDto,
  LlmRouteExplainRequest,
  LlmRouteExplanationDto,
} from '../api/types'
import { combineRequestStates, createRequestState, runTracked, upsertByKey } from './helpers'

export const useLlmStore = defineStore('llm', () => {
  const overview = ref<LlmOverviewDto | null>(null)
  const keys = ref<LlmKeyDto[]>([])
  const models = ref<LlmModelsDto | null>(null)
  const cacheStats = ref<LlmCacheStatsDto | null>(null)
  const quota = ref<LlmQuotaDto | null>(null)
  const metering = ref<LlmMeteringDto | null>(null)
  const meteringQuery = ref<LlmMeteringQuery>({})
  const issuedKey = ref<LlmIssuedKeyDto | null>(null)
  const routeExplanation = ref<LlmRouteExplanationDto | null>(null)
  const chatResult = ref<LlmChatResponse | null>(null)
  const chatHistory = ref<LlmChatResponse[]>([])

  const overviewState = createRequestState()
  const keysState = createRequestState()
  const modelsState = createRequestState()
  const cacheState = createRequestState()
  const quotaState = createRequestState()
  const meteringState = createRequestState()
  const issueKeyState = createRequestState()
  const keyToggleState = createRequestState()
  const routeState = createRequestState()
  const chatState = createRequestState()
  const combined = combineRequestStates([
    overviewState,
    keysState,
    modelsState,
    cacheState,
    quotaState,
    meteringState,
    issueKeyState,
    keyToggleState,
    routeState,
    chatState,
  ])

  function loadOverview(options?: ApiCallOptions) {
    return runTracked(overviewState, () => getLlmOverview(options), (data) => {
      overview.value = data
    })
  }

  function loadKeys(options?: ApiCallOptions) {
    return runTracked(keysState, () => listLlmKeys(options), (data) => {
      keys.value = data.items
    })
  }

  function loadModels(options?: ApiCallOptions) {
    return runTracked(modelsState, () => getLlmModels(options), (data) => {
      models.value = data
    })
  }

  function loadCacheStats(options?: ApiCallOptions) {
    return runTracked(cacheState, () => getLlmCacheStats(options), (data) => {
      cacheStats.value = data
    })
  }

  function loadQuota(options?: ApiCallOptions) {
    return runTracked(quotaState, () => getLlmQuota(options), (data) => {
      quota.value = data
    })
  }

  function loadMetering(query?: LlmMeteringQuery, options?: ApiCallOptions) {
    if (query !== undefined) {
      meteringQuery.value = { ...query }
    }
    return runTracked(meteringState, () => getLlmMetering(meteringQuery.value, options), (data) => {
      metering.value = data
    })
  }

  async function issueKey(request: LlmKeyIssueRequest = {}, options?: ApiCallOptions) {
    const result = await runTracked(issueKeyState, () => issueLlmKey(request, options), (data) => {
      issuedKey.value = data
      const { apiKey: _apiKey, notice: _notice, ...key } = data
      keys.value = upsertByKey(keys.value, key, (item) => item.keyId)
    })
    if (result) {
      await loadOverview()
    }
    return result
  }

  function toggleKey(keyId: string, enabled: boolean, options?: ApiCallOptions) {
    const id = keyId.trim()
    if (!id) {
      return Promise.resolve(undefined)
    }
    return runTracked(
      keyToggleState,
      () => (enabled ? enableLlmKey(id, options) : disableLlmKey(id, options)),
      (data) => {
        keys.value = upsertByKey(keys.value, data, (item) => item.keyId)
      },
    )
  }

  async function disableKey(keyId: string, options?: ApiCallOptions) {
    const result = await toggleKey(keyId, false, options)
    if (result) {
      await loadOverview()
    }
    return result
  }

  async function enableKey(keyId: string, options?: ApiCallOptions) {
    const result = await toggleKey(keyId, true, options)
    if (result) {
      await loadOverview()
    }
    return result
  }

  function explainRoute(request: LlmRouteExplainRequest, options?: ApiCallOptions) {
    return runTracked(routeState, () => explainLlmRoute(request, options), (data) => {
      routeExplanation.value = data
    })
  }

  async function sendChat(request: LlmChatRequest, options?: ApiCallOptions) {
    const result = await runTracked(chatState, () => chatWithLlm(request, options), (data) => {
      chatResult.value = data
      chatHistory.value = [data, ...chatHistory.value].slice(0, 20)
    })
    if (result) {
      // 对话后刷新缓存/配额/计量，便于连续发送观察缓存命中与节省 Token
      await Promise.all([loadCacheStats(), loadQuota(), loadMetering()])
    }
    return result
  }

  /** 清除一次性明文 API Key。 */
  function clearIssuedKey(): void {
    issuedKey.value = null
  }

  function clearChatHistory(): void {
    chatResult.value = null
    chatHistory.value = []
  }

  function reset(): void {
    for (const state of [
      overviewState,
      keysState,
      modelsState,
      cacheState,
      quotaState,
      meteringState,
      issueKeyState,
      keyToggleState,
      routeState,
      chatState,
    ]) {
      state.reset()
    }
    overview.value = null
    keys.value = []
    models.value = null
    cacheStats.value = null
    quota.value = null
    metering.value = null
    meteringQuery.value = {}
    issuedKey.value = null
    routeExplanation.value = null
    chatResult.value = null
    chatHistory.value = []
  }

  return {
    overview,
    keys,
    models,
    cacheStats,
    quota,
    metering,
    meteringQuery,
    issuedKey,
    routeExplanation,
    chatResult,
    chatHistory,
    overviewLoading: overviewState.loading,
    overviewError: overviewState.error,
    keysLoading: keysState.loading,
    keysError: keysState.error,
    modelsLoading: modelsState.loading,
    modelsError: modelsState.error,
    cacheStatsLoading: cacheState.loading,
    cacheStatsError: cacheState.error,
    quotaLoading: quotaState.loading,
    quotaError: quotaState.error,
    meteringLoading: meteringState.loading,
    meteringError: meteringState.error,
    issueKeyLoading: issueKeyState.loading,
    issueKeyError: issueKeyState.error,
    keyToggleLoading: keyToggleState.loading,
    keyToggleError: keyToggleState.error,
    routeLoading: routeState.loading,
    routeError: routeState.error,
    chatLoading: chatState.loading,
    chatError: chatState.error,
    loading: combined.loading,
    error: combined.error,
    lastSeq: combined.lastSeq,
    loadOverview,
    loadKeys,
    loadModels,
    loadCacheStats,
    loadQuota,
    loadMetering,
    issueKey,
    disableKey,
    enableKey,
    explainRoute,
    sendChat,
    clearIssuedKey,
    clearChatHistory,
    reset,
  }
})
