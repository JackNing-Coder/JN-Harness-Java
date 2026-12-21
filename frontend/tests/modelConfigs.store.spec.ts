import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { nextTick } from 'vue'
import {
  createModelConfig,
  deleteModelConfig,
  disableModelConfig,
  enableModelConfig,
  getLlmMode,
  listModelConfigs,
  testModelConfig,
  updateLlmMode,
  updateModelConfig,
} from '../src/api/console'
import type { LlmModeSetting, ModelConfig, ModelConfigTestResult } from '../src/api/types'
import { useContextStore } from '../src/stores/context'
import {
  MODEL_CONFIG_RECENT_PREFIX,
  MODEL_CONFIG_SELECTED_PREFIX,
  MODEL_FALLBACK_NOTICE,
  MODE_FALLBACK_NOTICE,
  useModelConfigsStore,
} from '../src/stores/modelConfigs'

type GlobalWithEnv = typeof globalThis & { __HARNESS_ENV__?: Record<string, unknown> }

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function modelConfig(
  configId: string,
  overrides: Partial<ModelConfig> = {},
): ModelConfig {
  return {
    configId,
    name: `配置 ${configId}`,
    provider: 'deepseek',
    baseUrl: 'https://api.deepseek.com/v1',
    model: 'deepseek-chat',
    maskedApiKey: 'sk-***abcd',
    hasApiKey: true,
    enabled: true,
    logicalModelId: `custom:${configId}`,
    createdAt: '2026-01-01T00:00:00Z',
    updatedAt: '2026-01-01T00:00:00Z',
    ...overrides,
  }
}

function listPayload(items: ModelConfig[]): { items: ModelConfig[]; total: number } {
  return { items, total: items.length }
}

function modePayload(overrides: Partial<LlmModeSetting> = {}): LlmModeSetting {
  return {
    mode: 'stub',
    platformModelConfigId: null,
    platformModelConfigName: null,
    updatedAt: '2026-01-01T00:00:00Z',
    ...overrides,
  }
}

function testResultPayload(overrides: Partial<ModelConfigTestResult> = {}): ModelConfigTestResult {
  return {
    configId: 'cfg-1',
    ok: true,
    durationMs: 123,
    actualModel: 'deepseek-chat',
    backendId: 'custom-cfg-1',
    ...overrides,
  }
}

function requestCall(
  fetchMock: ReturnType<typeof vi.fn>,
  index = -1,
): {
  url: string
  method: string
  headers: Record<string, string>
  body: unknown
} {
  const call = index >= 0 ? fetchMock.mock.calls[index] : fetchMock.mock.calls.at(-1)
  expect(call).toBeDefined()
  const init = (call![1] ?? {}) as RequestInit
  const rawBody = init.body
  return {
    url: String(call![0]),
    method: String(init.method ?? 'GET').toUpperCase(),
    headers: (init.headers ?? {}) as Record<string, string>,
    body: typeof rawBody === 'string' ? JSON.parse(rawBody) : undefined,
  }
}

const BASE = 'http://injected.example:8080'

function installInjectedEnv(): void {
  ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {
    apiBaseUrl: BASE,
    tenantId: 'injected-tenant',
    userId: 'injected-user',
    role: 'TENANT_ADMIN',
    serviceToken: 'injected-token',
    useProxy: false,
    proxyTarget: '',
  }
}

