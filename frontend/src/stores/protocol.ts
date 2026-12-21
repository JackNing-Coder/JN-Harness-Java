/**
 * 协议适配域 store：协议总览与 SSE 连接统计、A2A 任务/链、AG-UI 运行与审批演示，
 * 以及既有协议端点（MCP JSON-RPC、A2A 卡片/任务/链、AG-UI 运行/事件/命令）的请求状态与结果。
 */
import { defineStore } from 'pinia'
import { ref } from 'vue'
import {
  getProtocolA2AChain,
  getProtocolOverview,
  getProtocolSseConnections,
  listProtocolA2AChains,
  listProtocolA2ATasks,
  listProtocolAgUiRuns,
  startProtocolDemoAgUiApproval,
  triggerProtocolDemoA2AChain,
} from '../api/console'
import type { ApiCallOptions } from '../api/http'
import {
  getA2AAgentCard as requestA2AAgentCard,
  getA2AChain as requestA2AChainDetail,
  getA2ATask as requestA2ATaskDetail,
  getAgUiEvents as requestAgUiEvents,
  invokeMcp as requestMcp,
  listA2AAgents as requestA2AAgents,
  runA2AChain as requestA2AChain,
  sendA2ATask as requestA2ATask,
  sendAgUiCommand as requestAgUiCommand,
  startAgUiRun as requestAgUiRun,
  type A2ABaseUrlQuery,
  type McpInvocationResult,
  type McpRequestOptions,
} from '../api/protocol'
import type {
  A2AAgentCard,
  A2AChainDetailResponse,
  A2AChainResult,
  A2ARunChainRequest,
  A2ASendTaskRequest,
  A2ATask,
  AgUiCommandRequest,
  AgUiCommandResult,
  AgUiEventsResponse,
  AgUiStartRunRequest,
  AgUiStartRunResponse,
  McpJsonRpcRequest,
  ProtocolA2AChainDto,
  ProtocolA2ATaskDto,
  ProtocolAgUiApprovalDto,
  ProtocolAgUiRunDto,
  ProtocolDemoA2AChainRequest,
  ProtocolDemoApprovalRequest,
  ProtocolOverviewDto,
  ProtocolSseConnectionsDto,
} from '../api/types'
import { combineRequestStates, createRequestState, runTracked, upsertByKey } from './helpers'

