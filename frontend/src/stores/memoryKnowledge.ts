/**
 * 记忆与知识域 store：L0–L3 记忆列表/详情/清理报告、知识概览、知识图谱与统一检索结果。
 * 筛选条件保存在 store 中，重复加载沿用最近一次查询；后发请求优先。
 */
import { defineStore } from 'pinia'
import { ref } from 'vue'
import {
  cleanupMemories,
  getKnowledgeGraph,
  getKnowledgeOverview,
  getMemoryDetail,
  listMemories,
  listMemoryCleanupReports,
  retrieveKnowledge,
  type KnowledgeGraphQuery,
  type MemoryListQuery,
} from '../api/console'
import type { ApiCallOptions } from '../api/http'
import type {
  KnowledgeGraphDto,
  KnowledgeOverviewDto,
  KnowledgeRetrieveRequest,
  KnowledgeRetrieveResponse,
  MemoryCleanupReportDto,
  MemoryCleanupReportEntryDto,
  MemoryCleanupRequest,
  MemoryCountsDto,
  MemoryRecordDto,
} from '../api/types'
import { combineRequestStates, createRequestState, runTracked } from './helpers'

export const useMemoryKnowledgeStore = defineStore('memoryKnowledge', () => {
  const memories = ref<MemoryRecordDto[]>([])
  const memoryTotal = ref(0)
  const memoryCounts = ref<MemoryCountsDto | null>(null)
  const memoryQuery = ref<MemoryListQuery>({})
  const selectedMemory = ref<MemoryRecordDto | null>(null)
  const cleanupReports = ref<MemoryCleanupReportEntryDto[]>([])
  const lastCleanupReport = ref<MemoryCleanupReportDto | null>(null)

  const knowledgeOverview = ref<KnowledgeOverviewDto | null>(null)
  const graph = ref<KnowledgeGraphDto | null>(null)
  const graphQuery = ref<KnowledgeGraphQuery>({})
  const retrieval = ref<KnowledgeRetrieveResponse | null>(null)

  const memoriesState = createRequestState()
  const memoryDetailState = createRequestState()
  const cleanupState = createRequestState()
  const cleanupReportsState = createRequestState()
  const knowledgeOverviewState = createRequestState()
  const graphState = createRequestState()
  const retrieveState = createRequestState()
  const combined = combineRequestStates([
    memoriesState,
    memoryDetailState,
    cleanupState,
    cleanupReportsState,
    knowledgeOverviewState,
    graphState,
    retrieveState,
  ])

  function loadMemories(query?: MemoryListQuery, options?: ApiCallOptions) {
    if (query !== undefined) {
      memoryQuery.value = { ...query }
    }
    return runTracked(memoriesState, () => listMemories(memoryQuery.value, options), (data) => {
      memories.value = data.items
      memoryTotal.value = data.total
      memoryCounts.value = data.counts
    })
  }

  async function loadMemoryDetail(memoryId: string, options?: ApiCallOptions) {
    const id = memoryId.trim()
    if (!id) {
      return undefined
    }
    return runTracked(memoryDetailState, () => getMemoryDetail(id, options), (data) => {
      selectedMemory.value = data
    })
  }

  function clearSelectedMemory(): void {
    selectedMemory.value = null
  }

  async function cleanup(request?: MemoryCleanupRequest, options?: ApiCallOptions) {
    const result = await runTracked(
      cleanupState,
      () => cleanupMemories(request, options),
      (data) => {
        lastCleanupReport.value = data
      },
    )
    if (result) {
      await Promise.all([loadMemories(), loadCleanupReports(), loadKnowledgeOverview()])
    }
    return result
  }

  function loadCleanupReports(options?: ApiCallOptions) {
    return runTracked(cleanupReportsState, () => listMemoryCleanupReports(options), (data) => {
      cleanupReports.value = data.items
    })
  }

  function loadKnowledgeOverview(options?: ApiCallOptions) {
    return runTracked(knowledgeOverviewState, () => getKnowledgeOverview(options), (data) => {
      knowledgeOverview.value = data
    })
  }

  function loadGraph(query?: KnowledgeGraphQuery, options?: ApiCallOptions) {
    if (query !== undefined) {
      graphQuery.value = { ...query }
    }
    return runTracked(graphState, () => getKnowledgeGraph(graphQuery.value, options), (data) => {
      graph.value = data
    })
  }

  function retrieve(request: KnowledgeRetrieveRequest, options?: ApiCallOptions) {
    return runTracked(retrieveState, () => retrieveKnowledge(request, options), (data) => {
      retrieval.value = data
    })
  }

  function clearRetrieval(): void {
    retrieval.value = null
  }

  function reset(): void {
    for (const state of [
      memoriesState,
      memoryDetailState,
      cleanupState,
      cleanupReportsState,
      knowledgeOverviewState,
      graphState,
      retrieveState,
    ]) {
      state.reset()
    }
    memories.value = []
    memoryTotal.value = 0
    memoryCounts.value = null
    memoryQuery.value = {}
    selectedMemory.value = null
    cleanupReports.value = []
    lastCleanupReport.value = null
    knowledgeOverview.value = null
    graph.value = null
    graphQuery.value = {}
    retrieval.value = null
  }

  return {
    memories,
    memoryTotal,
    memoryCounts,
    memoryQuery,
    selectedMemory,
    cleanupReports,
    lastCleanupReport,
    knowledgeOverview,
    graph,
    graphQuery,
    retrieval,
    memoriesLoading: memoriesState.loading,
    memoriesError: memoriesState.error,
    memoryDetailLoading: memoryDetailState.loading,
    memoryDetailError: memoryDetailState.error,
    cleanupLoading: cleanupState.loading,
    cleanupError: cleanupState.error,
    cleanupReportsLoading: cleanupReportsState.loading,
    cleanupReportsError: cleanupReportsState.error,
    knowledgeOverviewLoading: knowledgeOverviewState.loading,
    knowledgeOverviewError: knowledgeOverviewState.error,
    graphLoading: graphState.loading,
    graphError: graphState.error,
    retrieveLoading: retrieveState.loading,
    retrieveError: retrieveState.error,
    loading: combined.loading,
    error: combined.error,
    lastSeq: combined.lastSeq,
    loadMemories,
    loadMemoryDetail,
    clearSelectedMemory,
    cleanup,
    loadCleanupReports,
    loadKnowledgeOverview,
    loadGraph,
    retrieve,
    clearRetrieval,
    reset,
  }
})