describe('modelConfigs API 端点', () => {
  const fetchMock = vi.fn()

  beforeEach(() => {
    localStorage.clear()
    installInjectedEnv()
    fetchMock.mockReset()
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      const target = String(url)
      const method = String(init?.method ?? 'GET').toUpperCase()
      if (target.endsWith('/api/console/llm/mode')) {
        return Promise.resolve(jsonResponse(modePayload()))
      }
      if (target.endsWith('/test')) {
        return Promise.resolve(jsonResponse(testResultPayload()))
      }
      if (target.endsWith('/api/console/llm/model-configs') && method === 'GET') {
        return Promise.resolve(jsonResponse(listPayload([modelConfig('cfg-1')])))
      }
      return Promise.resolve(jsonResponse(modelConfig('cfg-1')))
    })
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
    localStorage.clear()
  })

  it('模型配置增删改查与启停测试端点', async () => {
    const list = await listModelConfigs()
    expect(list.total).toBe(1)
    expect(list.items[0].configId).toBe('cfg-1')
    expect(requestCall(fetchMock, 0).url).toBe(`${BASE}/api/console/llm/model-configs`)
    expect(requestCall(fetchMock, 0).method).toBe('GET')

    const payload = {
      name: 'DeepSeek 对话',
      provider: 'deepseek',
      model: 'deepseek-chat',
      apiKey: 'sk-secret',
      enabled: true,
    }
    await createModelConfig(payload)
    expect(requestCall(fetchMock, 1).url).toBe(`${BASE}/api/console/llm/model-configs`)
    expect(requestCall(fetchMock, 1).method).toBe('POST')
    expect(requestCall(fetchMock, 1).body).toEqual(payload)

    await updateModelConfig('cfg-1', { ...payload, apiKey: undefined })
    expect(requestCall(fetchMock, 2).url).toBe(`${BASE}/api/console/llm/model-configs/cfg-1`)
    expect(requestCall(fetchMock, 2).method).toBe('PUT')

    await deleteModelConfig('cfg-1')
    expect(requestCall(fetchMock, 3).url).toBe(`${BASE}/api/console/llm/model-configs/cfg-1`)
    expect(requestCall(fetchMock, 3).method).toBe('DELETE')

    await enableModelConfig('cfg-1')
    expect(requestCall(fetchMock, 4).url).toBe(
      `${BASE}/api/console/llm/model-configs/cfg-1/enable`,
    )
    expect(requestCall(fetchMock, 4).method).toBe('POST')

    await disableModelConfig('cfg-1')
    expect(requestCall(fetchMock, 5).url).toBe(
      `${BASE}/api/console/llm/model-configs/cfg-1/disable`,
    )
    expect(requestCall(fetchMock, 5).method).toBe('POST')

    const tested = await testModelConfig('cfg-1')
    expect(tested.ok).toBe(true)
    expect(requestCall(fetchMock, 6).url).toBe(
      `${BASE}/api/console/llm/model-configs/cfg-1/test`,
    )
    expect(requestCall(fetchMock, 6).method).toBe('POST')
  })

  it('平台默认调用模式查询与保存端点', async () => {
    const setting = await getLlmMode()
    expect(setting.mode).toBe('stub')
    expect(requestCall(fetchMock, 0).url).toBe(`${BASE}/api/console/llm/mode`)
    expect(requestCall(fetchMock, 0).method).toBe('GET')

    const modeBody = { mode: 'openai-compatible' as const, platformModelConfigId: 'cfg-1' }
    await updateLlmMode(modeBody)
    expect(requestCall(fetchMock, 1).url).toBe(`${BASE}/api/console/llm/mode`)
    expect(requestCall(fetchMock, 1).method).toBe('PUT')
    expect(requestCall(fetchMock, 1).body).toEqual(modeBody)
  })
})

