import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import {
  clearRuntimeOverrides,
  getHarnessEnv,
  HARNESS_OVERRIDE_STORAGE_KEY,
  resolveHarnessEnv,
  saveRuntimeOverrides,
} from '../src/config/env'
import { useContextStore } from '../src/stores/context'
import type {
  ConsoleDemoSeedDto,
  ConsoleOverviewDto,
  ConsoleScenarioDto,
} from '../src/api/types'

type GlobalWithEnv = typeof globalThis & { __HARNESS_ENV__?: Record<string, unknown> }

function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  })
}

function overviewPayload(overrides: Partial<ConsoleOverviewDto> = {}): ConsoleOverviewDto {
  return {
    profile: 'local',
    tenantId: 'injected-tenant',
    userId: 'injected-user',
    role: 'TENANT_ADMIN',
    demoTenant: 'demo-tenant',
    serviceTokenEnabled: true,
    demoSeeded: true,
    capabilities: ['agent', 'governance'],
    agentCount: 3,
    executionCount: 2,
    sessionCount: 1,
    toolCount: 5,
    executableToolCount: 3,
    planOnlyToolCount: 2,
    approvalCount: 1,
    pendingApprovalCount: 0,
    decisionCount: 4,
    credentialCount: 2,
    keyCount: 1,
    enabledKeyCount: 1,
    memoryCount: 6,
    memoryCounts: { l0: 1, l1: 2, l2: 2, l3: 1, total: 6 },
    documentCount: 2,
    datasetCount: 2,
    evaluationTaskCount: 2,
    alertCount: 1,
    protocolEnabledCount: 3,
    a2aTaskCount: 1,
    a2aChainCount: 1,
    aguiRunCount: 1,
    aguiPendingApprovalCount: 0,
    sseConnections: 0,
    traceCount: 4,
    ...overrides,
  }
}

function demoSeedPayload(overrides: Partial<ConsoleDemoSeedDto> = {}): ConsoleDemoSeedDto {
  return {
    tenantId: 'demo-tenant',
    alreadySeeded: false,
    toolIds: ['console_l3_wipe_tool'],
    agentIds: ['report-gen'],
    documentIds: ['doc-1'],
    memoryCounts: { l0: 1, l1: 2, l2: 2, l3: 1, total: 6 },
    sessionId: 'session-1',
    commandId: 'command-1',
    keyId: 'key-1',
    maskedKey: 'sk-***',
    ragDatasetId: 'ds-rag',
    agentDatasetId: 'ds-agent',
    mappingId: 'map-1',
    baselineTaskId: 'task-1',
    baselineReportId: 'report-1',
    executionId: 'exec-1',
    traceId: 'trace-seed',
    counts: { tools: 1, agents: 1 },
    generatedAt: '2026-01-01T00:00:00Z',
    ...overrides,
  }
}

function scenarioPayload(overrides: Partial<ConsoleScenarioDto> = {}): ConsoleScenarioDto {
  return {
    scenarioId: 'l3-block',
    status: 'COMPLETED',
    summary: 'L3 阻断场景完成',
    entities: { decisionId: 'dec-1' },
    details: { steps: 3 },
    ...overrides,
  }
}

