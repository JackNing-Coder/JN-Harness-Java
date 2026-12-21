import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, RouterLinkStub, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia, type Pinia } from 'pinia'
import ModelConfigView from '../src/views/ModelConfigView.vue'
import type {
  LlmCallMode,
  LlmModePayload,
  LlmModeSetting,
  ModelConfig,
} from '../src/api/types'
import { MODE_FALLBACK_NOTICE } from '../src/stores/modelConfigs'

type GlobalWithEnv = typeof globalThis & { __HARNESS_ENV__?: Record<string, unknown> }

const TENANT_ID = 'demo-tenant'
const BASE = 'http://injected.example:8080'
const MODE_URL = `${BASE}/api/console/llm/mode`
const CONFIGS_URL = `${BASE}/api/console/llm/model-configs`

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function installInjectedEnv(): void {
  ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {
    apiBaseUrl: BASE,
    tenantId: TENANT_ID,
    userId: 'demo-user',
    role: 'TENANT_ADMIN',
    serviceToken: '',
    useProxy: false,
    proxyTarget: '',
  }
}

function modelConfig(configId: string, overrides: Partial<ModelConfig> = {}): ModelConfig {
  return {
    configId,
    name: `配置 ${configId}`,
    provider: 'deepseek',
    baseUrl: 'https://api.deepseek.com/v1',
    model: 'deepseek-chat',
    maskedApiKey: 'sk-***abcd',
    hasApiKey: true,
    enabled: true,
    logicalModelId: `custom:${TENANT_ID}:${configId}`,
    createdAt: '2026-01-01T00:00:00Z',
    updatedAt: '2026-01-01T00:00:00Z',
    ...overrides,
  }
}

const cfgDeepseek = modelConfig('cfg-deepseek', {
  name: 'DeepSeek 对话',
  provider: 'deepseek',
  model: 'deepseek-chat',
})
const cfgQwen = modelConfig('cfg-qwen', {
  name: '通义千问',
  provider: 'qwen',
  model: 'qwen-plus',
  baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1',
})
const cfgLocalStub = modelConfig('cfg-stub', {
  name: '本地桩模型',
  provider: 'local-stub',
  model: 'stub-model',
  baseUrl: 'stub://local',
  maskedApiKey: '',
  hasApiKey: false,
})
const cfgDisabled = modelConfig('cfg-disabled', {
  name: '已停用配置',
  provider: 'deepseek',
  model: 'deepseek-chat',
  enabled: false,
})

function modeSetting(overrides: Partial<LlmModeSetting> = {}): LlmModeSetting {
  return {
    mode: 'stub',
    platformModelConfigId: null,
    platformModelConfigName: null,
    updatedAt: '2026-01-01T08:00:00Z',
    ...overrides,
  }
}

interface RequestRecord {
  method: string
  url: string
  body?: unknown
}

interface ApiState {
  items: ModelConfig[]
  mode: LlmModeSetting
  requests: RequestRecord[]
}

interface ApiOverrides {
  onPutMode?: (body: LlmModePayload, state: ApiState) => Response | undefined
}

function createApiState(overrides: Partial<Pick<ApiState, 'items' | 'mode'>> = {}): ApiState {
  return {
    items: overrides.items ?? [],
    mode: overrides.mode ?? modeSetting(),
    requests: [],
  }
}

function applyModePayload(payload: LlmModePayload, state: ApiState): LlmModeSetting {
  if (payload.mode !== 'openai-compatible') {
    return modeSetting({ updatedAt: '2026-02-02T10:00:00Z' })
  }
  const target = state.items.find((item) => item.configId === payload.platformModelConfigId)
  if (!target || !target.enabled || target.provider === 'local-stub') {
    return modeSetting({ updatedAt: '2026-02-02T10:00:00Z' })
  }
  return modeSetting({
    mode: 'openai-compatible',
    platformModelConfigId: target.configId,
    platformModelConfigName: target.name,
    updatedAt: '2026-02-02T10:00:00Z',
  })
}

