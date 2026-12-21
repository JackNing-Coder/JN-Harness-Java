/**
 * Agent 执行域 store：Agent 列表、执行历史、当前执行详情与事件时间线。
 * 事件按 seq 升序去重追加（供 SSE 实时流与续传重放共用），后发请求优先。
 */
import { defineStore } from 'pinia'
import { ref } from 'vue'
import {
  getAgentExecution,
  getAgentExecutionEvents,
  listAgentExecutions,
  listAgents,
  submitAgentExecution,
} from '../api/console'
import type { ApiCallOptions } from '../api/http'
import type {
  AgentDto,
  AgentEventDto,
  AgentExecutionDto,
  AgentExecutionRequest,
  AgentExecutionSummaryDto,
} from '../api/types'
import { combineRequestStates, createRequestState, runTracked, upsertByKey } from './helpers'

function normalizeId(value: string): string {
  return value.trim()
}

function sortEvents(list: AgentEventDto[]): AgentEventDto[] {
  return list.slice().sort((a, b) => a.seq - b.seq)
}

function maxEventSeq(list: AgentEventDto[]): number {
  return list.reduce((max, event) => Math.max(max, event.seq), 0)
}

/**
 * Agent 提交执行的默认 HTTP 超时（毫秒）。
 * 真实模型多轮工具调用耗时可超过 http.ts 的 15s 默认值，沿用会导致前端误报 REQUEST_TIMEOUT。
 */
export const AGENT_SUBMIT_TIMEOUT_MS = 180000

/** HTTP 请求超时相对后端执行 timeoutMs 的额外余量（毫秒），覆盖结果序列化与网络往返。 */
const AGENT_SUBMIT_TIMEOUT_MARGIN_MS = 15000

/**
 * 解析提交执行应使用的 HTTP 超时：显式传入 options.timeoutMs 优先；
 * 否则取默认值与「后端执行 timeoutMs + 余量」的较大值。
 */
export function resolveAgentSubmitTimeoutMs(
  request?: Pick<AgentExecutionRequest, 'timeoutMs'>,
  options?: ApiCallOptions,
): number {
  if (options?.timeoutMs !== undefined) {
    return options.timeoutMs
  }
  const executionTimeoutMs = request?.timeoutMs
  if (
    typeof executionTimeoutMs === 'number' &&
    Number.isFinite(executionTimeoutMs) &&
    executionTimeoutMs > 0
  ) {
    return Math.max(AGENT_SUBMIT_TIMEOUT_MS, executionTimeoutMs + AGENT_SUBMIT_TIMEOUT_MARGIN_MS)
  }
  return AGENT_SUBMIT_TIMEOUT_MS
}

