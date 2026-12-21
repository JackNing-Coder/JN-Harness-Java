/**
 * 会话调度域 store：会话列表与选中会话详情（状态机/队列/租约/执行/恢复事件），
 * 以及创建会话、提交命令、心跳、模拟心跳丢失、恢复、强制结束操作结果。
 */
import { defineStore } from 'pinia'
import { ref } from 'vue'
import {
  createSession as requestCreateSession,
  forceEndSession,
  getSessionDetail,
  listSessions,
  recoverSession,
  sendSessionHeartbeat,
  simulateSessionHeartbeatLoss,
  submitSessionCommand,
} from '../api/console'
import type { ApiCallOptions } from '../api/http'
import type {
  SessionCommandSubmitRequest,
  SessionCommandSubmittedDto,
  SessionCreateRequest,
  SessionDetailDto,
  SessionExecutionDto,
  SessionForceEndDto,
  SessionForceEndRequest,
  SessionHeartbeatLossDto,
  SessionHeartbeatRequest,
  SessionRecoverDto,
  SessionSummaryDto,
} from '../api/types'
import { combineRequestStates, createRequestState, runTracked } from './helpers'

export const useSessionsStore = defineStore('sessions', () => {
  const sessions = ref<SessionSummaryDto[]>([])
  const selectedSessionId = ref<string | null>(null)
  const detail = ref<SessionDetailDto | null>(null)

  const lastCommand = ref<SessionCommandSubmittedDto | null>(null)
  const lastHeartbeat = ref<SessionExecutionDto | null>(null)
  const lastHeartbeatLoss = ref<SessionHeartbeatLossDto | null>(null)
  const lastRecover = ref<SessionRecoverDto | null>(null)
  const lastForceEnd = ref<SessionForceEndDto | null>(null)

  const listState = createRequestState()
  const detailState = createRequestState()
  const createState = createRequestState()
  const commandState = createRequestState()
  const heartbeatState = createRequestState()
  const heartbeatLossState = createRequestState()
  const recoverState = createRequestState()
  const forceEndState = createRequestState()
  const combined = combineRequestStates([
    listState,
    detailState,
    createState,
    commandState,
    heartbeatState,
    heartbeatLossState,
    recoverState,
    forceEndState,
  ])

  function loadSessions(options?: ApiCallOptions) {
    return runTracked(listState, () => listSessions(options), (data) => {
      sessions.value = data.items
    })
  }

  async function loadSessionDetail(sessionId: string, options?: ApiCallOptions) {
    const id = sessionId.trim()
    if (!id) {
      return undefined
    }
    return runTracked(detailState, () => getSessionDetail(id, options), (data) => {
      selectedSessionId.value = data.sessionId
      detail.value = data
    })
  }

  function selectSession(sessionId: string | null): void {
    const next = sessionId && sessionId.trim() !== '' ? sessionId.trim() : null
    if (next === selectedSessionId.value) {
      return
    }
    selectedSessionId.value = next
    if (next === null || detail.value?.sessionId !== next) {
      detail.value = null
    }
  }

  async function createSession(request: SessionCreateRequest = {}, options?: ApiCallOptions) {
    const result = await runTracked(
      createState,
      () => requestCreateSession(request, options),
      (data) => {
        selectedSessionId.value = data.sessionId
        detail.value = data
      },
    )
    if (result) {
      await loadSessions()
    }
    return result
  }

  async function submitCommand(
    sessionId: string,
    request: SessionCommandSubmitRequest,
    options?: ApiCallOptions,
  ) {
    const id = sessionId.trim()
    if (!id) {
      return undefined
    }
    const result = await runTracked(
      commandState,
      () => submitSessionCommand(id, request, options),
      (data) => {
        lastCommand.value = data
      },
    )
    if (result) {
      await Promise.all([loadSessionDetail(id), loadSessions()])
    }
    return result
  }

  async function sendHeartbeat(
    sessionId: string,
    request?: SessionHeartbeatRequest,
    options?: ApiCallOptions,
  ) {
    const id = sessionId.trim()
    if (!id) {
      return undefined
    }
    const result = await runTracked(
      heartbeatState,
      () => sendSessionHeartbeat(id, request, options),
      (data) => {
        lastHeartbeat.value = data
      },
    )
    if (result) {
      await Promise.all([loadSessionDetail(id), loadSessions()])
    }
    return result
  }

  async function simulateHeartbeatLoss(sessionId: string, options?: ApiCallOptions) {
    const id = sessionId.trim()
    if (!id) {
      return undefined
    }
    const result = await runTracked(
      heartbeatLossState,
      () => simulateSessionHeartbeatLoss(id, options),
      (data) => {
        lastHeartbeatLoss.value = data
      },
    )
    if (result) {
      await Promise.all([loadSessionDetail(id), loadSessions()])
    }
    return result
  }

  async function recover(sessionId: string, options?: ApiCallOptions) {
    const id = sessionId.trim()
    if (!id) {
      return undefined
    }
    const result = await runTracked(
      recoverState,
      () => recoverSession(id, options),
      (data) => {
        lastRecover.value = data
      },
    )
    if (result) {
      await Promise.all([loadSessionDetail(id), loadSessions()])
    }
    return result
  }

  async function forceEnd(
    sessionId: string,
    request?: SessionForceEndRequest,
    options?: ApiCallOptions,
  ) {
    const id = sessionId.trim()
    if (!id) {
      return undefined
    }
    const result = await runTracked(
      forceEndState,
      () => forceEndSession(id, request, options),
      (data) => {
        lastForceEnd.value = data
      },
    )
    if (result) {
      await Promise.all([loadSessionDetail(id), loadSessions()])
    }
    return result
  }

  function clearActionResults(): void {
    lastCommand.value = null
    lastHeartbeat.value = null
    lastHeartbeatLoss.value = null
    lastRecover.value = null
    lastForceEnd.value = null
  }

  function reset(): void {
    for (const state of [
      listState,
      detailState,
      createState,
      commandState,
      heartbeatState,
      heartbeatLossState,
      recoverState,
      forceEndState,
    ]) {
      state.reset()
    }
    sessions.value = []
    selectedSessionId.value = null
    detail.value = null
    clearActionResults()
  }

  return {
    sessions,
    selectedSessionId,
    detail,
    lastCommand,
    lastHeartbeat,
    lastHeartbeatLoss,
    lastRecover,
    lastForceEnd,
    listLoading: listState.loading,
    listError: listState.error,
    detailLoading: detailState.loading,
    detailError: detailState.error,
    createLoading: createState.loading,
    createError: createState.error,
    commandLoading: commandState.loading,
    commandError: commandState.error,
    heartbeatLoading: heartbeatState.loading,
    heartbeatError: heartbeatState.error,
    heartbeatLossLoading: heartbeatLossState.loading,
    heartbeatLossError: heartbeatLossState.error,
    recoverLoading: recoverState.loading,
    recoverError: recoverState.error,
    forceEndLoading: forceEndState.loading,
    forceEndError: forceEndState.error,
    loading: combined.loading,
    error: combined.error,
    lastSeq: combined.lastSeq,
    loadSessions,
    loadSessionDetail,
    selectSession,
    createSession,
    submitCommand,
    sendHeartbeat,
    simulateHeartbeatLoss,
    recover,
    forceEnd,
    clearActionResults,
    reset,
  }
})
