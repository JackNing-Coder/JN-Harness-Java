import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useProtocolStore } from '../src/stores/protocol'
import type {
  AgUiEventsResponse,
  AgUiStartRunResponse,
  ProtocolAgUiApprovalDto,
  ProtocolAgUiRunDto,
} from '../src/api/types'

type GlobalWithEnv = typeof globalThis & { __HARNESS_ENV__?: Record<string, unknown> }

const BASE = 'http://injected.example:8080'
const CONSOLE_RUNS_URL = `${BASE}/api/console/protocol/agui/runs`
const CONSOLE_OVERVIEW_URL = `${BASE}/api/console/protocol/overview`
const DEMO_APPROVAL_URL = `${BASE}/api/console/protocol/demo/agui-approval`
const AGUI_RUNS_URL = `${BASE}/api/protocol/agui/runs`

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function installInjectedEnv(): void {
  ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {
    apiBaseUrl: BASE,
    tenantId: 'demo-tenant',
    userId: 'demo-user',
    role: 'TENANT_ADMIN',
    serviceToken: 'demo-token',
    useProxy: false,
    proxyTarget: '',
  }
}

function aguiRunRow(
  executionId: string,
  status: string,
  overrides: Partial<ProtocolAgUiRunDto> = {},
): ProtocolAgUiRunDto {
  const terminal = status === 'FINISHED'
  return {
    executionId,
    agentId: 'approval-agent',
    sessionId: 'session-1',
    traceId: 'trace-1',
    tenantId: 'demo-tenant',
    eventCount: 3,
    lastSeq: 3,
    active: !terminal,
    terminal,
    pendingApproval: false,
    status,
    lastEventType: terminal ? 'run.finished' : 'run.started',
    lastEventTimestampMillis: 1700000000000,
    ...overrides,
  }
}

function approvalPayload(
  overrides: Partial<ProtocolAgUiApprovalDto> = {},
): ProtocolAgUiApprovalDto {
  return {
    executionId: 'exec-approval-1',
    agentId: 'approval-agent',
    sessionId: 'session-1',
    traceId: 'trace-1',
    tenantId: 'demo-tenant',
    status: 'RUNNING',
    ...overrides,
  }
}

function startRunPayload(overrides: Partial<AgUiStartRunResponse> = {}): AgUiStartRunResponse {
  return {
    executionId: 'exec-run-1',
    agentId: 'approval-agent',
    sessionId: 'session-1',
    tenantId: 'demo-tenant',
    traceId: 'trace-1',
    status: 'RUNNING',
    ...overrides,
  }
}

function emptyEventsPayload(executionId: string): AgUiEventsResponse {
  return {
    executionId,
    tenantId: 'demo-tenant',
    active: false,
    pendingApproval: false,
    events: [],
  }
}

describe('protocol store AG-UI 快照状态同步', () => {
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

  it('startAgUiRun 后列表刷新把 aguiRun 快照状态同步为列表最新状态', async () => {
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      const target = String(url)
      const method = String(init?.method ?? 'GET').toUpperCase()
      if (target === AGUI_RUNS_URL && method === 'POST') {
        return Promise.resolve(jsonResponse(startRunPayload()))
      }
      if (target === CONSOLE_RUNS_URL && method === 'GET') {
        return Promise.resolve(
          jsonResponse({ items: [aguiRunRow('exec-run-1', 'FINISHED')], total: 1 }),
        )
      }
      return Promise.reject(new Error(`unexpected ${method} ${target}`))
    })
    const store = useProtocolStore()

    const started = await store.startAgUiRun({ agentId: 'approval-agent', input: '运行演示' })

    expect(started?.status).toBe('RUNNING')
    expect(store.aguiRuns).toHaveLength(1)
    expect(store.aguiRuns[0].status).toBe('FINISHED')
    expect(store.aguiRun?.status).toBe('FINISHED')
    // 快照其余字段保持原样
    expect(store.aguiRun?.executionId).toBe('exec-run-1')
    expect(store.aguiRun?.agentId).toBe('approval-agent')
  })

  it('审批演示确认命令后列表刷新把 aguiApproval 快照状态同步为终态', async () => {
    let listStatus = 'RUNNING'
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      const target = String(url)
      const method = String(init?.method ?? 'GET').toUpperCase()
      if (target === DEMO_APPROVAL_URL && method === 'POST') {
        return Promise.resolve(jsonResponse(approvalPayload()))
      }
      if (target === CONSOLE_OVERVIEW_URL && method === 'GET') {
        return Promise.resolve(jsonResponse({}))
      }
      if (target === CONSOLE_RUNS_URL && method === 'GET') {
        return Promise.resolve(
          jsonResponse({ items: [aguiRunRow('exec-approval-1', listStatus)], total: 1 }),
        )
      }
      if (
        target === `${BASE}/api/protocol/agui/runs/exec-approval-1/commands` &&
        method === 'POST'
      ) {
        return Promise.resolve(
          jsonResponse({
            accepted: true,
            commandId: 'cmd-1',
            type: 'CONFIRM_APPROVAL',
            executionId: 'exec-approval-1',
          }),
        )
      }
      if (
        target === `${BASE}/api/protocol/agui/runs/exec-approval-1/events` &&
        method === 'GET'
      ) {
        return Promise.resolve(jsonResponse(emptyEventsPayload('exec-approval-1')))
      }
      return Promise.reject(new Error(`unexpected ${method} ${target}`))
    })
    const store = useProtocolStore()

    await store.startDemoAgUiApproval({ input: '审批演示' })
    expect(store.aguiApproval?.status).toBe('RUNNING')

    listStatus = 'FINISHED'
    const result = await store.dispatchAgUiCommand('exec-approval-1', {
      type: 'CONFIRM_APPROVAL',
      executionId: 'exec-approval-1',
      approver: 'demo-user',
    })

    expect(result?.accepted).toBe(true)
    expect(store.aguiRuns[0].status).toBe('FINISHED')
    expect(store.aguiApproval?.status).toBe('FINISHED')
    expect(store.aguiApproval?.executionId).toBe('exec-approval-1')
    expect(store.aguiApproval?.agentId).toBe('approval-agent')
  })

  it('列表中无匹配 executionId 或快照为空时保持快照不变', async () => {
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      const target = String(url)
      const method = String(init?.method ?? 'GET').toUpperCase()
      if (target === CONSOLE_RUNS_URL && method === 'GET') {
        return Promise.resolve(
          jsonResponse({ items: [aguiRunRow('exec-other', 'FINISHED')], total: 1 }),
        )
      }
      return Promise.reject(new Error(`unexpected ${method} ${target}`))
    })
    const store = useProtocolStore()
    store.aguiApproval = approvalPayload({ executionId: 'exec-approval-1', status: 'RUNNING' })

    await store.loadAgUiRuns()

    expect(store.aguiRun).toBeNull()
    expect(store.aguiApproval?.executionId).toBe('exec-approval-1')
    expect(store.aguiApproval?.status).toBe('RUNNING')
  })
})