describe('modelConfigs store 加载与选择', () => {
  const fetchMock = vi.fn()

  const fourConfigs = (): ModelConfig[] => [
    modelConfig('cfg-1', { name: 'DeepSeek 对话' }),
    modelConfig('cfg-2', { name: '通义千问', provider: 'qwen', model: 'qwen-plus' }),
    modelConfig('cfg-3', { name: '停用配置', enabled: false }),
    modelConfig('cfg-4', {
      name: '本地桩',
      provider: 'local-stub',
      baseUrl: 'stub://local',
      model: 'local-stub',
      maskedApiKey: '',
      hasApiKey: false,
    }),
  ]

  beforeEach(() => {
    localStorage.clear()
    installInjectedEnv()
    setActivePinia(createPinia())
    fetchMock.mockReset()
    fetchMock.mockImplementation(() =>
      Promise.resolve(jsonResponse(listPayload(fourConfigs()))),
    )
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
    localStorage.clear()
  })

  it('load 加载配置并派生启用/远端可用列表，未选择时显示平台默认', async () => {
    const store = useModelConfigsStore()
    expect(fetchMock).not.toHaveBeenCalled()
    expect(store.loading).toBe(false)
    expect(store.selectedLogicalModel).toBeNull()
    expect(store.selectedModelName).toBe('平台默认')

    const data = await store.load()
    expect(data?.total).toBe(4)
    expect(store.items).toHaveLength(4)
    expect(store.enabledItems.map((item) => item.configId)).toEqual(['cfg-1', 'cfg-2', 'cfg-4'])
    expect(store.remoteCapableItems.map((item) => item.configId)).toEqual(['cfg-1', 'cfg-2'])
    expect(store.selectedLogicalModel).toBeNull()
    expect(store.selectedConfig).toBeNull()
    expect(store.selectedModelName).toBe('平台默认')
    expect(store.recentItems).toEqual([])
    expect(store.fallbackNotice).toBeNull()
    expect(store.loading).toBe(false)
    expect(store.error).toBeNull()
    const call = requestCall(fetchMock, 0)
    expect(call.url).toBe(`${BASE}/api/console/llm/model-configs`)
    expect(call.headers['X-Tenant-Id']).toBe('injected-tenant')
  })

  it('selectModel 只允许启用配置，并按租户持久化选中值与最近使用', async () => {
    const store = useModelConfigsStore()
    await store.load()

    expect(store.selectModel('custom:cfg-1')).toBe(true)
    expect(store.selectedLogicalModel).toBe('custom:cfg-1')
    expect(store.selectedConfig?.configId).toBe('cfg-1')
    expect(store.selectedModelName).toBe('DeepSeek 对话')
    expect(localStorage.getItem(`${MODEL_CONFIG_SELECTED_PREFIX}injected-tenant`)).toBe(
      'custom:cfg-1',
    )
    expect(store.recentLogicalModels).toEqual(['custom:cfg-1'])
    expect(
      JSON.parse(localStorage.getItem(`${MODEL_CONFIG_RECENT_PREFIX}injected-tenant`) || '[]'),
    ).toEqual(['custom:cfg-1'])
    expect(store.recentItems.map((item) => item.configId)).toEqual(['cfg-1'])

    // 停用与不存在的配置不可选，且不改变当前选中
    expect(store.selectModel('custom:cfg-3')).toBe(false)
    expect(store.selectModel('custom:missing')).toBe(false)
    expect(store.selectedLogicalModel).toBe('custom:cfg-1')

    // 恢复平台默认会清除持久化选中值但保留最近使用
    expect(store.selectModel(null)).toBe(true)
    expect(store.selectedLogicalModel).toBeNull()
    expect(store.selectedModelName).toBe('平台默认')
    expect(localStorage.getItem(`${MODEL_CONFIG_SELECTED_PREFIX}injected-tenant`)).toBeNull()
    expect(store.recentLogicalModels).toEqual(['custom:cfg-1'])
    expect(store.fallbackNotice).toBeNull()
  })

  it('创建 store 时恢复当前租户的选中值与最近使用，加载后解析模型名称', async () => {
    localStorage.setItem(`${MODEL_CONFIG_SELECTED_PREFIX}injected-tenant`, 'custom:cfg-2')
    localStorage.setItem(
      `${MODEL_CONFIG_RECENT_PREFIX}injected-tenant`,
      JSON.stringify(['custom:cfg-2', 'custom:cfg-missing', 'custom:cfg-2']),
    )
    const store = useModelConfigsStore()
    expect(store.selectedLogicalModel).toBe('custom:cfg-2')
    expect(store.recentLogicalModels).toEqual(['custom:cfg-2', 'custom:cfg-missing'])
    expect(store.selectedModelName).toBe('平台默认')

    await store.load()
    expect(store.selectedConfig?.configId).toBe('cfg-2')
    expect(store.selectedModelName).toBe('通义千问')
    // 最近使用只返回仍启用的配置
    expect(store.recentItems.map((item) => item.configId)).toEqual(['cfg-2'])
    expect(store.fallbackNotice).toBeNull()
  })

  it('加载失败时记录统一错误体且保留空列表', async () => {
    fetchMock.mockResolvedValueOnce(
      jsonResponse(
        {
          error: { code: 500, errorCode: 'INTERNAL_ERROR', message: '服务异常' },
          traceId: 'trace-list-500',
        },
        500,
      ),
    )
    const store = useModelConfigsStore()
    const result = await store.load()
    expect(result).toBeUndefined()
    expect(store.items).toEqual([])
    expect(store.loading).toBe(false)
    expect(store.error?.errorCode).toBe('INTERNAL_ERROR')
    expect(store.error?.status).toBe(500)
    expect(store.error?.traceId).toBe('trace-list-500')
  })

  it('reset 重置列表、提示与模式设置状态', async () => {
    const store = useModelConfigsStore()
    await store.load()
    store.selectModel('custom:cfg-1')
    store.reset()
    expect(store.items).toEqual([])
    expect(store.fallbackNotice).toBeNull()
    expect(store.modeSetting).toBeNull()
    expect(store.modeError).toBeNull()
    expect(store.modeFallbackNotice).toBeNull()
    expect(store.modeSaving).toBe(false)
  })
})

