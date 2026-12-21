/**
 * 既有协议端点（MCP / A2A / AG-UI / 通用 SSE）封装，不改变后端既有契约。
 * 同时提供 SSE 地址构造与客户端构造，供 Agent 面板与协议面板直接使用。
 */
import { get, post, request, type ApiCallOptions } from './http'
import {
  createSseClient,
  parseSseFrame,
  type SseClientHandle,
  type SseClientOptions,
  type SseEvent,
} from './sse'
import type {
  A2AAgentCard,
  A2AChainDetailResponse,
  A2AChainResult,
  A2ADiscoveryResponse,
  A2ARunChainRequest,
  A2ASendTaskRequest,
  A2ATask,
  AgUiCommandRequest,
  AgUiCommandResult,
  AgUiEventsResponse,
  AgUiStartRunRequest,
  AgUiStartRunResponse,
  McpJsonRpcRequest,
  McpJsonRpcResponse,
} from './types'

export const PROTOCOL_API_PREFIX = '/api/protocol'

function encodeSegment(value: string): string {
  return encodeURIComponent(value)
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function asMcpJsonRpcResponse(value: unknown): McpJsonRpcResponse | undefined {
  return isRecord(value) ? (value as unknown as McpJsonRpcResponse) : undefined
}

function parseMcpJsonResponse(text: string): McpJsonRpcResponse | undefined {
  const trimmed = text.trim()
  if (!trimmed) {
    return undefined
  }
  try {
    return asMcpJsonRpcResponse(JSON.parse(trimmed))
  } catch {
    return undefined
  }
}

// ---------------------------------------------------------------------------
// SSE 地址与客户端构造
// ---------------------------------------------------------------------------

/** 通用 SSE 端点：/api/protocol/sse/{executionId}。 */
export function protocolSseEndpoint(executionId: string): string {
  return `${PROTOCOL_API_PREFIX}/sse/${encodeSegment(executionId)}`
}

/** AG-UI 事件查询端点：/api/protocol/agui/runs/{executionId}/events。 */
export function agUiEventsEndpoint(executionId: string): string {
  return `${PROTOCOL_API_PREFIX}/agui/runs/${encodeSegment(executionId)}/events`
}

/** AG-UI 事件流端点：/api/protocol/agui/runs/{executionId}/events/stream。 */
export function agUiEventStreamEndpoint(executionId: string): string {
  return `${PROTOCOL_API_PREFIX}/agui/runs/${encodeSegment(executionId)}/events/stream`
}

/** AG-UI 命令端点：/api/protocol/agui/runs/{executionId}/commands。 */
export function agUiCommandsEndpoint(executionId: string): string {
  return `${PROTOCOL_API_PREFIX}/agui/runs/${encodeSegment(executionId)}/commands`
}

export type ProtocolSseClientOptions = Omit<SseClientOptions, 'url'>

/** 创建通用 SSE 客户端（/api/protocol/sse/{executionId}），支持 Last-Event-ID 续传与 seq 去重。 */
export function createProtocolSseClient(
  executionId: string,
  options: ProtocolSseClientOptions = {},
): SseClientHandle {
  return createSseClient({ ...options, url: protocolSseEndpoint(executionId) })
}

/** 创建 AG-UI 事件流客户端（/api/protocol/agui/runs/{executionId}/events/stream）。 */
export function createAgUiEventStream(
  executionId: string,
  options: ProtocolSseClientOptions = {},
): SseClientHandle {
  return createSseClient({ ...options, url: agUiEventStreamEndpoint(executionId) })
}

// ---------------------------------------------------------------------------
// MCP JSON-RPC
// ---------------------------------------------------------------------------

export interface McpRequestOptions extends ApiCallOptions {
  /** 为 true 时以 Accept: text/event-stream 请求单帧 SSE 响应。 */
  sse?: boolean
  /** 附加 X-Agent-Id 请求头。 */
  agentId?: string
  /** 附加 X-Execution-Id 请求头。 */
  executionId?: string
}

export interface McpInvocationResult {
  /** 是否按单帧 SSE 方式请求。 */
  sse: boolean
  /** 服务端原始响应文本（SSE 模式下为完整 event/data 帧）。 */
  raw: string
  /** 解析后的 JSON-RPC 响应；无法解析时为 undefined。 */
  response?: McpJsonRpcResponse
  /** SSE 帧解析结果（仅 sse=true 且响应为可解析帧时提供）。 */
  frame?: SseEvent
}

let mcpRequestIdSeq = 0

/** 构造 MCP tools/list 请求体。 */
export function buildMcpToolsListRequest(id: string | number = `tools-list-${++mcpRequestIdSeq}`): McpJsonRpcRequest {
  return { jsonrpc: '2.0', id, method: 'tools/list' }
}

/** 构造 MCP tools/call 请求体。 */
export function buildMcpToolsCallRequest(
  name: string,
  args: Record<string, unknown> = {},
  id: string | number = `tools-call-${++mcpRequestIdSeq}`,
): McpJsonRpcRequest {
  return {
    jsonrpc: '2.0',
    id,
    method: 'tools/call',
    params: { name, arguments: args },
  }
}

/**
 * 调用 MCP Server（POST /api/protocol/mcp）。
 * 默认返回 JSON-RPC 对象；sse=true 时请求单帧 SSE 并同时返回原始帧与解析结果。
 */
export async function invokeMcp(
  payload: McpJsonRpcRequest | string,
  options: McpRequestOptions = {},
): Promise<McpInvocationResult> {
  const { sse = false, agentId, executionId, headers, ...callOptions } = options
  const extraHeaders: Record<string, string | undefined | null> = {
    ...(headers ?? {}),
    Accept: sse ? 'text/event-stream' : 'application/json',
  }
  if (agentId && agentId.trim() !== '') {
    extraHeaders['X-Agent-Id'] = agentId.trim()
  }
  if (executionId && executionId.trim() !== '') {
    extraHeaders['X-Execution-Id'] = executionId.trim()
  }
  const body = typeof payload === 'string' ? payload : JSON.stringify(payload)
  const result = await request<unknown>(`${PROTOCOL_API_PREFIX}/mcp`, {
    ...callOptions,
    method: 'POST',
    body,
    headers: extraHeaders,
  })
  if (sse) {
    const raw = typeof result === 'string' ? result : result === undefined ? '' : JSON.stringify(result)
    const frame = parseSseFrame(raw)
    const response =
      asMcpJsonRpcResponse(frame?.payload) ?? asMcpJsonRpcResponse(result) ?? parseMcpJsonResponse(raw)
    return { sse: true, raw, response, ...(frame ? { frame } : {}) }
  }
  if (typeof result === 'string') {
    return { sse: false, raw: result, response: parseMcpJsonResponse(result) }
  }
  const raw = result === undefined ? '' : JSON.stringify(result)
  return {
    sse: false,
    raw,
    response: asMcpJsonRpcResponse(result),
  }
}

// ---------------------------------------------------------------------------
// A2A
// ---------------------------------------------------------------------------

export interface A2ABaseUrlQuery {
  baseUrl?: string
}

/** 发现当前租户可用的 A2A Agent 卡片列表。 */
export function listA2AAgents(
  query: A2ABaseUrlQuery = {},
  options?: ApiCallOptions,
): Promise<A2ADiscoveryResponse> {
  return get<A2ADiscoveryResponse>(`${PROTOCOL_API_PREFIX}/a2a/agents`, {
    ...(options ?? {}),
    query: { baseUrl: query.baseUrl },
  })
}

/** 查询指定 Agent 的 A2A 卡片。 */
export function getA2AAgentCard(
  agentId: string,
  query: A2ABaseUrlQuery = {},
  options?: ApiCallOptions,
): Promise<A2AAgentCard> {
  return get<A2AAgentCard>(`${PROTOCOL_API_PREFIX}/a2a/agents/${encodeSegment(agentId)}/card`, {
    ...(options ?? {}),
    query: { baseUrl: query.baseUrl },
  })
}

/** 发送 A2A 任务并返回任务结果。 */
export function sendA2ATask(requestBody: A2ASendTaskRequest, options?: ApiCallOptions): Promise<A2ATask> {
  return post<A2ATask>(`${PROTOCOL_API_PREFIX}/a2a/tasks`, requestBody, options)
}

/** 按任务 ID 查询 A2A 任务。 */
export function getA2ATask(taskId: string, options?: ApiCallOptions): Promise<A2ATask> {
  return get<A2ATask>(`${PROTOCOL_API_PREFIX}/a2a/tasks/${encodeSegment(taskId)}`, options)
}

/** 触发 A2A 链式协同运行。 */
export function runA2AChain(requestBody: A2ARunChainRequest, options?: ApiCallOptions): Promise<A2AChainResult> {
  return post<A2AChainResult>(`${PROTOCOL_API_PREFIX}/a2a/chains`, requestBody, options)
}

/** 查询 A2A 链路详情（含子任务列表）。 */
export function getA2AChain(chainId: string, options?: ApiCallOptions): Promise<A2AChainDetailResponse> {
  return get<A2AChainDetailResponse>(`${PROTOCOL_API_PREFIX}/a2a/chains/${encodeSegment(chainId)}`, options)
}

// ---------------------------------------------------------------------------
// AG-UI
// ---------------------------------------------------------------------------

/** 启动 AG-UI 异步运行。 */
export function startAgUiRun(
  requestBody: AgUiStartRunRequest,
  options?: ApiCallOptions,
): Promise<AgUiStartRunResponse> {
  return post<AgUiStartRunResponse>(`${PROTOCOL_API_PREFIX}/agui/runs`, requestBody, options)
}

/** 查询 AG-UI 运行的事件历史与状态。 */
export function getAgUiEvents(executionId: string, options?: ApiCallOptions): Promise<AgUiEventsResponse> {
  return get<AgUiEventsResponse>(agUiEventsEndpoint(executionId), options)
}

/**
 * 发送 AG-UI 命令（confirm-approval / reject-approval / interrupt 等）。
 * 后端接收原始 JSON 字符串，此处自动将对象序列化为 JSON 文本。
 */
export function sendAgUiCommand(
  executionId: string,
  command: AgUiCommandRequest | string,
  options?: ApiCallOptions,
): Promise<AgUiCommandResult> {
  const body = typeof command === 'string' ? command : JSON.stringify(command)
  return post<AgUiCommandResult>(agUiCommandsEndpoint(executionId), body, options)
}
