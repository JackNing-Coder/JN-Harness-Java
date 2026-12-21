import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, RouterLinkStub } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import OverviewView from '../src/views/OverviewView.vue'
import { useContextStore } from '../src/stores/context'
import type {
  ConsoleDemoSeedDto,
  ConsoleOverviewDto,
  ConsoleScenarioDto,
} from '../src/api/types'

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function overviewPayload(overrides: Partial<ConsoleOverviewDto> = {}): ConsoleOverviewDto {
  return {
    profile: 'local',
    tenantId: 'demo-tenant',
    userId: 'demo-user',
    role: 'TENANT_USER',
    demoTenant: 'demo-tenant',
    serviceTokenEnabled: false,
    demoSeeded: false,
    capabilities: [
      'agents',
      'governance',
      'llm',
      'memory',
      'sessions',
      'evaluation',
      'observability',
      'protocol',
    ],
    agentCount: 3,
    executionCount: 2,
    sessionCount: 1,
    toolCount: 0,
    executableToolCount: 0,
    planOnlyToolCount: 0,
    approvalCount: 0,
    pendingApprovalCount: 0,
    decisionCount: 0,
    credentialCount: 0,
    keyCount: 0,
    enabledKeyCount: 0,
    memoryCount: 0,
    memoryCounts: { l0: 0, l1: 0, l2: 0, l3: 0, total: 0 },
    documentCount: 0,
    datasetCount: 0,
    evaluationTaskCount: 0,
    alertCount: 0,
    protocolEnabledCount: 3,
    a2aTaskCount: 0,
    a2aChainCount: 0,
    aguiRunCount: 0,
    aguiPendingApprovalCount: 0,
    sseConnections: 0,
    traceCount: 1,
    ...overrides,
  }
}

function seedPayload(overrides: Partial<ConsoleDemoSeedDto> = {}): ConsoleDemoSeedDto {
  return {
    tenantId: 'demo-tenant',
    alreadySeeded: false,
    toolIds: ['console_l3_wipe_tool', 'console_refund_tool'],
    agentIds: ['console-l3-guard-agent', 'console-report-agent'],
    documentIds: ['doc-quarterly-report'],
    memoryCounts: { l0: 1, l1: 2, l2: 2, l3: 1, total: 6 },
    sessionId: 'session-demo-1',
    commandId: 'command-demo-1',
    keyId: 'key-demo-1',
    maskedKey: 'sk-demo-****-1234',
    ragDatasetId: 'dataset-rag-1',
    agentDatasetId: 'dataset-agent-1',
    mappingId: 'mapping-1',
    baselineTaskId: 'task-baseline-1',
    baselineReportId: 'report-baseline-1',
    executionId: 'exec-demo-1',
    traceId: 'trace-demo-1',
    counts: { tools: 3, agents: 3, memories: 6 },
    generatedAt: '2026-12-20T10:00:00Z',
    ...overrides,
  }
}

function scenarioPayload(overrides: Partial<ConsoleScenarioDto> = {}): ConsoleScenarioDto {
  return {
    scenarioId: 'l3-block',
    status: 'COMPLETED',
    summary: 'L3 高危工具在注册环被拦截，仅返回计划输出',
    entities: {
      decisionId: 'decision-l3-1',
      toolId: 'console_l3_wipe_tool',
      effect: 'DENY',
      conclusion: 'PLAN_ONLY',
      errorCode: 'TOOL_L3_FORBIDDEN',
      hitRing: '2:registration',
    },
    details: {
      decisionId: 'decision-l3-1',
      reason: 'L3 高危工具仅计划输出，禁止执行',
      traceId: 'trace-decision-1',
    },
    ...overrides,
  }
}

function findButton(wrapper: ReturnType<typeof mount>, text: string) {
  const button = wrapper.findAll('button').find((item) => item.text().includes(text))
  if (!button) {
    throw new Error(`未找到按钮：${text}`)
  }
  return button
}

async function mountWithOverview(handler: (url: string, method: string) => Response | undefined) {
  const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    const method = (init?.method ?? 'GET').toUpperCase()
    const response = handler(url, method)
    if (response) {
      return response
    }
    if (url.endsWith('/api/console/overview')) {
      return jsonResponse(overviewPayload())
    }
    return jsonResponse(
      { error: { errorCode: 'NOT_FOUND', message: '未找到资源' }, traceId: 'trace-404' },
      404,
    )
  })
  vi.stubGlobal('fetch', fetchMock)
  const pinia = createPinia()
  setActivePinia(pinia)
  const store = useContextStore()
  const wrapper = mount(OverviewView, {
    global: {
      plugins: [pinia],
      stubs: { RouterLink: RouterLinkStub },
    },
  })
  await store.refresh()
  await flushPromises()
  return { wrapper, store, fetchMock }
}

