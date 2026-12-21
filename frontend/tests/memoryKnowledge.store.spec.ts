import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useMemoryKnowledgeStore } from '../src/stores/memoryKnowledge'
import type {
  KnowledgeOverviewDto,
  MemoryCleanupReportDto,
  MemoryCleanupReportEntryDto,
  MemoryListDto,
} from '../src/api/types'

type GlobalWithEnv = typeof globalThis & { __HARNESS_ENV__?: Record<string, unknown> }

const BASE = 'http://injected.example:8080'
const MEMORIES_URL = `${BASE}/api/console/memories`
const CLEANUP_URL = `${BASE}/api/console/memories/cleanup`
const CLEANUP_REPORTS_URL = `${BASE}/api/console/memories/cleanup/reports`
const OVERVIEW_URL = `${BASE}/api/console/knowledge/overview`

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

function memoryListPayload(total: number): MemoryListDto {
  return {
    items: [],
    total,
    counts: { l0: total, l1: 0, l2: 0, l3: 0, total },
  }
}

function cleanupReportPayload(
  overrides: Partial<MemoryCleanupReportDto> = {},
): MemoryCleanupReportDto {
  return {
    reportId: 'cleanup-1',
    scope: 'tenant',
    tenantId: 'demo-tenant',
    l0Count: 2,
    l1Count: 1,
    l2Count: 0,
    l3Count: 0,
    memoryCount: 3,
    cacheCount: 1,
    totalCount: 4,
    status: 'COMPLETED',
    ...overrides,
  }
}

function cleanupReportEntry(
  overrides: Partial<MemoryCleanupReportEntryDto> = {},
): MemoryCleanupReportEntryDto {
  return {
    reportId: 'cleanup-1',
    scope: 'tenant',
    tenantId: 'demo-tenant',
    l0Count: 2,
    l1Count: 1,
    l2Count: 0,
    l3Count: 0,
    memoryCount: 3,
    cacheCount: 1,
    totalCount: 4,
    status: 'COMPLETED',
    ...overrides,
  }
}

function overviewPayload(memoryTotal: number): KnowledgeOverviewDto {
  return {
    tenantId: 'demo-tenant',
    documentCount: 2,
    vectorCount: 4,
    graphNodeCount: 1,
    graphEdgeCount: 0,
    chunkCount: 3,
    ingestionJobCount: 1,
    completedJobCount: 1,
    failedJobCount: 0,
    memoryCounts: {
      l0: memoryTotal,
      l1: 0,
      l2: 0,
      l3: 0,
      total: memoryTotal,
    },
  }
}

describe('memoryKnowledge store 清理后刷新知识概览', () => {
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

  it('清理成功后并行刷新记忆列表、清理报告与知识概览计数', async () => {
    let serverMemoryTotal = 3
    const overviewCalls: number[] = []
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      const target = String(url)
      const method = String(init?.method ?? 'GET').toUpperCase()
      if (target === CLEANUP_URL && method === 'POST') {
        serverMemoryTotal = 0
        return Promise.resolve(jsonResponse(cleanupReportPayload()))
      }
      if (target === MEMORIES_URL && method === 'GET') {
        return Promise.resolve(jsonResponse(memoryListPayload(serverMemoryTotal)))
      }
      if (target === CLEANUP_REPORTS_URL && method === 'GET') {
        return Promise.resolve(
          jsonResponse({ items: [cleanupReportEntry()], total: 1 }),
        )
      }
      if (target === OVERVIEW_URL && method === 'GET') {
        overviewCalls.push(serverMemoryTotal)
        return Promise.resolve(jsonResponse(overviewPayload(serverMemoryTotal)))
      }
      return Promise.reject(new Error(`unexpected ${method} ${target}`))
    })
    const store = useMemoryKnowledgeStore()

    await store.loadKnowledgeOverview()
    expect(store.knowledgeOverview?.memoryCounts.total).toBe(3)
    expect(overviewCalls).toEqual([3])

    const report = await store.cleanup({})

    expect(report?.reportId).toBe('cleanup-1')
    expect(store.lastCleanupReport?.status).toBe('COMPLETED')
    expect(store.memoryTotal).toBe(0)
    expect(store.memoryCounts?.total).toBe(0)
    expect(store.cleanupReports).toHaveLength(1)
    // 清理成功后知识概览同步刷新为清理后的计数
    expect(overviewCalls).toEqual([3, 0])
    expect(store.knowledgeOverview?.memoryCounts.total).toBe(0)
  })

  it('清理失败时不刷新知识概览，保留原有概览数据', async () => {
    let overviewCount = 0
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      const target = String(url)
      const method = String(init?.method ?? 'GET').toUpperCase()
      if (target === OVERVIEW_URL && method === 'GET') {
        overviewCount += 1
        return Promise.resolve(jsonResponse(overviewPayload(3)))
      }
      if (target === CLEANUP_URL && method === 'POST') {
        return Promise.resolve(
          jsonResponse(
            {
              error: { code: 500, errorCode: 'INTERNAL_ERROR', message: '清理失败' },
              traceId: 'trace-cleanup-500',
            },
            500,
          ),
        )
      }
      return Promise.reject(new Error(`unexpected ${method} ${target}`))
    })
    const store = useMemoryKnowledgeStore()

    await store.loadKnowledgeOverview()
    expect(overviewCount).toBe(1)

    const report = await store.cleanup({})

    expect(report).toBeUndefined()
    expect(store.cleanupError?.errorCode).toBe('INTERNAL_ERROR')
    expect(overviewCount).toBe(1)
    expect(store.knowledgeOverview?.memoryCounts.total).toBe(3)
    expect(store.lastCleanupReport).toBeNull()
  })
})