describe('modelConfigs store 最近使用', () => {
  const fetchMock = vi.fn()

  beforeEach(() => {
    localStorage.clear()
    installInjectedEnv()
    setActivePinia(createPinia())
    fetchMock.mockReset()
    fetchMock.mockImplementation(() =>
      Promise.resolve(
        jsonResponse(
          listPayload([1, 2, 3, 4, 5, 6].map((index) => modelConfig(`cfg-${index}`))),
        ),
      ),
    )
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
    localStorage.clear()
  })

  it('最近使用去重置顶且最多保留 5 个，停用配置从 recentItems 过滤', async () => {
    const store = useModelConfigsStore()
    await store.load()

    for (const index of [1, 2, 3, 4, 5, 6]) {
      expect(store.selectModel(`custom:cfg-${index}`)).toBe(true)
    }
    expect(store.recentLogicalModels).toEqual([
      'custom:cfg-6',
      'custom:cfg-5',
      'custom:cfg-4',
      'custom:cfg-3',
      'custom:cfg-2',
    ])
    expect(store.recentItems.map((item) => item.configId)).toEqual([
      'cfg-6',
      'cfg-5',
      'cfg-4',
      'cfg-3',
      'cfg-2',
    ])
    expect(
      JSON.parse(localStorage.getItem(`${MODEL_CONFIG_RECENT_PREFIX}injected-tenant`) || '[]'),
    ).toEqual(store.recentLogicalModels)

    // 重复选择去重置顶，数量不超过 5
    expect(store.selectModel('custom:cfg-4')).toBe(true)
    expect(store.recentLogicalModels).toEqual([
      'custom:cfg-4',
      'custom:cfg-6',
      'custom:cfg-5',
      'custom:cfg-3',
      'custom:cfg-2',
    ])

    // recordRecent 去除首尾空白，空白标识被忽略
    store.recordRecent('  custom:cfg-1  ')
    expect(store.recentLogicalModels).toEqual([
      'custom:cfg-1',
      'custom:cfg-4',
      'custom:cfg-6',
      'custom:cfg-5',
      'custom:cfg-3',
    ])
    store.recordRecent('   ')
    expect(store.recentLogicalModels).toHaveLength(5)

    // 刷新后停用配置不再出现在最近使用列表中
    const refreshed = [1, 2, 3, 4, 5, 6].map((index) =>
      modelConfig(`cfg-${index}`, { enabled: index !== 1 }),
    )
    fetchMock.mockImplementationOnce(() =>
      Promise.resolve(jsonResponse(listPayload(refreshed))),
    )
    await store.refresh()
    expect(store.recentItems.map((item) => item.configId)).toEqual([
      'cfg-4',
      'cfg-6',
      'cfg-5',
      'cfg-3',
    ])
  })
})