export const useAgentStore = defineStore('agent', () => {
  const agents = ref<AgentDto[]>([])
  const executions = ref<AgentExecutionSummaryDto[]>([])
  const selectedExecutionId = ref<string | null>(null)
  const execution = ref<AgentExecutionDto | null>(null)
  const events = ref<AgentEventDto[]>([])
  const maxSeq = ref(0)

  const agentsState = createRequestState()
  const executionsState = createRequestState()
  const executionState = createRequestState()
  const eventsState = createRequestState()
  const submitState = createRequestState()
  const combined = combineRequestStates([
    agentsState,
    executionsState,
    executionState,
    eventsState,
    submitState,
  ])

  function loadAgents(options?: ApiCallOptions) {
    return runTracked(agentsState, () => listAgents(options), (data) => {
      agents.value = data.items
    })
  }

  function loadExecutions(options?: ApiCallOptions) {
    return runTracked(executionsState, () => listAgentExecutions(options), (data) => {
      executions.value = data.items
    })
  }

  async function loadExecution(executionId: string, options?: ApiCallOptions) {
    const id = normalizeId(executionId)
    if (!id) {
      return undefined
    }
    return runTracked(
      executionState,
      () => getAgentExecution(id, options),
      (data) => {
        selectedExecutionId.value = data.executionId
        execution.value = data
        events.value = sortEvents(data.events ?? [])
        maxSeq.value = maxEventSeq(events.value)
      },
    )
  }

  function appendEventsInternal(id: string, incoming: AgentEventDto[]): void {
    if (incoming.length === 0) {
      return
    }
    const matching = incoming
      .filter((event) => !event.executionId || event.executionId === id)
      .sort((a, b) => a.seq - b.seq)
    if (matching.length === 0) {
      return
    }
    let currentMax = maxSeq.value
    const appended: AgentEventDto[] = []
    for (const event of matching) {
      if (event.seq > currentMax) {
        appended.push(event)
        currentMax = event.seq
      }
    }
    if (appended.length > 0) {
      events.value = [...events.value, ...appended]
      maxSeq.value = currentMax
    }
  }

  async function loadEvents(executionId: string, afterSeq = 0, options?: ApiCallOptions) {
    const id = normalizeId(executionId)
    if (!id) {
      return undefined
    }
    return runTracked(
      eventsState,
      () => getAgentExecutionEvents(id, { afterSeq }, options),
      (data) => {
        const targetId = data.executionId || id
        if (selectedExecutionId.value !== null && selectedExecutionId.value !== targetId) {
          return
        }
        if (selectedExecutionId.value === null) {
          selectedExecutionId.value = targetId
          events.value = []
          maxSeq.value = 0
        }
        appendEventsInternal(targetId, data.events ?? [])
        if (typeof data.maxSeq === 'number') {
          maxSeq.value = Math.max(maxSeq.value, data.maxSeq)
        }
      },
    )
  }

  async function submitExecution(request: AgentExecutionRequest, options?: ApiCallOptions) {
    const callOptions: ApiCallOptions = {
      ...options,
      timeoutMs: resolveAgentSubmitTimeoutMs(request, options),
    }
    const result = await runTracked(
      submitState,
      () => submitAgentExecution(request, callOptions),
      (data) => {
        selectedExecutionId.value = data.executionId
        execution.value = data
        events.value = sortEvents(data.events ?? [])
        maxSeq.value = maxEventSeq(events.value)
        const summary: AgentExecutionSummaryDto = {
          executionId: data.executionId,
          sessionId: data.sessionId,
          tenantId: data.tenantId,
          agentId: data.agentId,
          traceId: data.traceId,
          status: data.status,
          terminationReason: data.terminationReason,
          conclusion: data.conclusion,
          iterations: data.iterations,
          inputTokens: data.inputTokens,
          outputTokens: data.outputTokens,
          totalTokens: data.totalTokens,
          errorCode: data.errorCode,
          errorMessage: data.errorMessage,
          startedAt: data.startedAt,
          finishedAt: data.finishedAt,
          elapsedMs: data.elapsedMs,
          traceStepCount: data.trace?.length ?? 0,
          eventCount: data.events?.length ?? 0,
        }
        executions.value = upsertByKey(executions.value, summary, (item) => item.executionId)
      },
    )
    if (result) {
      await loadExecutions()
    }
    return result
  }

  /** 追加事件（SSE 实时流/续传）：仅接受当前选中执行且 seq 大于已处理最大值的事件。 */
  function appendEvents(executionId: string, incoming: AgentEventDto[]): void {
    const id = normalizeId(executionId)
    if (!id) {
      return
    }
    if (selectedExecutionId.value === null) {
      selectedExecutionId.value = id
    }
    if (selectedExecutionId.value !== id) {
      return
    }
    appendEventsInternal(id, incoming)
  }

  function appendEvent(executionId: string, event: AgentEventDto): void {
    appendEvents(executionId, [event])
  }

  /** 清空当前事件与最大序号，供从头重放 SSE 时重新累计。 */
  function resetEvents(): void {
    events.value = []
    maxSeq.value = 0
  }

  function selectExecution(executionId: string | null): void {
    const next = executionId && executionId.trim() !== '' ? executionId.trim() : null
    if (next === selectedExecutionId.value) {
      return
    }
    selectedExecutionId.value = next
    if (next === null || execution.value?.executionId !== next) {
      execution.value = null
      events.value = []
      maxSeq.value = 0
    }
  }

  function reset(): void {
    agentsState.reset()
    executionsState.reset()
    executionState.reset()
    eventsState.reset()
    submitState.reset()
    agents.value = []
    executions.value = []
    selectedExecutionId.value = null
    execution.value = null
    events.value = []
    maxSeq.value = 0
  }

  return {
    agents,
    executions,
    selectedExecutionId,
    execution,
    events,
    maxSeq,
    agentsLoading: agentsState.loading,
    agentsError: agentsState.error,
    executionsLoading: executionsState.loading,
    executionsError: executionsState.error,
    executionLoading: executionState.loading,
    executionError: executionState.error,
    eventsLoading: eventsState.loading,
    eventsError: eventsState.error,
    submitLoading: submitState.loading,
    submitError: submitState.error,
    loading: combined.loading,
    error: combined.error,
    lastSeq: combined.lastSeq,
    loadAgents,
    loadExecutions,
    loadExecution,
    loadEvents,
    submitExecution,
    appendEvents,
    appendEvent,
    resetEvents,
    selectExecution,
    reset,
  }
})
