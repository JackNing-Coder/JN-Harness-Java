/**
 * 全局上下文 store：维护租户/用户/角色/API 地址、服务令牌是否配置、后端连接状态、
 * 控制台概览与演示 seed / 场景执行结果。上下文变更写回 localStorage 并递增 version，
 * 面板可 watch version 触发重新加载；每个 setter 默认同时刷新 overview 探测连接。
 */
import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { getConsoleOverview, runConsoleScenario, seedConsoleDemo } from '../api/console'
import { normalizeApiError, type ApiCallOptions, type HarnessApiError } from '../api/http'
import type { ConsoleDemoSeedDto, ConsoleOverviewDto, ConsoleScenarioDto } from '../api/types'
import {
  clearRuntimeOverrides,
  getHarnessEnv,
  saveRuntimeOverrides,
  type HarnessRuntimeOverrides,
} from '../config/env'

export type ConnectionStatus = 'unknown' | 'checking' | 'online' | 'offline'

export interface ContextConnectionState {
  status: ConnectionStatus
  error: HarnessApiError | null
  checkedAt: number | null
}

export interface ContextOverrideOptions {
  /** 默认 true：上下文变化后立即刷新 overview 探测连接并刷新面板数据。 */
  refresh?: boolean
}

export const useContextStore = defineStore('context', () => {
  const tenantId = ref('')
  const userId = ref('')
  const role = ref('')
  const apiBaseUrl = ref('')
  const useProxy = ref(false)
  const proxyTarget = ref('')
  const serviceTokenConfigured = ref(false)
  /** 上下文版本：租户/用户/角色/API 地址任一变化时递增，供面板 watch 重新加载。 */
  const version = ref(0)

  const connection = ref<ContextConnectionState>({ status: 'unknown', error: null, checkedAt: null })
  const overview = ref<ConsoleOverviewDto | null>(null)
  const overviewLoading = ref(false)
  const overviewError = ref<HarnessApiError | null>(null)

  const seeding = ref(false)
  const seedResult = ref<ConsoleDemoSeedDto | null>(null)
  const seedError = ref<HarnessApiError | null>(null)

  const scenarioRunningId = ref<string | null>(null)
  const lastScenarioId = ref<string | null>(null)
  const scenarioResult = ref<ConsoleScenarioDto | null>(null)
  const scenarioError = ref<HarnessApiError | null>(null)

  const contextKey = computed(() =>
    [apiBaseUrl.value, tenantId.value, userId.value, role.value].join('|'),
  )

  /** 从当前运行配置同步上下文（每次调用都按 localStorage 覆盖重新解析）。 */
  function syncFromEnv(): void {
    const env = getHarnessEnv()
    tenantId.value = env.tenantId
    userId.value = env.userId
    role.value = env.role
    apiBaseUrl.value = env.apiBaseUrl
    useProxy.value = env.useProxy
    proxyTarget.value = env.proxyTarget
    serviceTokenConfigured.value = env.serviceToken.trim() !== ''
  }

  syncFromEnv()

  let refreshSeq = 0

  /** 调用 /api/console/overview 探测后端并刷新概览；网络不可达时置为离线。 */
  async function refresh(signal?: AbortSignal): Promise<ConsoleOverviewDto | undefined> {
    const seq = ++refreshSeq
    const previousConnection = connection.value
    overviewLoading.value = true
    overviewError.value = null
    connection.value = { ...previousConnection, status: 'checking' }
    try {
      const data = await getConsoleOverview(signal ? { signal } : undefined)
      if (seq !== refreshSeq) {
        return undefined
      }
      overview.value = data
      overviewLoading.value = false
      connection.value = { status: 'online', error: null, checkedAt: Date.now() }
      return data
    } catch (caught) {
      if (seq !== refreshSeq) {
        return undefined
      }
      overviewLoading.value = false
      const apiError = normalizeApiError(caught)
      if (apiError.errorCode === 'REQUEST_ABORTED') {
        connection.value = previousConnection
        return undefined
      }
      overviewError.value = apiError
      if (apiError.status === 0) {
        connection.value = { status: 'offline', error: apiError, checkedAt: Date.now() }
      } else {
        // 收到 HTTP 响应说明后端在线，仅记录概览错误（如 401/500）
        connection.value = { status: 'online', error: null, checkedAt: Date.now() }
      }
      return undefined
    }
  }

  /** 写入运行时覆盖（仅 apiBaseUrl/tenantId/userId/role），同步上下文并按需刷新。 */
  async function applyOverrides(
    patch: HarnessRuntimeOverrides,
    options: ContextOverrideOptions = {},
  ): Promise<void> {
    const beforeKey = contextKey.value
    const sanitized: HarnessRuntimeOverrides = {}
    if (patch.apiBaseUrl?.trim()) {
      sanitized.apiBaseUrl = patch.apiBaseUrl.trim()
    }
    if (patch.tenantId?.trim()) {
      sanitized.tenantId = patch.tenantId.trim()
    }
    if (patch.userId?.trim()) {
      sanitized.userId = patch.userId.trim()
    }
    if (patch.role?.trim()) {
      sanitized.role = patch.role.trim().toUpperCase()
    }
    if (Object.keys(sanitized).length > 0) {
      saveRuntimeOverrides(sanitized)
    }
    syncFromEnv()
    if (contextKey.value !== beforeKey) {
      version.value += 1
    }
    if (options.refresh !== false) {
      await refresh()
    }
  }

  function setTenantId(value: string): Promise<void> {
    const trimmed = value.trim()
    if (!trimmed) {
      return Promise.resolve()
    }
    return applyOverrides({ tenantId: trimmed })
  }

  function setUserId(value: string): Promise<void> {
    const trimmed = value.trim()
    if (!trimmed) {
      return Promise.resolve()
    }
    return applyOverrides({ userId: trimmed })
  }

  function setRole(value: string): Promise<void> {
    const trimmed = value.trim()
    if (!trimmed) {
      return Promise.resolve()
    }
    return applyOverrides({ role: trimmed.toUpperCase() })
  }

  function setApiBaseUrl(value: string): Promise<void> {
    const trimmed = value.trim()
    if (!trimmed) {
      return Promise.resolve()
    }
    return applyOverrides({ apiBaseUrl: trimmed.replace(/\/+$/, '') })
  }

  /** 清除全部运行时覆盖并回退到注入配置/内置默认值。 */
  async function resetOverrides(options: ContextOverrideOptions = {}): Promise<void> {
    const beforeKey = contextKey.value
    clearRuntimeOverrides()
    syncFromEnv()
    if (contextKey.value !== beforeKey) {
      version.value += 1
    }
    if (options.refresh !== false) {
      await refresh()
    }
  }

  /** 初始化演示数据；成功后刷新 overview。 */
  async function seedDemo(options?: ApiCallOptions): Promise<ConsoleDemoSeedDto | undefined> {
    seeding.value = true
    seedError.value = null
    try {
      const result = await seedConsoleDemo(options)
      seedResult.value = result
      seeding.value = false
      await refresh()
      return result
    } catch (caught) {
      seedError.value = normalizeApiError(caught)
      seeding.value = false
      return undefined
    }
  }

  /** 执行预置场景；成功后刷新 overview，失败时记录 errorCode/message/traceId。 */
  async function runScenario(
    scenarioId: string,
    options?: ApiCallOptions,
  ): Promise<ConsoleScenarioDto | undefined> {
    const id = scenarioId.trim()
    if (!id) {
      return undefined
    }
    scenarioRunningId.value = id
    lastScenarioId.value = id
    scenarioResult.value = null
    scenarioError.value = null
    try {
      const result = await runConsoleScenario(id, options)
      scenarioResult.value = result
      scenarioRunningId.value = null
      await refresh()
      return result
    } catch (caught) {
      scenarioError.value = normalizeApiError(caught)
      scenarioRunningId.value = null
      return undefined
    }
  }

  /** 仅清空 seed 操作反馈。 */
  function clearSeedFeedback(): void {
    seedResult.value = null
    seedError.value = null
  }

  /** 清空 seed 与场景操作反馈。 */
  function clearFeedback(): void {
    seedResult.value = null
    seedError.value = null
    scenarioResult.value = null
    scenarioError.value = null
    lastScenarioId.value = null
  }

  return {
    tenantId,
    userId,
    role,
    apiBaseUrl,
    useProxy,
    proxyTarget,
    serviceTokenConfigured,
    version,
    contextKey,
    connection,
    overview,
    overviewLoading,
    overviewError,
    seeding,
    seedResult,
    seedError,
    scenarioRunningId,
    lastScenarioId,
    scenarioResult,
    scenarioError,
    syncFromEnv,
    refresh,
    applyOverrides,
    setTenantId,
    setUserId,
    setRole,
    setApiBaseUrl,
    resetOverrides,
    seedDemo,
    runScenario,
    clearSeedFeedback,
    clearFeedback,
  }
})