describe('env 运行时 localStorage 覆盖', () => {
  beforeEach(() => {
    localStorage.clear()
    ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {
      apiBaseUrl: 'http://injected.example:8080',
      tenantId: 'injected-tenant',
      userId: 'injected-user',
      role: 'TENANT_ADMIN',
      serviceToken: 'injected-token',
      useProxy: false,
      proxyTarget: '',
    }
  })

  afterEach(() => {
    delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
    localStorage.clear()
  })

  it('运行时覆盖优先于注入值且空白字段不生效', () => {
    const saved = saveRuntimeOverrides({ tenantId: 'runtime-tenant', userId: '   ', role: '' })
    expect(saved.tenantId).toBe('runtime-tenant')
    expect(saved.userId).toBeUndefined()
    const env = resolveHarnessEnv()
    expect(env.tenantId).toBe('runtime-tenant')
    expect(env.userId).toBe('injected-user')
    expect(env.role).toBe('TENANT_ADMIN')
    expect(env.apiBaseUrl).toBe('http://injected.example:8080')
  })

  it('多次保存会合并覆盖字段并可清除回退注入值', () => {
    saveRuntimeOverrides({ tenantId: 'runtime-tenant' })
    saveRuntimeOverrides({ apiBaseUrl: 'http://runtime.example:8080/' })
    const stored = JSON.parse(localStorage.getItem(HARNESS_OVERRIDE_STORAGE_KEY) || '{}')
    expect(stored.tenantId).toBe('runtime-tenant')
    expect(stored.apiBaseUrl).toBe('http://runtime.example:8080/')

    const env = resolveHarnessEnv()
    expect(env.tenantId).toBe('runtime-tenant')
    expect(env.apiBaseUrl).toBe('http://runtime.example:8080')

    clearRuntimeOverrides()
    const fallback = resolveHarnessEnv()
    expect(fallback.tenantId).toBe('injected-tenant')
    expect(fallback.apiBaseUrl).toBe('http://injected.example:8080')
  })

  it('服务令牌不可通过 localStorage 覆盖', () => {
    localStorage.setItem(
      HARNESS_OVERRIDE_STORAGE_KEY,
      JSON.stringify({ serviceToken: 'local-token', tenantId: 'runtime-tenant' }),
    )
    const env = getHarnessEnv()
    expect(env.serviceToken).toBe('injected-token')
    expect(env.tenantId).toBe('runtime-tenant')
  })

  it('非法 localStorage 内容被忽略并回退注入值', () => {
    localStorage.setItem(HARNESS_OVERRIDE_STORAGE_KEY, 'not-json')
    const env = getHarnessEnv()
    expect(env.tenantId).toBe('injected-tenant')
    expect(env.apiBaseUrl).toBe('http://injected.example:8080')
  })
})