describe('modelConfigs store 失效回退与租户切换', () => {
  const fetchMock = vi.fn()

  beforeEach(() => {
    localStorage.clear()
    installInjectedEnv()
    setActivePinia(createPinia())
    fetchMock.mockReset()
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
    localStorage.clear()
  })

  it('加载后选中项已停用则自动回退平台默认、清除持久化并提示', async () => {
    localStorage.setItem(`${MODEL_CONFIG_SELECTED_PREFIX}injected-tenant`, 'custom:cfg-1')
    localStorage.setItem(
      `${MODEL_CONFIG_RECENT_PREFIX}injected-tenant`,
      JSON.stringify(['custom:cfg-1', 'custom:cfg-2']),
    )
    fetchMock.mockResolvedValueOnce(
      jsonResponse(
        listPayload([
          modelConfig('cfg-1', { enabled: false }),
          modelConfig('cfg-2', { enabled: true }),
        ]),
      ),
    )
    const store = useModelConfigsStore()
    expect(store.selectedLogicalModel).toBe('custom:cfg-1')

    await store.load()
    expect(store.selectedLogicalModel).toBeNull()
    expect(store.selectedConfig).toBeNull()
    expect(store.selectedModelName).toBe('平台默认')
    expect(store.fallbackNotice).toBe(MODEL_FALLBACK_NOTICE)
    expect(MODEL_FALLBACK_NOTICE).toBe('所选模型已停用或删除，已切换为平台默认')
    expect(localStorage.getItem(`${MODEL_CONFIG_SELECTED_PREFIX}injected-tenant`)).toBeNull()
    expect(store.recentItems.map((item) => item.configId)).toEqual(['cfg-2'])

    store.clearFallbackNotice()
    expect(store.fallbackNotice).toBeNull()
  })

  it('刷新后选中项被删除则自动回退并提示', async () => {
    localStorage.setItem(`${MODEL_CONFIG_SELECTED_PREFIX}injected-tenant`, 'custom:cfg-2')
    fetchMock.mockResolvedValueOnce(
      jsonResponse(listPayload([modelConfig('cfg-1'), modelConfig('cfg-2')])),
    )
    const store = useModelConfigsStore()
    await store.load()
    expect(store.selectedModelName).toBe('配置 cfg-2')
    expect(store.fallbackNotice).toBeNull()

    fetchMock.mockResolvedValueOnce(jsonResponse(listPayload([modelConfig('cfg-1')])))
    await store.refresh()
    expect(store.selectedLogicalModel).toBeNull()
    expect(store.selectedModelName).toBe('平台默认')
    expect(store.fallbackNotice).toBe(MODEL_FALLBACK_NOTICE)
    expect(localStorage.getItem(`${MODEL_CONFIG_SELECTED_PREFIX}injected-tenant`)).toBeNull()
  })

  it('租户切换时清空旧列表、恢复新租户选中与最近使用并重新加载', async () => {
    localStorage.setItem(`${MODEL_CONFIG_SELECTED_PREFIX}tenant-b`, 'custom:b-1')
    localStorage.setItem(
      `${MODEL_CONFIG_RECENT_PREFIX}tenant-b`,
      JSON.stringify(['custom:b-1']),
    )
    fetchMock.mockImplementation((_url: string, init: RequestInit) => {
      const headers = init.headers as Record<string, string>
      if (headers['X-Tenant-Id'] === 'tenant-b') {
        return Promise.resolve(
          jsonResponse(
            listPayload([
              modelConfig('b-1', {
                name: 'B 专属模型',
                logicalModelId: 'custom:b-1',
                provider: 'qwen',
              }),
            ]),
          ),
        )
      }
      return Promise.resolve(jsonResponse(listPayload([modelConfig('cfg-1')])))
    })

    const contextStore = useContextStore()
    const store = useModelConfigsStore()
    await store.load()
    expect(store.items.map((item) => item.configId)).toEqual(['cfg-1'])
    expect(store.selectModel('custom:cfg-1')).toBe(true)
    expect(fetchMock).toHaveBeenCalledTimes(1)

    await contextStore.applyOverrides({ tenantId: 'tenant-b' }, { refresh: false })
    await nextTick()
    await vi.waitFor(() => {
      expect(store.items.map((item) => item.configId)).toEqual(['b-1'])
    })

    expect(fetchMock).toHaveBeenCalledTimes(2)
    const second = requestCall(fetchMock, 1)
    expect(second.url).toBe(`${BASE}/api/console/llm/model-configs`)
    expect(second.headers['X-Tenant-Id']).toBe('tenant-b')

    expect(store.selectedLogicalModel).toBe('custom:b-1')
    expect(store.selectedModelName).toBe('B 专属模型')
    expect(store.recentLogicalModels).toEqual(['custom:b-1'])
    expect(store.recentItems.map((item) => item.configId)).toEqual(['b-1'])
    expect(store.fallbackNotice).toBeNull()
    expect(store.loading).toBe(false)
    expect(localStorage.getItem(`${MODEL_CONFIG_SELECTED_PREFIX}injected-tenant`)).toBe(
      'custom:cfg-1',
    )
    expect(localStorage.getItem(`${MODEL_CONFIG_SELECTED_PREFIX}tenant-b`)).toBe('custom:b-1')
  })
})

