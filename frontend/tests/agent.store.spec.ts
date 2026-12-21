import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { DEFAULT_TIMEOUT_MS } from '../src/api/http'
import {
  AGENT_SUBMIT_TIMEOUT_MS,
  resolveAgentSubmitTimeoutMs,
  useAgentStore,
} from '../src/stores/agent'
import type { AgentExecutionDto, AgentExecutionSummaryDto } from '../src/api/types'

type GlobalWithEnv = typeof globalThis & { __HARNESS_ENV__?: Record<string, unknown> }

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function executionPayload(overrides: Partial<AgentExecutionDto> = {}): AgentExecutionDto {
  return {
    executionId: 'exec-submit-1',
    sessionId: 'session-1',
    tenantId: 'demo-tenant',
    agentId: 'report-gen',
    traceId: 'trace-submit-1',
    status: 'COMPLETED',
    terminationReason: '模型自主得出结论',
    conclusion: '季度经营报告已生成',
    iterations: 1,
    inputTokens: 12,
    outputTokens: 8,
    totalTokens: 20,
    elapsedMs: 18300,
    trace: [],
    events: [],
    ...overrides,
  }
}

function summaryPayload(overrides: Partial<AgentExecutionSummaryDto> = {}): AgentExecutionSummaryDto {
  return {
    executionId: 'exec-submit-1',
    sessionId: 'session-1',
    tenantId: 'demo-tenant',
    agentId: 'report-gen',
    traceId: 'trace-submit-1',
    status: 'COMPLETED',
    terminationReason: '模型自主得出结论',
    conclusion: '季度经营报告已生成',
    iterations: 1,
    inputTokens: 12,
    outputTokens: 8,
    totalTokens: 20,
    elapsedMs: 18300,
    traceStepCount: 0,
    eventCount: 0,
    ...overrides,
  }
}

describe('agent store 提交执行超时', () => {
  const fetchMock = vi.fn()

  beforeEach(() => {
    localStorage.clear()
    ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {}
    fetchMock.mockReset()
    vi.stubGlobal('fetch', fetchMock)
    setActivePinia(createPinia())
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
    delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
    localStorage.clear()
  })

  it('resolveAgentSubmitTimeoutMs 默认取长超时，显式 options 优先，后端 timeoutMs 更长时加余量', () => {
    expect(AGENT_SUBMIT_TIMEOUT_MS).toBeGreaterThan(DEFAULT_TIMEOUT_MS)
    expect(resolveAgentSubmitTimeoutMs()).toBe(AGENT_SUBMIT_TIMEOUT_MS)
    expect(resolveAgentSubmitTimeoutMs({})).toBe(AGENT_SUBMIT_TIMEOUT_MS)
    expect(resolveAgentSubmitTimeoutMs({ timeoutMs: 5000 })).toBe(AGENT_SUBMIT_TIMEOUT_MS)
    expect(resolveAgentSubmitTimeoutMs({ timeoutMs: 30000 })).toBe(AGENT_SUBMIT_TIMEOUT_MS)
    expect(resolveAgentSubmitTimeoutMs({ timeoutMs: 200000 })).toBe(200000 + 15000)
    expect(resolveAgentSubmitTimeoutMs({ timeoutMs: 200000 }, { timeoutMs: 1000 })).toBe(1000)
    expect(resolveAgentSubmitTimeoutMs(undefined, { timeoutMs: 0 })).toBe(0)
  })

  it('提交执行超过 15s 默认值仍保持请求，直到 AGENT_SUBMIT_TIMEOUT_MS 才报 REQUEST_TIMEOUT', async () => {
    vi.useFakeTimers()
    fetchMock.mockImplementation((_url: string, init?: RequestInit) => {
      return new Promise<Response>((_resolve, reject) => {
        const signal = init?.signal
        if (signal?.aborted) {
          reject(new DOMException('Aborted', 'AbortError'))
          return
        }
        signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')))
      })
    })
    const store = useAgentStore()
    const pending = store.submitExecution({
      agentId: 'report-gen',
      input: '生成季度经营报告',
      executionId: 'exec-submit-1',
    })

    await vi.advanceTimersByTimeAsync(DEFAULT_TIMEOUT_MS + 1000)
    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(store.submitError).toBeNull()
    expect(store.submitLoading).toBe(true)
    const [url, init] = fetchMock.mock.calls[0] as [string, RequestInit]
    expect(String(url)).toContain('/api/console/agents/executions')
    expect(init.method).toBe('POST')

    await vi.advanceTimersByTimeAsync(AGENT_SUBMIT_TIMEOUT_MS)
    await expect(pending).resolves.toBeUndefined()
    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(store.submitLoading).toBe(false)
    expect(store.submitError?.errorCode).toBe('REQUEST_TIMEOUT')
    expect(store.submitError?.details?.timeoutMs).toBe(AGENT_SUBMIT_TIMEOUT_MS)
  })

  it('提交执行成功返回执行结果并刷新历史列表，请求体保留业务 timeoutMs', async () => {
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      const target = String(url)
      const method = String(init?.method ?? 'GET').toUpperCase()
      if (target.endsWith('/api/console/agents/executions') && method === 'POST') {
        return Promise.resolve(jsonResponse(executionPayload()))
      }
      if (target.endsWith('/api/console/agents/executions') && method === 'GET') {
        return Promise.resolve(jsonResponse({ items: [summaryPayload()], total: 1 }))
      }
      return Promise.reject(new Error(`unexpected ${method} ${target}`))
    })
    const store = useAgentStore()
    const result = await store.submitExecution({
      agentId: 'report-gen',
      input: '生成季度经营报告',
      executionId: 'exec-submit-1',
      timeoutMs: 30000,
    })

    expect(result?.executionId).toBe('exec-submit-1')
    expect(store.selectedExecutionId).toBe('exec-submit-1')
    expect(store.execution?.status).toBe('COMPLETED')
    expect(store.executions).toHaveLength(1)
    expect(store.submitError).toBeNull()
    expect(fetchMock).toHaveBeenCalledTimes(2)
    const [, postInit] = fetchMock.mock.calls[0] as [string, RequestInit]
    const postBody = JSON.parse(String(postInit.body)) as Record<string, unknown>
    expect(postBody.timeoutMs).toBe(30000)
    expect(postBody.executionId).toBe('exec-submit-1')
  })
})