let pinia: Pinia
let wrappers: VueWrapper[] = []
const fetchMock = vi.fn()

function installApi(state: ApiState, overrides: ApiOverrides = {}): void {
  fetchMock.mockImplementation((url: string, init?: RequestInit) => {
    const target = String(url)
    const method = String(init?.method ?? 'GET').toUpperCase()
    const rawBody = init?.body
    const body = typeof rawBody === 'string' ? JSON.parse(rawBody) : undefined
    state.requests.push({ method, url: target, body })

    if (target.endsWith('/api/console/llm/model-configs') && method === 'GET') {
      return Promise.resolve(jsonResponse({ items: state.items, total: state.items.length }))
    }

    const disableMatch = target.match(/\/api\/console\/llm\/model-configs\/([^/]+)\/disable$/)
    if (disableMatch && method === 'POST') {
      const configId = decodeURIComponent(disableMatch[1])
      const targetConfig = state.items.find((item) => item.configId === configId)
      if (targetConfig) {
        targetConfig.enabled = false
        // 后端在停用当前平台远端配置时自动回退为 stub
        if (
          state.mode.mode === 'openai-compatible' &&
          state.mode.platformModelConfigId === configId
        ) {
          state.mode = modeSetting({ updatedAt: '2026-02-03T10:00:00Z' })
        }
      }
      return Promise.resolve(jsonResponse(targetConfig ?? {}))
    }

    if (target.endsWith('/api/console/llm/mode') && method === 'GET') {
      return Promise.resolve(jsonResponse(state.mode))
    }

    if (target.endsWith('/api/console/llm/mode') && method === 'PUT') {
      const custom = overrides.onPutMode?.(body as LlmModePayload, state)
      if (custom) {
        return Promise.resolve(custom)
      }
      state.mode = applyModePayload(body as LlmModePayload, state)
      return Promise.resolve(jsonResponse(state.mode))
    }

    return Promise.resolve(
      jsonResponse(
        { error: { errorCode: 'NOT_FOUND', message: '未找到资源' }, traceId: 'trace-not-found' },
        404,
      ),
    )
  })
  vi.stubGlobal('fetch', fetchMock)
}

function mountView(): VueWrapper {
  const wrapper = mount(ModelConfigView, {
    global: {
      plugins: [pinia],
      stubs: { RouterLink: RouterLinkStub },
    },
  })
  wrappers.push(wrapper)
  return wrapper
}

function selectValue(wrapper: VueWrapper): string {
  return (wrapper.find('[data-testid="llm-mode-config-select"]').element as HTMLSelectElement).value
}

function optionValues(wrapper: VueWrapper): string[] {
  return wrapper
    .findAll('[data-testid="llm-mode-config-select"] option')
    .map((option) => (option.element as HTMLOptionElement).value)
}

function chipText(wrapper: VueWrapper, testId: string): string {
  return wrapper.find(`[data-testid="${testId}"]`).text().trim()
}

function requestsTo(state: ApiState, method: string, url: string): RequestRecord[] {
  return state.requests.filter((entry) => entry.method === method && entry.url === url)
}

beforeEach(() => {
  localStorage.clear()
  wrappers = []
  installInjectedEnv()
  fetchMock.mockReset()
  installApi(createApiState())
  pinia = createPinia()
  setActivePinia(pinia)
})

afterEach(() => {
  wrappers.forEach((wrapper) => wrapper.unmount())
  vi.unstubAllGlobals()
  delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
  localStorage.clear()
})