describe('modelConfigs store 平台默认调用模式', () => {
  const fetchMock = vi.fn()

  beforeEach(() => {
    localStorage.clear()
    installInjectedEnv()
    setActivePinia(createPinia())
    fetchMock.mockReset()
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
    localStorage.clear()
  })

  it('loadMode 加载当前模式，远端回退为 stub 时提示并在恢复后清除', async () => {
    const store = useModelConfigsStore()
    fetchMock.mockResolvedValueOnce(
      jsonResponse(
        modePayload({
          mode: 'openai-compatible',
          platformModelConfigId: 'cfg-1',
          platformModelConfigName: 'DeepSeek 对话',
        }),
      ),
    )
    await store.loadMode()
    expect(store.modeLoading).toBe(false)
    expect(store.modeError).toBeNull()
    expect(store.modeFallbackNotice).toBeNull()
    expect(store.modeSetting).toEqual({
      mode: 'openai-compatible',
      platformModelConfigId: 'cfg-1',
      platformModelConfigName: 'DeepSeek 对话',
      updatedAt: '2026-01-01T00:00:00Z',
    })
    expect(requestCall(fetchMock, 0).url).toBe(`${BASE}/api/console/llm/mode`)
    expect(requestCall(fetchMock, 0).method).toBe('GET')

    // 之前为 openai-compatible，重新加载返回 stub 视为自动回退
    fetchMock.mockResolvedValueOnce(jsonResponse(modePayload({ mode: 'stub' })))
    await store.loadMode()
    expect(store.modeSetting?.mode).toBe('stub')
    expect(store.modeFallbackNotice).toBe(MODE_FALLBACK_NOTICE)

    store.clearModeFallbackNotice()
    expect(store.modeFallbackNotice).toBeNull()

    fetchMock.mockResolvedValueOnce(jsonResponse(modePayload({ mode: 'stub' })))
    await store.loadMode()
    expect(store.modeFallbackNotice).toBeNull()

    fetchMock.mockResolvedValueOnce(
      jsonResponse(
        modePayload({
          mode: 'openai-compatible',
          platformModelConfigId: 'cfg-1',
          platformModelConfigName: 'DeepSeek 对话',
        }),
      ),
    )
    await store.loadMode()
    expect(store.modeSetting?.mode).toBe('openai-compatible')
    expect(store.modeFallbackNotice).toBeNull()
  })

  it('loadMode 首次加载即为 stub 时不提示回退', async () => {
    const store = useModelConfigsStore()
    fetchMock.mockResolvedValueOnce(jsonResponse(modePayload({ mode: 'stub' })))
    await store.loadMode()
    expect(store.modeSetting?.mode).toBe('stub')
    expect(store.modeFallbackNotice).toBeNull()
  })

  it('saveMode 保存中置 modeSaving，成功后同步模式并刷新配置列表', async () => {
    fetchMock.mockResolvedValueOnce(
      jsonResponse(listPayload([modelConfig('cfg-1'), modelConfig('cfg-2')])),
    )
    const store = useModelConfigsStore()
    await store.load()
    expect(store.selectModel('custom:cfg-2')).toBe(true)

    fetchMock.mockResolvedValueOnce(jsonResponse(modePayload({ mode: 'stub' })))
    await store.loadMode()

    let resolvePut!: (value: Response) => void
    const putPromise = new Promise<Response>((resolve) => {
      resolvePut = resolve
    })
    fetchMock.mockImplementationOnce(() => putPromise)

    const saving = store.saveMode({ mode: 'openai-compatible', platformModelConfigId: 'cfg-1' })
    expect(store.modeSaving).toBe(true)
    expect(store.modeError).toBeNull()
    expect(store.modeFallbackNotice).toBeNull()

    resolvePut(
      jsonResponse(
        modePayload({
          mode: 'openai-compatible',
          platformModelConfigId: 'cfg-1',
          platformModelConfigName: '配置 cfg-1',
          updatedAt: '2026-01-02T00:00:00Z',
        }),
      ),
    )
    fetchMock.mockResolvedValueOnce(jsonResponse(listPayload([modelConfig('cfg-1')])))
    const result = await saving
    expect(result?.mode).toBe('openai-compatible')
    expect(store.modeSaving).toBe(false)
    expect(store.modeError).toBeNull()
    expect(store.modeFallbackNotice).toBeNull()
    expect(store.modeSetting).toEqual({
      mode: 'openai-compatible',
      platformModelConfigId: 'cfg-1',
      platformModelConfigName: '配置 cfg-1',
      updatedAt: '2026-01-02T00:00:00Z',
    })

    // 先 PUT 模式再 GET 刷新配置列表
    expect(fetchMock).toHaveBeenCalledTimes(4)
    const putCall = requestCall(fetchMock, 2)
    expect(putCall.url).toBe(`${BASE}/api/console/llm/mode`)
    expect(putCall.method).toBe('PUT')
    expect(putCall.body).toEqual({ mode: 'openai-compatible', platformModelConfigId: 'cfg-1' })
    const refreshCall = requestCall(fetchMock, 3)
    expect(refreshCall.url).toBe(`${BASE}/api/console/llm/model-configs`)
    expect(refreshCall.method).toBe('GET')

    // 刷新后的列表中被停用的选中项自动回退并提示
    expect(store.items.map((item) => item.configId)).toEqual(['cfg-1'])
    expect(store.selectedLogicalModel).toBeNull()
    expect(store.selectedModelName).toBe('平台默认')
    expect(store.fallbackNotice).toBe(MODEL_FALLBACK_NOTICE)
  })

  it('saveMode 请求与响应模式不一致时提示自动回退', async () => {
    const store = useModelConfigsStore()
    fetchMock.mockResolvedValueOnce(
      jsonResponse(
        modePayload({ mode: 'stub', updatedAt: '2026-01-02T00:00:00Z' }),
      ),
    )
    fetchMock.mockResolvedValueOnce(jsonResponse(listPayload([modelConfig('cfg-1')])))
    const result = await store.saveMode({
      mode: 'openai-compatible',
      platformModelConfigId: 'cfg-1',
    })
    expect(result?.mode).toBe('stub')
    expect(store.modeSetting?.mode).toBe('stub')
    expect(store.modeFallbackNotice).toBe(MODE_FALLBACK_NOTICE)
    expect(store.modeSaving).toBe(false)
    expect(store.modeError).toBeNull()
  })

  it('saveMode 失败记录统一错误体、保留原模式且不刷新配置列表', async () => {
    const store = useModelConfigsStore()
    fetchMock.mockResolvedValueOnce(
      jsonResponse(
        modePayload({
          mode: 'openai-compatible',
          platformModelConfigId: 'cfg-1',
          platformModelConfigName: '配置 cfg-1',
        }),
      ),
    )
    await store.loadMode()

    fetchMock.mockResolvedValueOnce(
      jsonResponse(
        {
          error: {
            code: 400,
            errorCode: 'VALIDATION_ERROR',
            message: '请选择远端模型配置',
          },
          traceId: 'trace-mode-400',
        },
        400,
      ),
    )
    const result = await store.saveMode({
      mode: 'openai-compatible',
      platformModelConfigId: null,
    })
    expect(result).toBeUndefined()
    expect(store.modeSaving).toBe(false)
    expect(store.modeError?.errorCode).toBe('VALIDATION_ERROR')
    expect(store.modeError?.status).toBe(400)
    expect(store.modeError?.traceId).toBe('trace-mode-400')
    expect(store.modeError?.message).toBe('请选择远端模型配置')
    expect(store.modeError?.toDisplayText()).toContain('请选择远端模型配置')
    expect(store.modeSetting?.mode).toBe('openai-compatible')
    expect(store.modeSetting?.platformModelConfigId).toBe('cfg-1')
    expect(store.modeFallbackNotice).toBeNull()
    // 仅 loadMode + 失败的 saveMode 两次请求，不触发配置列表刷新
    expect(fetchMock).toHaveBeenCalledTimes(2)

    store.clearModeError()
    expect(store.modeError).toBeNull()
  })
})