describe('context store 租户上下文与连接状态', () => {
  const fetchMock = vi.fn()

  function requestCall(index = -1): {
    url: string
    headers: Record<string, string>
    method: string
  } {
    const call = index >= 0 ? fetchMock.mock.calls[index] : fetchMock.mock.calls.at(-1)
    expect(call).toBeDefined()
    const init = call![1] as RequestInit
    return {
      url: String(call![0]),
      headers: init.headers as Record<string, string>,
      method: String(init.method ?? 'GET'),
    }
  }

  beforeEach(() => {
    localStorage.clear()
    ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {
      apiBaseUrl: 'http://injected.example:8080',
      tenantId: 'injected-tenant',
      userId: 'injected-user',
      role: 'TENANT_ADMIN',
      serviceToken: 'injected-token',
      useProxy: false,
      proxyTarget: '',
    }
    setActivePinia(createPinia())
    fetchMock.mockReset()
    fetchMock.mockImplementation(() => Promise.resolve(jsonResponse(overviewPayload())))
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
    localStorage.clear()
  })

  it('初始化时读取注入配置与 localStorage 覆盖且不自动发起请求', () => {
    saveRuntimeOverrides({ tenantId: 'runtime-tenant', role: 'tenant_user' })
    const store = useContextStore()

    expect(store.tenantId).toBe('runtime-tenant')
    expect(store.userId).toBe('injected-user')
    expect(store.role).toBe('TENANT_USER')
    expect(store.apiBaseUrl).toBe('http://injected.example:8080')
    expect(store.useProxy).toBe(false)
    expect(store.serviceTokenConfigured).toBe(true)
    expect(store.connection.status).toBe('unknown')
    expect(store.connection.error).toBeNull()
    expect(store.overview).toBeNull()
    expect(store.overviewLoading).toBe(false)
    expect(store.version).toBe(0)
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('切换租户/用户/角色后请求头变化并刷新概览', async () => {
    const store = useContextStore()
    fetchMock.mockImplementation((_url: string, init: RequestInit) => {
      const headers = init.headers as Record<string, string>
      return Promise.resolve(
        jsonResponse(
          overviewPayload({
            tenantId: headers['X-Tenant-Id'],
            userId: headers['X-User-Id'],
            role: headers['X-Role'],
          }),
        ),
      )
    })

    await store.setTenantId('tenant-b')
    expect(fetchMock).toHaveBeenCalledTimes(1)
    const first = requestCall(0)
    expect(first.url).toBe('http://injected.example:8080/api/console/overview')
    expect(first.method).toBe('GET')
    expect(first.headers['X-Tenant-Id']).toBe('tenant-b')
    expect(first.headers['X-User-Id']).toBe('injected-user')
    expect(first.headers['X-Role']).toBe('TENANT_ADMIN')
    expect(first.headers['X-Service-Token']).toBe('injected-token')
    expect(first.headers['X-Trace-Id']).toBeTruthy()
    expect(store.tenantId).toBe('tenant-b')
    expect(store.version).toBe(1)
    expect(store.overview?.tenantId).toBe('tenant-b')
    expect(store.connection.status).toBe('online')
    expect(store.connection.error).toBeNull()
    expect(store.overviewError).toBeNull()
    expect(store.overviewLoading).toBe(false)
    expect(getHarnessEnv().tenantId).toBe('tenant-b')

    await store.setUserId('user-2')
    expect(fetchMock).toHaveBeenCalledTimes(2)
    const second = requestCall(1)
    expect(second.url).toBe('http://injected.example:8080/api/console/overview')
    expect(second.headers['X-Tenant-Id']).toBe('tenant-b')
    expect(second.headers['X-User-Id']).toBe('user-2')
    expect(second.headers['X-Role']).toBe('TENANT_ADMIN')
    expect(store.userId).toBe('user-2')
    expect(store.version).toBe(2)
    expect(store.overview?.userId).toBe('user-2')
    expect(getHarnessEnv().userId).toBe('user-2')

    await store.setRole('tenant_user')
    expect(fetchMock).toHaveBeenCalledTimes(3)
    const third = requestCall(2)
    expect(third.headers['X-Role']).toBe('TENANT_USER')
    expect(third.headers['X-User-Id']).toBe('user-2')
    expect(store.role).toBe('TENANT_USER')
    expect(store.overview?.role).toBe('TENANT_USER')
    expect(store.version).toBe(3)

    await store.setUserId('   ')
    expect(fetchMock).toHaveBeenCalledTimes(3)
    expect(store.userId).toBe('user-2')
    expect(store.version).toBe(3)
  })

  it('网络不可达时置为离线，恢复后回到在线并记录概览', async () => {
    const store = useContextStore()
    fetchMock.mockRejectedValueOnce(new TypeError('fetch failed'))

    const failed = await store.refresh()
    expect(failed).toBeUndefined()
    expect(store.connection.status).toBe('offline')
    expect(store.connection.error?.errorCode).toBe('NETWORK_ERROR')
    expect(store.connection.error?.status).toBe(0)
    expect(store.connection.checkedAt).not.toBeNull()
    expect(store.overviewError?.errorCode).toBe('NETWORK_ERROR')
    expect(store.overview).toBeNull()
    expect(store.overviewLoading).toBe(false)

    fetchMock.mockResolvedValueOnce(jsonResponse(overviewPayload({ demoSeeded: true })))
    const recovered = await store.refresh()
    expect(recovered?.demoSeeded).toBe(true)
    expect(store.connection.status).toBe('online')
    expect(store.connection.error).toBeNull()
    expect(store.overviewError).toBeNull()
    expect(store.overview?.demoSeeded).toBe(true)
  })

  it('HTTP 错误响应视为后端在线并记录 overviewError', async () => {
    const store = useContextStore()
    fetchMock.mockResolvedValueOnce(
      jsonResponse(
        {
          error: { code: 500, errorCode: 'INTERNAL_ERROR', message: '服务异常' },
          traceId: 'trace-500',
        },
        500,
      ),
    )
    const result = await store.refresh()
    expect(result).toBeUndefined()
    expect(store.connection.status).toBe('online')
    expect(store.connection.error).toBeNull()
    expect(store.overviewError?.errorCode).toBe('INTERNAL_ERROR')
    expect(store.overviewError?.status).toBe(500)
    expect(store.overviewError?.traceId).toBe('trace-500')
    expect(store.overviewError?.toDisplayText()).toContain('服务异常')
    expect(store.overviewLoading).toBe(false)
  })

  it('seedDemo 与 runScenario 成功时记录结果并刷新 overview', async () => {
    const store = useContextStore()
    fetchMock.mockImplementation((url: string) => {
      const target = String(url)
      if (target.endsWith('/api/console/demo/seed')) {
        return Promise.resolve(jsonResponse(demoSeedPayload()))
      }
      if (target.endsWith('/api/console/demo/scenarios/l3-block')) {
        return Promise.resolve(
          jsonResponse(scenarioPayload({ scenarioId: 'l3-block', status: 'COMPLETED' })),
        )
      }
      return Promise.resolve(jsonResponse(overviewPayload({ demoSeeded: true })))
    })

    const seed = await store.seedDemo()
    expect(seed?.tenantId).toBe('demo-tenant')
    expect(store.seedResult?.tenantId).toBe('demo-tenant')
    expect(store.seeding).toBe(false)
    expect(store.seedError).toBeNull()
    expect(store.connection.status).toBe('online')
    expect(fetchMock).toHaveBeenCalledTimes(2)
    expect(requestCall(0).url).toMatch(/\/api\/console\/demo\/seed$/)
    expect(requestCall(0).method).toBe('POST')
    expect(requestCall(1).url).toMatch(/\/api\/console\/overview$/)

    const scenario = await store.runScenario('l3-block')
    expect(scenario?.status).toBe('COMPLETED')
    expect(store.scenarioResult?.status).toBe('COMPLETED')
    expect(store.lastScenarioId).toBe('l3-block')
    expect(store.scenarioRunningId).toBeNull()
    expect(store.scenarioError).toBeNull()
    expect(fetchMock).toHaveBeenCalledTimes(4)
    expect(requestCall(2).url).toMatch(/\/api\/console\/demo\/scenarios\/l3-block$/)
    expect(requestCall(2).method).toBe('POST')
    expect(requestCall(3).url).toMatch(/\/api\/console\/overview$/)
  })

  it('场景执行失败时记录错误并保留最后场景标识', async () => {
    const store = useContextStore()
    fetchMock.mockResolvedValueOnce(
      jsonResponse(
        {
          error: { code: 404, errorCode: 'SCENARIO_NOT_FOUND', message: '未知场景' },
          traceId: 'trace-sc',
        },
        404,
      ),
    )
    const result = await store.runScenario('unknown')
    expect(result).toBeUndefined()
    expect(store.scenarioResult).toBeNull()
    expect(store.scenarioError?.errorCode).toBe('SCENARIO_NOT_FOUND')
    expect(store.scenarioError?.status).toBe(404)
    expect(store.scenarioError?.traceId).toBe('trace-sc')
    expect(store.lastScenarioId).toBe('unknown')
    expect(store.scenarioRunningId).toBeNull()

    await store.runScenario('   ')
    expect(fetchMock).toHaveBeenCalledTimes(1)
  })

  it('resetOverrides 清除运行时覆盖并回退注入值', async () => {
    const store = useContextStore()
    await store.setTenantId('tenant-b')
    await store.setApiBaseUrl('http://runtime.example:8080/')
    expect(store.tenantId).toBe('tenant-b')
    expect(store.apiBaseUrl).toBe('http://runtime.example:8080')
    expect(store.version).toBe(2)

    await store.resetOverrides()
    expect(store.tenantId).toBe('injected-tenant')
    expect(store.apiBaseUrl).toBe('http://injected.example:8080')
    expect(store.version).toBe(3)
    expect(getHarnessEnv().tenantId).toBe('injected-tenant')
    expect(requestCall().url).toBe('http://injected.example:8080/api/console/overview')
  })
})