export const useProtocolStore = defineStore('protocol', () => {
  // 控制台协议域
  const overview = ref<ProtocolOverviewDto | null>(null)
  const a2aTasks = ref<ProtocolA2ATaskDto[]>([])
  const a2aChains = ref<ProtocolA2AChainDto[]>([])
  const selectedChain = ref<ProtocolA2AChainDto | null>(null)
  const aguiRuns = ref<ProtocolAgUiRunDto[]>([])
  const aguiApproval = ref<ProtocolAgUiApprovalDto | null>(null)
  const sseConnections = ref<ProtocolSseConnectionsDto | null>(null)

  // 既有协议端点
  const mcpResult = ref<McpInvocationResult | null>(null)
  const agentCards = ref<A2AAgentCard[]>([])
  const agentCard = ref<A2AAgentCard | null>(null)
  const lastA2ATask = ref<A2ATask | null>(null)
  const lastA2AChain = ref<A2AChainResult | null>(null)
  const lastA2AChainDetail = ref<A2AChainDetailResponse | null>(null)
  const aguiRun = ref<AgUiStartRunResponse | null>(null)
  const aguiEvents = ref<AgUiEventsResponse | null>(null)
  const lastAgUiCommand = ref<AgUiCommandResult | null>(null)

  const overviewState = createRequestState()
  const a2aTasksState = createRequestState()
  const a2aChainsState = createRequestState()
  const a2aChainState = createRequestState()
  const demoChainState = createRequestState()
  const aguiRunsState = createRequestState()
  const aguiApprovalState = createRequestState()
  const sseConnectionsState = createRequestState()
  const mcpState = createRequestState()
  const agentCardsState = createRequestState()
  const agentCardState = createRequestState()
  const a2aTaskState = createRequestState()
  const a2aChainResultState = createRequestState()
  const a2aChainDetailState = createRequestState()
  const aguiRunState = createRequestState()
  const aguiEventsState = createRequestState()
  const aguiCommandState = createRequestState()
  const combined = combineRequestStates([
    overviewState,
    a2aTasksState,
    a2aChainsState,
    a2aChainState,
    demoChainState,
    aguiRunsState,
    aguiApprovalState,
    sseConnectionsState,
    mcpState,
    agentCardsState,
    agentCardState,
    a2aTaskState,
    a2aChainResultState,
    a2aChainDetailState,
    aguiRunState,
    aguiEventsState,
    aguiCommandState,
  ])

  // -------------------------------------------------------------------------
  // 控制台协议域
  // -------------------------------------------------------------------------

  function loadOverview(options?: ApiCallOptions) {
    return runTracked(overviewState, () => getProtocolOverview(options), (data) => {
      overview.value = data
    })
  }

  function loadA2ATasks(options?: ApiCallOptions) {
    return runTracked(a2aTasksState, () => listProtocolA2ATasks(options), (data) => {
      a2aTasks.value = data.items
    })
  }

  function loadA2AChains(options?: ApiCallOptions) {
    return runTracked(a2aChainsState, () => listProtocolA2AChains(options), (data) => {
      a2aChains.value = data.items
    })
  }

  async function loadA2AChain(chainId: string, options?: ApiCallOptions) {
    const id = chainId.trim()
    if (!id) {
      return undefined
    }
    return runTracked(a2aChainState, () => getProtocolA2AChain(id, options), (data) => {
      selectedChain.value = data
      a2aChains.value = upsertByKey(a2aChains.value, data, (item) => item.chainId)
    })
  }

  async function triggerDemoA2AChain(
    request: ProtocolDemoA2AChainRequest = {},
    options?: ApiCallOptions,
  ) {
    const result = await runTracked(
      demoChainState,
      () => triggerProtocolDemoA2AChain(request, options),
      (data) => {
        selectedChain.value = data
        a2aChains.value = upsertByKey(a2aChains.value, data, (item) => item.chainId)
      },
    )
    if (result) {
      await Promise.all([loadA2ATasks(), loadA2AChains(), loadOverview()])
    }
    return result
  }

  async function startDemoAgUiApproval(
    request: ProtocolDemoApprovalRequest = {},
    options?: ApiCallOptions,
  ) {
    const result = await runTracked(
      aguiApprovalState,
      () => startProtocolDemoAgUiApproval(request, options),
      (data) => {
        aguiApproval.value = data
      },
    )
    if (result) {
      await Promise.all([loadAgUiRuns(), loadOverview()])
    }
    return result
  }

  /**
   * 以运行列表为运行状态单一事实来源：按 executionId 将最新 status 同步回运行/审批演示结果快照，
   * 避免顶部结果卡片停留在创建或演示接口返回时的初始状态。
   */
  function syncAgUiSnapshotStatus(items: ProtocolAgUiRunDto[]): void {
    const sync = <T extends { executionId: string; status: string }>(
      snapshot: T | null,
    ): T | null => {
      if (!snapshot) {
        return null
      }
      const matched = items.find((run) => run.executionId === snapshot.executionId)
      if (!matched || matched.status === snapshot.status) {
        return snapshot
      }
      return { ...snapshot, status: matched.status }
    }
    aguiRun.value = sync(aguiRun.value)
    aguiApproval.value = sync(aguiApproval.value)
  }

  function loadAgUiRuns(options?: ApiCallOptions) {
    return runTracked(aguiRunsState, () => listProtocolAgUiRuns(options), (data) => {
      aguiRuns.value = data.items
      syncAgUiSnapshotStatus(data.items)
    })
  }

  function loadSseConnections(options?: ApiCallOptions) {
    return runTracked(
      sseConnectionsState,
      () => getProtocolSseConnections(options),
      (data) => {
        sseConnections.value = data
      },
    )
  }

  // -------------------------------------------------------------------------
  // 既有协议端点：MCP / A2A / AG-UI
  // -------------------------------------------------------------------------

  function invokeMcpRequest(payload: McpJsonRpcRequest | string, options?: McpRequestOptions) {
    return runTracked(mcpState, () => requestMcp(payload, options), (data) => {
      mcpResult.value = data
    })
  }

  function discoverA2AAgents(query: A2ABaseUrlQuery = {}, options?: ApiCallOptions) {
    return runTracked(agentCardsState, () => requestA2AAgents(query, options), (data) => {
      agentCards.value = data.agents
    })
  }

  async function loadAgentCard(
    agentId: string,
    query: A2ABaseUrlQuery = {},
    options?: ApiCallOptions,
  ) {
    const id = agentId.trim()
    if (!id) {
      return undefined
    }
    return runTracked(agentCardState, () => requestA2AAgentCard(id, query, options), (data) => {
      agentCard.value = data
    })
  }

  function submitA2ATask(requestBody: A2ASendTaskRequest, options?: ApiCallOptions) {
    return runTracked(a2aTaskState, () => requestA2ATask(requestBody, options), (data) => {
      lastA2ATask.value = data
    })
  }

  async function loadA2ATaskDetail(taskId: string, options?: ApiCallOptions) {
    const id = taskId.trim()
    if (!id) {
      return undefined
    }
    return runTracked(a2aTaskState, () => requestA2ATaskDetail(id, options), (data) => {
      lastA2ATask.value = data
    })
  }

  function runA2AChain(requestBody: A2ARunChainRequest, options?: ApiCallOptions) {
    return runTracked(a2aChainResultState, () => requestA2AChain(requestBody, options), (data) => {
      lastA2AChain.value = data
    })
  }

  async function loadA2AChainDetail(chainId: string, options?: ApiCallOptions) {
    const id = chainId.trim()
    if (!id) {
      return undefined
    }
    return runTracked(
      a2aChainDetailState,
      () => requestA2AChainDetail(id, options),
      (data) => {
        lastA2AChainDetail.value = data
      },
    )
  }

  async function startAgUiRun(requestBody: AgUiStartRunRequest, options?: ApiCallOptions) {
    const result = await runTracked(
      aguiRunState,
      () => requestAgUiRun(requestBody, options),
      (data) => {
        aguiRun.value = data
        aguiEvents.value = null
      },
    )
    if (result) {
      await loadAgUiRuns()
    }
    return result
  }

  async function loadAgUiEvents(executionId: string, options?: ApiCallOptions) {
    const id = executionId.trim()
    if (!id) {
      return undefined
    }
    return runTracked(aguiEventsState, () => requestAgUiEvents(id, options), (data) => {
      aguiEvents.value = data
    })
  }

  async function dispatchAgUiCommand(
    executionId: string,
    command: AgUiCommandRequest | string,
    options?: ApiCallOptions,
  ) {
    const id = executionId.trim()
    if (!id) {
      return undefined
    }
    const result = await runTracked(
      aguiCommandState,
      () => requestAgUiCommand(id, command, options),
      (data) => {
        lastAgUiCommand.value = data
      },
    )
    if (result?.accepted) {
      await Promise.all([loadAgUiEvents(id), loadAgUiRuns()])
    }
    return result
  }

  function reset(): void {
    for (const state of [
      overviewState,
      a2aTasksState,
      a2aChainsState,
      a2aChainState,
      demoChainState,
      aguiRunsState,
      aguiApprovalState,
      sseConnectionsState,
      mcpState,
      agentCardsState,
      agentCardState,
      a2aTaskState,
      a2aChainResultState,
      a2aChainDetailState,
      aguiRunState,
      aguiEventsState,
      aguiCommandState,
    ]) {
      state.reset()
    }
    overview.value = null
    a2aTasks.value = []
    a2aChains.value = []
    selectedChain.value = null
    aguiRuns.value = []
    aguiApproval.value = null
    sseConnections.value = null
    mcpResult.value = null
    agentCards.value = []
    agentCard.value = null
    lastA2ATask.value = null
    lastA2AChain.value = null
    lastA2AChainDetail.value = null
    aguiRun.value = null
    aguiEvents.value = null
    lastAgUiCommand.value = null
  }

  return {
    overview,
    a2aTasks,
    a2aChains,
    selectedChain,
    aguiRuns,
    aguiApproval,
    sseConnections,
    mcpResult,
    agentCards,
    agentCard,
    lastA2ATask,
    lastA2AChain,
    lastA2AChainDetail,
    aguiRun,
    aguiEvents,
    lastAgUiCommand,
    overviewLoading: overviewState.loading,
    overviewError: overviewState.error,
    a2aTasksLoading: a2aTasksState.loading,
    a2aTasksError: a2aTasksState.error,
    a2aChainsLoading: a2aChainsState.loading,
    a2aChainsError: a2aChainsState.error,
    a2aChainLoading: a2aChainState.loading,
    a2aChainError: a2aChainState.error,
    demoChainLoading: demoChainState.loading,
    demoChainError: demoChainState.error,
    aguiRunsLoading: aguiRunsState.loading,
    aguiRunsError: aguiRunsState.error,
    aguiApprovalLoading: aguiApprovalState.loading,
    aguiApprovalError: aguiApprovalState.error,
    sseConnectionsLoading: sseConnectionsState.loading,
    sseConnectionsError: sseConnectionsState.error,
    mcpLoading: mcpState.loading,
    mcpError: mcpState.error,
    agentCardsLoading: agentCardsState.loading,
    agentCardsError: agentCardsState.error,
    agentCardLoading: agentCardState.loading,
    agentCardError: agentCardState.error,
    a2aTaskLoading: a2aTaskState.loading,
    a2aTaskError: a2aTaskState.error,
    a2aChainResultLoading: a2aChainResultState.loading,
    a2aChainResultError: a2aChainResultState.error,
    a2aChainDetailLoading: a2aChainDetailState.loading,
    a2aChainDetailError: a2aChainDetailState.error,
    aguiRunLoading: aguiRunState.loading,
    aguiRunError: aguiRunState.error,
    aguiEventsLoading: aguiEventsState.loading,
    aguiEventsError: aguiEventsState.error,
    aguiCommandLoading: aguiCommandState.loading,
    aguiCommandError: aguiCommandState.error,
    loading: combined.loading,
    error: combined.error,
    lastSeq: combined.lastSeq,
    loadOverview,
    loadA2ATasks,
    loadA2AChains,
    loadA2AChain,
    triggerDemoA2AChain,
    startDemoAgUiApproval,
    loadAgUiRuns,
    loadSseConnections,
    invokeMcpRequest,
    discoverA2AAgents,
    loadAgentCard,
    submitA2ATask,
    loadA2ATaskDetail,
    runA2AChain,
    loadA2AChainDetail,
    startAgUiRun,
    loadAgUiEvents,
    dispatchAgUiCommand,
    reset,
  }
})