describe('ModelConfigView 平台默认调用模式设置区', () => {
  it('挂载时加载配置与调用模式，展示当前模式、远端模型、更新时间与全局生效提示', async () => {
    const state = createApiState({
      items: [cfgDeepseek, cfgLocalStub],
      mode: modeSetting(),
    })
    installApi(state)

    const wrapper = mountView()
    await flushPromises()

    expect(wrapper.find('[data-testid="llm-mode-panel"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('该设置全局生效，仅影响平台默认调用；对话框显式选择的模型不受影响')
    expect(
      wrapper.find('[data-testid="llm-mode-option-stub"]').attributes('aria-checked'),
    ).toBe('true')
    expect(
      wrapper.find('[data-testid="llm-mode-option-openai-compatible"]').attributes('aria-checked'),
    ).toBe('false')
    expect(wrapper.find('[data-testid="llm-mode-option-stub"]').classes()).toContain('is-active')
    expect(chipText(wrapper, 'llm-mode-current-mode')).toContain('stub')
    expect(chipText(wrapper, 'llm-mode-current-config')).toBe('未选择')
    expect(chipText(wrapper, 'llm-mode-current-updated')).toBe('2026-01-01T08:00:00Z')
    expect(wrapper.find('[data-testid="llm-mode-config-select"]').exists()).toBe(false)
    expect(requestsTo(state, 'GET', CONFIGS_URL)).toHaveLength(1)
    expect(requestsTo(state, 'GET', MODE_URL)).toHaveLength(1)
  })

  it('远端模式仅列出已启用且非 local-stub 配置，并默认选中当前平台远端配置', async () => {
    const state = createApiState({
      items: [cfgDeepseek, cfgQwen, cfgLocalStub, cfgDisabled],
      mode: modeSetting({
        mode: 'openai-compatible',
        platformModelConfigId: cfgQwen.configId,
        platformModelConfigName: cfgQwen.name,
        updatedAt: '2026-01-05T00:00:00Z',
      }),
    })
    installApi(state)

    const wrapper = mountView()
    await flushPromises()

    expect(
      wrapper.find('[data-testid="llm-mode-option-openai-compatible"]').attributes('aria-checked'),
    ).toBe('true')
    expect(chipText(wrapper, 'llm-mode-current-mode')).toContain('openai-compatible')
    expect(chipText(wrapper, 'llm-mode-current-config')).toBe('通义千问')
    expect(chipText(wrapper, 'llm-mode-current-updated')).toBe('2026-01-05T00:00:00Z')

    const select = wrapper.find('[data-testid="llm-mode-config-select"]')
    expect(select.exists()).toBe(true)
    expect(select.attributes('disabled')).toBeUndefined()
    expect(optionValues(wrapper)).toEqual(['', cfgDeepseek.configId, cfgQwen.configId])
    expect(selectValue(wrapper)).toBe(cfgQwen.configId)
    expect(select.text()).not.toContain('本地桩模型')
    expect(select.text()).not.toContain('已停用配置')
    expect(select.text()).toContain('DeepSeek 对话')
    expect(select.text()).toContain('通义千问')
    expect(wrapper.find('[data-testid="llm-mode-save"]').attributes('disabled')).toBeUndefined()
  })

  it('无可用远端配置时禁用保存并提示先创建/启用，可引导打开新建弹窗', async () => {
    const state = createApiState({
      items: [cfgLocalStub, cfgDisabled],
      mode: modeSetting(),
    })
    installApi(state)

    const wrapper = mountView()
    await flushPromises()

    await wrapper.find('[data-testid="llm-mode-option-openai-compatible"]').trigger('click')

    const select = wrapper.find('[data-testid="llm-mode-config-select"]')
    expect(select.attributes('disabled')).toBeDefined()
    expect(optionValues(wrapper)).toEqual([''])
    expect(selectValue(wrapper)).toBe('')

    const warning = wrapper.find('[data-testid="llm-mode-no-remote"]')
    expect(warning.exists()).toBe(true)
    expect(warning.text()).toContain('请先创建并启用非本地桩配置')
    expect(wrapper.find('[data-testid="llm-mode-save"]').attributes('disabled')).toBeDefined()

    await wrapper.find('[data-testid="llm-mode-new-config"]').trigger('click')
    expect(wrapper.find('#model-config-form-title').text()).toContain('新建大模型配置')

    // 切回 stub 后保存按钮恢复可用
    await wrapper.find('.modal-overlay').trigger('click')
    await wrapper.find('[data-testid="llm-mode-option-stub"]').trigger('click')
    expect(wrapper.find('[data-testid="llm-mode-save"]').attributes('disabled')).toBeUndefined()
  })

  it('远端模式保存时提交所选远端配置，刷新配置列表并展示反馈与最新状态', async () => {
    const state = createApiState({
      items: [cfgDeepseek, cfgQwen],
      mode: modeSetting(),
    })
    installApi(state)

    const wrapper = mountView()
    await flushPromises()

    await wrapper.find('[data-testid="llm-mode-option-openai-compatible"]').trigger('click')
    expect(selectValue(wrapper)).toBe(cfgDeepseek.configId)
    await wrapper.find('[data-testid="llm-mode-config-select"]').setValue(cfgQwen.configId)

    await wrapper.find('[data-testid="llm-mode-save"]').trigger('click')
    await flushPromises()

    const putRequests = requestsTo(state, 'PUT', MODE_URL)
    expect(putRequests).toHaveLength(1)
    expect(putRequests[0].body).toEqual({
      mode: 'openai-compatible',
      platformModelConfigId: cfgQwen.configId,
    })
    // 保存后 store 刷新配置列表（初次加载 + 保存后刷新）
    expect(requestsTo(state, 'GET', CONFIGS_URL)).toHaveLength(2)
    expect(wrapper.find('[data-testid="llm-mode-feedback"]').text()).toContain(
      '已保存平台默认调用模式：openai-compatible',
    )
    expect(chipText(wrapper, 'llm-mode-current-mode')).toContain('openai-compatible')
    expect(chipText(wrapper, 'llm-mode-current-config')).toBe('通义千问')
    expect(chipText(wrapper, 'llm-mode-current-updated')).toBe('2026-02-02T10:00:00Z')
    expect(wrapper.find('[data-testid="llm-mode-fallback-notice"]').exists()).toBe(false)
  })

  it('切换回 stub 保存时请求体仅包含 mode，并清空远端模型展示', async () => {
    const state = createApiState({
      items: [cfgDeepseek],
      mode: modeSetting({
        mode: 'openai-compatible',
        platformModelConfigId: cfgDeepseek.configId,
        platformModelConfigName: cfgDeepseek.name,
        updatedAt: '2026-01-05T00:00:00Z',
      }),
    })
    installApi(state)

    const wrapper = mountView()
    await flushPromises()

    await wrapper.find('[data-testid="llm-mode-option-stub"]').trigger('click')
    expect(wrapper.find('[data-testid="llm-mode-config-select"]').exists()).toBe(false)

    await wrapper.find('[data-testid="llm-mode-save"]').trigger('click')
    await flushPromises()

    const putRequests = requestsTo(state, 'PUT', MODE_URL)
    expect(putRequests).toHaveLength(1)
    expect(putRequests[0].body).toEqual({ mode: 'stub' })
    expect(putRequests[0].body).not.toHaveProperty('platformModelConfigId')
    expect(chipText(wrapper, 'llm-mode-current-mode')).toContain('stub')
    expect(chipText(wrapper, 'llm-mode-current-config')).toBe('未选择')
    expect(wrapper.find('[data-testid="llm-mode-feedback"]').text()).toContain('stub')
  })

  it('保存失败时以统一错误体展示 errorCode、message 与 traceId', async () => {
    const state = createApiState({
      items: [cfgDeepseek],
      mode: modeSetting(),
    })
    installApi(state, {
      onPutMode: () =>
        jsonResponse(
          {
            error: {
              errorCode: 'VALIDATION_ERROR',
              message: '无效的远端模型配置',
            },
            traceId: 'trace-mode-400',
          },
          400,
        ),
    })

    const wrapper = mountView()
    await flushPromises()

    await wrapper.find('[data-testid="llm-mode-option-openai-compatible"]').trigger('click')
    await wrapper.find('[data-testid="llm-mode-save"]').trigger('click')
    await flushPromises()

    const panel = wrapper.find('[data-testid="llm-mode-panel"]')
    expect(panel.text()).toContain('保存平台默认调用模式失败')
    expect(panel.text()).toContain('VALIDATION_ERROR')
    expect(panel.text()).toContain('无效的远端模型配置')
    expect(panel.find('.state-error-trace').text()).toBe('traceId: trace-mode-400')
    expect(wrapper.find('[data-testid="llm-mode-feedback"]').exists()).toBe(false)
    // 失败后保留用户草稿且当前模式仍为 stub
    expect(chipText(wrapper, 'llm-mode-current-mode')).toContain('stub')
    expect(
      wrapper.find('[data-testid="llm-mode-option-openai-compatible"]').attributes('aria-checked'),
    ).toBe('true')
  })

  it('保存时后端自动回退 stub 会展示回退提示并重新 loadMode()', async () => {
    const state = createApiState({
      items: [cfgDeepseek],
      mode: modeSetting(),
    })
    installApi(state, {
      onPutMode: (_body, apiState) => {
        // 模拟保存瞬间配置被停用：后端返回已自动回退的 stub 设置
        apiState.mode = modeSetting({ updatedAt: '2026-02-04T10:00:00Z' })
        return jsonResponse(apiState.mode)
      },
    })

    const wrapper = mountView()
    await flushPromises()

    await wrapper.find('[data-testid="llm-mode-option-openai-compatible"]').trigger('click')
    await wrapper.find('[data-testid="llm-mode-save"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="llm-mode-fallback-notice"]').text()).toContain(
      MODE_FALLBACK_NOTICE,
    )
    expect(wrapper.find('[data-testid="llm-mode-feedback"]').exists()).toBe(false)
    // 初次加载 + 自动回退后重新 loadMode()
    expect(requestsTo(state, 'GET', MODE_URL)).toHaveLength(2)
    expect(
      wrapper.find('[data-testid="llm-mode-option-stub"]').attributes('aria-checked'),
    ).toBe('true')
    expect(chipText(wrapper, 'llm-mode-current-mode')).toContain('stub')
    expect(chipText(wrapper, 'llm-mode-current-updated')).toBe('2026-02-04T10:00:00Z')
  })

  it('停用当前平台远端配置触发后端自动回退时展示提示并重新 loadMode()', async () => {
    const state = createApiState({
      items: [cfgDeepseek],
      mode: modeSetting({
        mode: 'openai-compatible',
        platformModelConfigId: cfgDeepseek.configId,
        platformModelConfigName: cfgDeepseek.name,
        updatedAt: '2026-01-05T00:00:00Z',
      }),
    })
    installApi(state)

    const wrapper = mountView()
    await flushPromises()

    const row = wrapper
      .findAll('tbody tr')
      .find((tr) => tr.text().includes('DeepSeek 对话'))
    expect(row).toBeDefined()
    const disableBtn = row!.findAll('button').find((btn) => btn.text().trim() === '停用')
    expect(disableBtn).toBeDefined()
    await disableBtn!.trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="llm-mode-fallback-notice"]').text()).toContain(
      MODE_FALLBACK_NOTICE,
    )
    // 初次加载 + 停用后刷新检测回退
    expect(requestsTo(state, 'GET', MODE_URL)).toHaveLength(2)
    expect(chipText(wrapper, 'llm-mode-current-mode')).toContain('stub')
    expect(
      wrapper.find('[data-testid="llm-mode-option-stub"]').attributes('aria-checked'),
    ).toBe('true')

    // 清除回退提示
    const dismiss = wrapper
      .find('[data-testid="llm-mode-fallback-notice"]')
      .findAll('button')
      .find((btn) => btn.text().includes('知道了'))
    await dismiss!.trigger('click')
    expect(wrapper.find('[data-testid="llm-mode-fallback-notice"]').exists()).toBe(false)
  })
})