describe('OverviewView', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
  })

  it('展示运行画像与八大能力域计数，并可初始化演示数据与触发 l3-block 场景', async () => {
    let seeded = false
    const { wrapper, store, fetchMock } = await mountWithOverview((url, method) => {
      if (url.endsWith('/api/console/demo/seed') && method === 'POST') {
        seeded = true
        return jsonResponse(seedPayload())
      }
      if (url.endsWith('/api/console/demo/scenarios/l3-block') && method === 'POST') {
        return jsonResponse(scenarioPayload())
      }
      if (url.endsWith('/api/console/overview')) {
        return jsonResponse(
          overviewPayload({
            demoSeeded: seeded,
            toolCount: seeded ? 3 : 0,
            executableToolCount: seeded ? 2 : 0,
            planOnlyToolCount: seeded ? 1 : 0,
            keyCount: seeded ? 1 : 0,
            enabledKeyCount: seeded ? 1 : 0,
            memoryCount: seeded ? 6 : 0,
            memoryCounts: seeded
              ? { l0: 1, l1: 2, l2: 2, l3: 1, total: 6 }
              : { l0: 0, l1: 0, l2: 0, l3: 0, total: 0 },
          }),
        )
      }
      return undefined
    })

    expect(wrapper.findAll('.domain-card')).toHaveLength(8)
    expect(wrapper.text()).toContain('profile: local')
    expect(wrapper.text()).toContain('演示数据未初始化')
    expect(wrapper.text()).toContain('agents')
    expect(wrapper.findAll('.domain-card')[0].text()).toContain('Agent 执行')
    expect(wrapper.findAll('.domain-card')[0].text()).toContain('3')

    await findButton(wrapper, '初始化演示数据').trigger('click')
    await flushPromises()
    expect(store.seedResult?.sessionId).toBe('session-demo-1')
    expect(wrapper.text()).toContain('演示数据初始化完成')
    expect(wrapper.text()).toContain('console-report-agent')
    expect(wrapper.text()).toContain('sk-demo-****-1234')
    expect(wrapper.text()).toContain('L0=1')
    expect(wrapper.text()).toContain('演示数据已初始化')
    expect(wrapper.findAll('.domain-card')[1].text()).toContain('仅计划输出')

    const l3Card = wrapper
      .findAll('.scenario-card')
      .find((card) => card.text().includes('l3-block'))
    expect(l3Card).toBeDefined()
    if (!l3Card) {
      return
    }
    await l3Card.find('button').trigger('click')
    await flushPromises()
    const resultText = wrapper.find('.scenario-result').text()
    expect(resultText).toContain('TOOL_L3_FORBIDDEN')
    expect(resultText).toContain('2:registration（注册与指纹）')
    expect(resultText).toContain('decision-l3-1')
    expect(resultText).toContain('L3 高危工具在注册环被拦截')
    expect(resultText).toContain('前往工具治理')
    expect(fetchMock).toHaveBeenCalledWith(
      expect.stringContaining('/api/console/demo/scenarios/l3-block'),
      expect.objectContaining({ method: 'POST' }),
    )
  })

  it('场景执行失败时展示 errorCode/message/traceId 与重试按钮', async () => {
    const { wrapper, store } = await mountWithOverview((url, method) => {
      if (url.endsWith('/api/console/demo/scenarios/ring-short-circuit') && method === 'POST') {
        return jsonResponse(
          { error: { errorCode: 'SCENARIO_NOT_FOUND', message: '演示场景不存在' }, traceId: 'trace-sc' },
          404,
        )
      }
      return undefined
    })

    const card = wrapper
      .findAll('.scenario-card')
      .find((item) => item.text().includes('ring-short-circuit'))
    expect(card).toBeDefined()
    if (!card) {
      return
    }
    await card.find('button').trigger('click')
    await flushPromises()

    expect(store.scenarioError?.errorCode).toBe('SCENARIO_NOT_FOUND')
    const errorBlock = wrapper.find('.state-error')
    expect(errorBlock.exists()).toBe(true)
    expect(errorBlock.text()).toContain('SCENARIO_NOT_FOUND')
    expect(errorBlock.text()).toContain('演示场景不存在')
    expect(errorBlock.text()).toContain('traceId: trace-sc')
    expect(errorBlock.find('.state-retry-button').exists()).toBe(true)
  })

  it('概览加载失败时展示错误态并可重试恢复', async () => {
    let failFirst = true
    const { wrapper } = await mountWithOverview((url) => {
      if (url.endsWith('/api/console/overview') && failFirst) {
        failFirst = false
        return jsonResponse(
          { error: { errorCode: 'INTERNAL_ERROR', message: '概览服务异常' }, traceId: 'trace-overview' },
          500,
        )
      }
      return undefined
    })

    const errorBlock = wrapper.find('.state-error')
    expect(errorBlock.text()).toContain('INTERNAL_ERROR')
    expect(errorBlock.text()).toContain('概览服务异常')
    expect(errorBlock.text()).toContain('traceId: trace-overview')

    await errorBlock.find('.state-retry-button').trigger('click')
    await flushPromises()
    expect(wrapper.findAll('.domain-card')).toHaveLength(8)
  })
})
