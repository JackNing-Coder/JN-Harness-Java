import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, RouterLinkStub, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia, type Pinia } from 'pinia'
import { nextTick } from 'vue'
import ModelPicker from '../src/components/ModelPicker.vue'
import type { ModelConfig } from '../src/api/types'
import {
  MODEL_CONFIG_SELECTED_PREFIX,
  MODEL_FALLBACK_NOTICE,
  useModelConfigsStore,
} from '../src/stores/modelConfigs'

type GlobalWithEnv = typeof globalThis & { __HARNESS_ENV__?: Record<string, unknown> }

const TENANT_ID = 'demo-tenant'

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function installInjectedEnv(): void {
  ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {
    apiBaseUrl: 'http://injected.example:8080',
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
const cfgDeepseekReasoner = modelConfig('cfg-reasoner', {
  name: '深度求索推理',
  provider: 'deepseek',
  model: 'deepseek-reasoner',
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

let pinia: Pinia
let wrappers: VueWrapper[] = []
const fetchMock = vi.fn()

function useStoreWith(items: ModelConfig[]) {
  const store = useModelConfigsStore()
  store.items = items
  return store
}

function mountPicker(props: { modelValue?: string | null } = {}): VueWrapper {
  const wrapper = mount(ModelPicker, {
    props,
    global: {
      plugins: [pinia],
      stubs: { RouterLink: RouterLinkStub },
    },
  })
  wrappers.push(wrapper)
  return wrapper
}

async function openPopover(wrapper: VueWrapper): Promise<void> {
  await wrapper.find('[data-testid="model-picker-trigger"]').trigger('click')
}

function triggerLabelText(wrapper: VueWrapper): string {
  return wrapper.find('[data-testid="model-picker-trigger-label"]').text().trim()
}

function routerLinks(wrapper: VueWrapper) {
  return wrapper.findAllComponents(RouterLinkStub)
}

beforeEach(() => {
  localStorage.clear()
  wrappers = []
  installInjectedEnv()
  fetchMock.mockReset()
  fetchMock.mockImplementation(() =>
    Promise.resolve(jsonResponse({ items: [], total: 0 })),
  )
  vi.stubGlobal('fetch', fetchMock)
  pinia = createPinia()
  setActivePinia(pinia)
})

afterEach(() => {
  wrappers.forEach((wrapper) => wrapper.unmount())
  vi.unstubAllGlobals()
  delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
})

describe('ModelPicker 触发与分组展示', () => {
  it('未选择时触发器显示「平台默认」，打开后展示分组、当前项勾选与底部管理链接', async () => {
    const store = useStoreWith([cfgDeepseek, cfgQwen, cfgLocalStub, cfgDisabled])
    store.selectModel(cfgDeepseek.logicalModelId)
    store.recordRecent(cfgQwen.logicalModelId)

    const wrapper = mountPicker()
    expect(triggerLabelText(wrapper)).toBe('DeepSeek 对话')

    await openPopover(wrapper)
    expect(wrapper.find('[data-testid="model-picker-popover"]').exists()).toBe(true)

    // 分组：最近使用（仍启用的）、我的模型（仅启用项）、平台默认
    const recentGroup = wrapper.find('[data-testid="model-picker-group-recent"]')
    expect(recentGroup.exists()).toBe(true)
    expect(recentGroup.text()).toContain('通义千问')
    expect(recentGroup.text()).toContain('qwen · qwen-plus')

    const mineGroup = wrapper.find('[data-testid="model-picker-group-mine"]')
    expect(mineGroup.text()).toContain('DeepSeek 对话')
    expect(mineGroup.text()).toContain('通义千问')
    expect(mineGroup.text()).toContain('本地桩模型')
    expect(mineGroup.text()).not.toContain('已停用配置')

    expect(wrapper.find('[data-testid="model-picker-group-default"]').text()).toContain('平台默认')

    // 当前项勾选：仅我的模型中的当前选中项与最近使用中的当前项带勾选与 aria-selected
    const selectedOption = wrapper.find(
      `[data-testid="model-option-${cfgDeepseek.logicalModelId}"]`,
    )
    expect(selectedOption.classes()).toContain('is-selected')
    expect(selectedOption.attributes('aria-selected')).toBe('true')
    expect(selectedOption.find('.picker-check').exists()).toBe(true)

    const unselectedOption = wrapper.find(
      `[data-testid="model-option-${cfgQwen.logicalModelId}"]`,
    )
    expect(unselectedOption.classes()).not.toContain('is-selected')
    expect(unselectedOption.attributes('aria-selected')).toBe('false')
    expect(unselectedOption.find('.picker-check').exists()).toBe(false)

    const defaultOption = wrapper.find('[data-testid="model-option-default"]')
    expect(defaultOption.attributes('aria-selected')).toBe('false')

    // 底部管理入口跳转 /models
    const manageLink = routerLinks(wrapper).find((link) =>
      link.text().includes('管理大模型配置'),
    )
    expect(manageLink).toBeDefined()
    expect(manageLink!.props('to')).toBe('/models')
  })

  it('未选择自定义模型时触发器显示「平台默认」且平台默认项勾选', async () => {
    useStoreWith([cfgDeepseek])
    const wrapper = mountPicker()
    expect(triggerLabelText(wrapper)).toBe('平台默认')

    await openPopover(wrapper)
    const defaultOption = wrapper.find('[data-testid="model-option-default"]')
    expect(defaultOption.classes()).toContain('is-selected')
    expect(defaultOption.attributes('aria-selected')).toBe('true')
    expect(defaultOption.find('.picker-check').exists()).toBe(true)
  })

  it('最近使用分组仅展示仍启用的配置，停用后自动隐藏', async () => {
    const store = useStoreWith([cfgDeepseek, cfgQwen])
    store.selectModel(cfgDeepseek.logicalModelId)
    store.recordRecent(cfgQwen.logicalModelId)

    const wrapper = mountPicker()
    await openPopover(wrapper)
    expect(wrapper.find('[data-testid="model-picker-group-recent"]').text()).toContain(
      'DeepSeek 对话',
    )

    // 停用最近使用中的配置后刷新列表，该配置从最近使用分组消失
    store.items = [cfgDeepseek, { ...cfgQwen, enabled: false }]
    await nextTick()
    const recentGroup = wrapper.find('[data-testid="model-picker-group-recent"]')
    expect(recentGroup.exists()).toBe(true)
    expect(recentGroup.text()).toContain('DeepSeek 对话')
    expect(recentGroup.text()).not.toContain('通义千问')
  })
})

describe('ModelPicker 搜索与 Provider 过滤', () => {
  it('搜索不区分大小写匹配 name/model/provider，无结果时展示「没有匹配的模型」', async () => {
    useStoreWith([cfgDeepseek, cfgDeepseekReasoner, cfgQwen, cfgDisabled])
    const wrapper = mountPicker()
    await openPopover(wrapper)

    const search = wrapper.find('[data-testid="model-picker-search"]')

    // 按 model 匹配（不区分大小写）
    await search.setValue('REASONER')
    expect(wrapper.findAll('.picker-option-title').map((node) => node.text())).toContain(
      '深度求索推理',
    )
    expect(wrapper.find('[data-testid="model-picker-group-mine"]').text()).not.toContain(
      '通义千问',
    )
    expect(wrapper.find('[data-testid="model-picker-no-match"]').exists()).toBe(false)

    // 按 name 匹配
    await search.setValue('通义')
    expect(wrapper.find('[data-testid="model-picker-group-mine"]').text()).toContain('通义千问')
    expect(wrapper.find('[data-testid="model-picker-group-mine"]').text()).not.toContain(
      'DeepSeek 对话',
    )

    // 按 provider 匹配
    await search.setValue('deepseek')
    expect(wrapper.find('[data-testid="model-picker-group-mine"]').text()).toContain(
      'DeepSeek 对话',
    )
    expect(wrapper.find('[data-testid="model-picker-group-mine"]').text()).toContain(
      '深度求索推理',
    )
    expect(wrapper.find('[data-testid="model-picker-group-mine"]').text()).not.toContain(
      '通义千问',
    )

    // 无匹配：展示空结果文案，平台默认分组仍保留
    await search.setValue('zzz-not-found')
    expect(wrapper.find('[data-testid="model-picker-no-match"]').text()).toContain(
      '没有匹配的模型',
    )
    expect(wrapper.find('[data-testid="model-picker-group-recent"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="model-picker-group-default"]').exists()).toBe(true)
  })

  it('存在多个 Provider 时展示 Provider 过滤且可与搜索叠加', async () => {
    const store = useStoreWith([cfgDeepseek, cfgDeepseekReasoner, cfgQwen, cfgDisabled])
    store.selectModel(cfgQwen.logicalModelId)
    const wrapper = mountPicker()
    await openPopover(wrapper)

    const providerSelect = wrapper.find('[data-testid="model-picker-provider"]')
    expect(providerSelect.exists()).toBe(true)
    const providerValues = providerSelect.findAll('option').map((option) => option.attributes('value'))
    expect(providerValues).toEqual(['', 'deepseek', 'qwen'])

    // 最近使用包含 qwen，按 deepseek 过滤后最近使用分组应隐藏
    await providerSelect.setValue('deepseek')
    expect(wrapper.find('[data-testid="model-picker-group-recent"]').exists()).toBe(false)
    const mineText = wrapper.find('[data-testid="model-picker-group-mine"]').text()
    expect(mineText).toContain('DeepSeek 对话')
    expect(mineText).toContain('深度求索推理')
    expect(mineText).not.toContain('通义千问')

    // Provider 过滤与搜索叠加
    await wrapper.find('[data-testid="model-picker-search"]').setValue('reasoner')
    const filteredText = wrapper.find('[data-testid="model-picker-group-mine"]').text()
    expect(filteredText).toContain('深度求索推理')
    expect(filteredText).not.toContain('DeepSeek 对话')

    // 切回全部 Provider
    await providerSelect.setValue('')
    await wrapper.find('[data-testid="model-picker-search"]').setValue('')
    const allText = wrapper.find('[data-testid="model-picker-group-mine"]').text()
    expect(allText).toContain('DeepSeek 对话')
    expect(allText).toContain('通义千问')
  })

  it('启用配置不足 2 个 Provider 时隐藏 Provider 过滤', async () => {
    useStoreWith([cfgDeepseek, cfgDisabled, { ...cfgQwen, enabled: false }])
    const wrapper = mountPicker()
    await openPopover(wrapper)
    expect(wrapper.find('[data-testid="model-picker-provider"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="model-picker-search"]').exists()).toBe(true)
  })
})

describe('ModelPicker 键盘交互', () => {
  it('支持 ↑/↓ 移动高亮、Enter 选择、Esc 关闭，并在重开后高亮当前选中项', async () => {
    const store = useStoreWith([cfgDeepseek, cfgQwen])
    const wrapper = mountPicker()
    await openPopover(wrapper)

    const defaultOption = wrapper.find('[data-testid="model-option-default"]')
    const deepseekSelector = `[data-testid="model-option-${cfgDeepseek.logicalModelId}"]`
    const qwenSelector = `[data-testid="model-option-${cfgQwen.logicalModelId}"]`
    // 打开时默认高亮当前选中项（平台默认）
    expect(defaultOption.classes()).toContain('is-active')

    // ↑ 从平台默认移动到最后一个自定义模型（通义千问）
    await wrapper.find('[data-testid="model-picker-search"]').trigger('keydown', {
      key: 'ArrowUp',
    })
    expect(wrapper.find(qwenSelector).classes()).toContain('is-active')

    // ↑ 再移动到 DeepSeek 对话
    await wrapper.find('[data-testid="model-picker-search"]').trigger('keydown', {
      key: 'ArrowUp',
    })
    expect(wrapper.find(deepseekSelector).classes()).toContain('is-active')

    // ↓ 回到通义千问
    await wrapper.find('[data-testid="model-picker-search"]').trigger('keydown', {
      key: 'ArrowDown',
    })
    expect(wrapper.find(qwenSelector).classes()).toContain('is-active')

    // Esc 关闭弹出层
    await wrapper.find('[data-testid="model-picker-search"]').trigger('keydown', {
      key: 'Escape',
    })
    expect(wrapper.find('[data-testid="model-picker-popover"]').exists()).toBe(false)

    // 重新打开并高亮选中项（平台默认），然后 ↓ 到第一个自定义模型并 Enter 选择
    await openPopover(wrapper)
    expect(wrapper.find('[data-testid="model-option-default"]').classes()).toContain('is-active')
    await wrapper.find('[data-testid="model-picker-search"]').trigger('keydown', {
      key: 'ArrowDown',
    })
    expect(wrapper.find(deepseekSelector).classes()).toContain('is-active')
    await wrapper.find('[data-testid="model-picker-search"]').trigger('keydown', {
      key: 'ArrowDown',
    })
    expect(wrapper.find(qwenSelector).classes()).toContain('is-active')
    await wrapper.find('[data-testid="model-picker-search"]').trigger('keydown', {
      key: 'Enter',
    })

    expect(store.selectedLogicalModel).toBe(cfgQwen.logicalModelId)
    expect(wrapper.emitted('update:modelValue')).toEqual([[cfgQwen.logicalModelId]])
    expect(wrapper.emitted('select')).toEqual([
      [{ logicalModelId: cfgQwen.logicalModelId, config: cfgQwen }],
    ])
    expect(wrapper.find('[data-testid="model-picker-popover"]').exists()).toBe(false)
    expect(triggerLabelText(wrapper)).toBe('通义千问')

    // 再次打开：高亮并勾选当前选中的通义千问（最近使用分组中的同名项优先高亮，我的模型项同样带勾选）
    await openPopover(wrapper)
    const recentQwen = wrapper.find(`[data-testid="model-option-recent-${cfgQwen.logicalModelId}"]`)
    expect(recentQwen.exists()).toBe(true)
    expect(recentQwen.classes()).toContain('is-active')
    expect(recentQwen.classes()).toContain('is-selected')
    expect(wrapper.find(qwenSelector).classes()).toContain('is-selected')
  })

  it('搜索后按 Enter 选择当前高亮的首个匹配项', async () => {
    const store = useStoreWith([cfgDeepseek, cfgQwen])
    const wrapper = mountPicker()
    await openPopover(wrapper)

    const search = wrapper.find('[data-testid="model-picker-search"]')
    await search.setValue('qwen')
    // 搜索条件变化后高亮重置到首个匹配项
    expect(wrapper.find(`[data-testid="model-option-${cfgQwen.logicalModelId}"]`).classes()).toContain(
      'is-active',
    )
    await search.trigger('keydown', { key: 'Enter' })

    expect(store.selectedLogicalModel).toBe(cfgQwen.logicalModelId)
    expect(wrapper.emitted('update:modelValue')).toEqual([[cfgQwen.logicalModelId]])
    expect(wrapper.find('[data-testid="model-picker-popover"]').exists()).toBe(false)
  })

  it('使用方向键可在关闭状态打开弹出层', async () => {
    useStoreWith([cfgDeepseek])
    const wrapper = mountPicker()
    expect(wrapper.find('[data-testid="model-picker-popover"]').exists()).toBe(false)
    await wrapper.find('[data-testid="model-picker-trigger"]').trigger('keydown', {
      key: 'ArrowDown',
    })
    expect(wrapper.find('[data-testid="model-picker-popover"]').exists()).toBe(true)
  })
})

describe('ModelPicker 选择事件与状态联动', () => {
  it('选择自定义模型写入 store、更新最近使用并 emit logicalModelId 与配置摘要', async () => {
    const store = useStoreWith([cfgDeepseek, cfgQwen])
    const wrapper = mountPicker()
    await openPopover(wrapper)

    await wrapper.find(`[data-testid="model-option-${cfgQwen.logicalModelId}"]`).trigger('click')

    expect(store.selectedLogicalModel).toBe(cfgQwen.logicalModelId)
    expect(store.recentLogicalModels[0]).toBe(cfgQwen.logicalModelId)
    expect(localStorage.getItem(`${MODEL_CONFIG_SELECTED_PREFIX}${TENANT_ID}`)).toBe(
      cfgQwen.logicalModelId,
    )
    expect(wrapper.emitted('update:modelValue')).toEqual([[cfgQwen.logicalModelId]])
    expect(wrapper.emitted('select')).toEqual([
      [{ logicalModelId: cfgQwen.logicalModelId, config: cfgQwen }],
    ])
    expect(wrapper.find('[data-testid="model-picker-popover"]').exists()).toBe(false)
    expect(triggerLabelText(wrapper)).toBe('通义千问')
  })

  it('选择平台默认 emit null、清空选中值并保留最近使用', async () => {
    const store = useStoreWith([cfgDeepseek, cfgQwen])
    store.selectModel(cfgDeepseek.logicalModelId)
    const wrapper = mountPicker()
    expect(triggerLabelText(wrapper)).toBe('DeepSeek 对话')

    await openPopover(wrapper)
    await wrapper.find('[data-testid="model-option-default"]').trigger('click')

    expect(store.selectedLogicalModel).toBeNull()
    expect(store.recentLogicalModels).toContain(cfgDeepseek.logicalModelId)
    expect(localStorage.getItem(`${MODEL_CONFIG_SELECTED_PREFIX}${TENANT_ID}`)).toBeNull()
    expect(wrapper.emitted('update:modelValue')).toEqual([[null]])
    expect(wrapper.emitted('select')).toEqual([[{ logicalModelId: null, config: null }]])
    expect(wrapper.find('[data-testid="model-picker-popover"]').exists()).toBe(false)
    expect(triggerLabelText(wrapper)).toBe('平台默认')
  })

  it('受控模式下内置逻辑模型视为平台默认，custom: 前缀显示配置名称', async () => {
    const store = useStoreWith([cfgDeepseek, cfgQwen])
    const wrapper = mountPicker({ modelValue: 'report-gen' })
    expect(triggerLabelText(wrapper)).toBe('平台默认')
    // 受控值不覆盖 store 选中值
    expect(store.selectedLogicalModel).toBeNull()

    await openPopover(wrapper)
    await wrapper.find(`[data-testid="model-option-${cfgDeepseek.logicalModelId}"]`).trigger('click')
    expect(wrapper.emitted('update:modelValue')).toEqual([[cfgDeepseek.logicalModelId]])
    expect(store.selectedLogicalModel).toBe(cfgDeepseek.logicalModelId)

    await wrapper.setProps({ modelValue: cfgDeepseek.logicalModelId })
    expect(triggerLabelText(wrapper)).toBe('DeepSeek 对话')

    await openPopover(wrapper)
    expect(
      wrapper.find(`[data-testid="model-option-${cfgDeepseek.logicalModelId}"]`).attributes(
        'aria-selected',
      ),
    ).toBe('true')
    await wrapper.find('[data-testid="model-option-default"]').trigger('click')
    expect(wrapper.emitted('update:modelValue')).toEqual([[cfgDeepseek.logicalModelId], [null]])
    expect(store.selectedLogicalModel).toBeNull()
  })

  it('受控模式传入 custom: 逻辑模型 ID 时直接显示对应配置名', async () => {
    useStoreWith([cfgDeepseek, cfgQwen])
    const wrapper = mountPicker({ modelValue: cfgQwen.logicalModelId })
    expect(triggerLabelText(wrapper)).toBe('通义千问')
  })
})

describe('ModelPicker 空态、关闭交互与回退提示', () => {
  it('未启用任何配置时展示空态与「前往配置大模型」入口，平台默认仍可选择', async () => {
    const store = useStoreWith([cfgDisabled])
    const wrapper = mountPicker()
    await openPopover(wrapper)

    const empty = wrapper.find('[data-testid="model-picker-empty"]')
    expect(empty.exists()).toBe(true)
    expect(empty.text()).toContain('还没有已启用的自定义模型')
    expect(wrapper.find('[data-testid="model-picker-group-mine"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="model-picker-group-recent"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="model-picker-no-match"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="model-picker-provider"]').exists()).toBe(false)

    const emptyLink = routerLinks(wrapper).find((link) => link.text().includes('前往配置大模型'))
    expect(emptyLink).toBeDefined()
    expect(emptyLink!.props('to')).toBe('/models')

    const manageLink = routerLinks(wrapper).find((link) =>
      link.text().includes('管理大模型配置'),
    )
    expect(manageLink).toBeDefined()
    expect(manageLink!.props('to')).toBe('/models')

    // 平台默认分组仍存在且可选
    expect(wrapper.find('[data-testid="model-option-default"]').exists()).toBe(true)
    await wrapper.find('[data-testid="model-option-default"]').trigger('click')
    expect(store.selectedLogicalModel).toBeNull()
    expect(wrapper.find('[data-testid="model-picker-popover"]').exists()).toBe(false)
  })

  it('点击触发器切换开关，点击外部关闭，点击弹出层内部不关闭', async () => {
    useStoreWith([cfgDeepseek])
    const wrapper = mountPicker()

    await openPopover(wrapper)
    expect(wrapper.find('[data-testid="model-picker-popover"]').exists()).toBe(true)

    // 再次点击触发器关闭
    await openPopover(wrapper)
    expect(wrapper.find('[data-testid="model-picker-popover"]').exists()).toBe(false)

    // 点击弹出层内部不关闭
    await openPopover(wrapper)
    const search = wrapper.find('[data-testid="model-picker-search"]')
    search.element.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    await nextTick()
    expect(wrapper.find('[data-testid="model-picker-popover"]').exists()).toBe(true)

    // 点击外部关闭
    document.body.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }))
    await nextTick()
    expect(wrapper.find('[data-testid="model-picker-popover"]').exists()).toBe(false)
  })

  it('加载后选中项失效自动回退平台默认并展示回退提示，可手动关闭提示', async () => {
    localStorage.setItem(`${MODEL_CONFIG_SELECTED_PREFIX}${TENANT_ID}`, cfgDeepseek.logicalModelId)
    fetchMock.mockImplementation(() =>
      Promise.resolve(jsonResponse({ items: [cfgDisabled], total: 1 })),
    )
    const store = useModelConfigsStore()
    expect(store.selectedLogicalModel).toBe(cfgDeepseek.logicalModelId)
    await store.load()
    expect(store.selectedLogicalModel).toBeNull()
    expect(store.fallbackNotice).toBe(MODEL_FALLBACK_NOTICE)

    const wrapper = mountPicker()
    expect(triggerLabelText(wrapper)).toBe('平台默认')
    const notice = wrapper.find('[data-testid="model-picker-fallback-notice"]')
    expect(notice.exists()).toBe(true)
    expect(notice.text()).toContain(MODEL_FALLBACK_NOTICE)

    await notice.find('button').trigger('click')
    expect(store.fallbackNotice).toBeNull()
    expect(wrapper.find('[data-testid="model-picker-fallback-notice"]').exists()).toBe(false)
  })

  it('空列表挂载后自动加载配置列表', async () => {
    fetchMock.mockImplementation(() =>
      Promise.resolve(
        jsonResponse({
          items: [cfgDeepseek],
          total: 1,
        }),
      ),
    )
    const wrapper = mountPicker()
    await flushPromises()

    await openPopover(wrapper)
    expect(wrapper.find('[data-testid="model-picker-group-mine"]').text()).toContain('DeepSeek 对话')
    expect(fetchMock).toHaveBeenCalled()
  })
})
