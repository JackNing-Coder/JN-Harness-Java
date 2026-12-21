/**
 * 轻量 SSE 客户端：基于 fetch + ReadableStream + TextDecoder，
 * 支持自动上下文请求头、Last-Event-ID 断点续传、按 seq 去重、终态事件自动结束与 close() 中断。
 * 同时适用于 /api/protocol/sse/{executionId} 与 /api/protocol/agui/runs/{executionId}/events/stream。
 */
import {
  HarnessApiError,
  buildRequestHeaders,
  buildRequestUrl,
  isHarnessApiError,
  parseErrorResponse,
  resolveRequestContext,
  type RequestContext,
} from './http'

/** 终态事件类型（后端 ProtocolEvent.isTerminal 口径）。 */
export const SSE_TERMINAL_EVENT_TYPES: ReadonlySet<string> = new Set(['run.finished', 'run.error'])

/** 解析后的单帧 SSE 事件。 */
export interface SseEvent {
  /** 事件 id（后端格式 executionId:seq，可能为空字符串）。 */
  id: string
  /** 事件类型（event 字段，缺省 message）。 */
  event: string
  /** 多行 data 以换行符拼接后的原始文本。 */
  data: string
  /** data 的 JSON 解析结果；非 JSON 或为空时为 undefined。 */
  payload?: unknown
  /** 从 id 解析出的序号；id 非序号格式时为 undefined。 */
  seq?: number
  /** 是否为终态事件。 */
  terminal: boolean
}

export type SseCloseReason = 'closed' | 'terminal' | 'eof' | 'error'

export interface SseCloseInfo {
  reason: SseCloseReason
  lastEventId?: string
  maxSeenSeq: number
  error?: HarnessApiError
}

export interface SseClientOptions {
  /** 接口路径或完整地址；相对路径会自动合并当前运行配置的 base URL。 */
  url: string
  /** 额外请求头（会覆盖默认头）。 */
  headers?: Record<string, string | undefined | null>
  /** 断线续传的 Last-Event-ID；存在时随请求头发送并作为 seq 去重起点。 */
  lastEventId?: string
  /** 外部取消信号；触发时等价于客户端主动关闭。 */
  signal?: AbortSignal
  /** 可覆盖请求上下文（默认取当前运行配置）。 */
  context?: RequestContext
  onOpen?: () => void
  onEvent?: (event: SseEvent) => void
  onError?: (error: HarnessApiError) => void
  onClose?: (info: SseCloseInfo) => void
}

export interface SseClientHandle {
  /** 主动中断连接并取消流读取。 */
  close: () => void
  /** 最近一次收到的事件 id（可用于重连时作为 Last-Event-ID）。 */
  lastEventId: () => string | undefined
  /** 已处理的最大事件序号。 */
  maxSeenSeq: () => number
  /** 连接是否已结束（主动关闭、终态、EOF 或错误）。 */
  closed: () => boolean
}

/** 从事件 id（executionId:seq 或纯数字）解析序号；非法格式返回 undefined。 */
export function parseEventSeq(id: string | undefined): number | undefined {
  if (!id) {
    return undefined
  }
  const trimmed = id.trim()
  if (trimmed === '') {
    return undefined
  }
  const separator = trimmed.lastIndexOf(':')
  const seqPart = separator >= 0 ? trimmed.slice(separator + 1) : trimmed
  if (!/^\d+$/.test(seqPart)) {
    return undefined
  }
  const seq = Number(seqPart)
  return Number.isSafeInteger(seq) && seq >= 0 ? seq : undefined
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

export function isTerminalSseEvent(eventName: string, payload: unknown): boolean {
  if (SSE_TERMINAL_EVENT_TYPES.has(eventName)) {
    return true
  }
  if (isRecord(payload)) {
    if (payload.terminal === true) {
      return true
    }
    if (typeof payload.type === 'string' && SSE_TERMINAL_EVENT_TYPES.has(payload.type)) {
      return true
    }
  }
  return false
}

function parseDataPayload(data: string): unknown {
  const trimmed = data.trim()
  if (trimmed === '') {
    return undefined
  }
  try {
    return JSON.parse(trimmed) as unknown
  } catch {
    return undefined
  }
}

const CR_CODE = 13
const LF_CODE = 10

/** 查找帧间空行分隔符（支持 CRLF CRLF、LF LF 与 CR CR，兼容跨 chunk 拼接后的完整缓冲）。 */
function findFrameBoundary(text: string): { index: number; length: number } | undefined {
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i)
    if (code === LF_CODE) {
      if (text.charCodeAt(i + 1) === LF_CODE) {
        return { index: i, length: 2 }
      }
      if (text.charCodeAt(i + 1) === CR_CODE && text.charCodeAt(i + 2) === LF_CODE) {
        return { index: i, length: 3 }
      }
    } else if (code === CR_CODE) {
      if (text.charCodeAt(i + 1) === CR_CODE) {
        return { index: i, length: 2 }
      }
      if (text.charCodeAt(i + 1) === LF_CODE) {
        if (text.charCodeAt(i + 2) === LF_CODE) {
          return { index: i, length: 3 }
        }
        if (text.charCodeAt(i + 2) === CR_CODE && text.charCodeAt(i + 3) === LF_CODE) {
          return { index: i, length: 4 }
        }
      }
    }
  }
  return undefined
}

/** 解析单帧 SSE 文本（不含帧间空行）：支持 id/event/data 字段、多行 data 拼接并忽略注释行。 */
export function parseSseFrame(frame: string): SseEvent | undefined {
  const lines = frame.split(/\r\n|\n|\r/)
  let id = ''
  let eventName = ''
  const dataLines: string[] = []
  for (const line of lines) {
    if (line === '' || line.startsWith(':')) {
      continue
    }
    const colon = line.indexOf(':')
    const field = colon === -1 ? line : line.slice(0, colon)
    let value = colon === -1 ? '' : line.slice(colon + 1)
    if (value.startsWith(' ')) {
      value = value.slice(1)
    }
    if (field === 'id') {
      id = value
    } else if (field === 'event') {
      eventName = value
    } else if (field === 'data') {
      dataLines.push(value)
    }
  }
  if (dataLines.length === 0) {
    return undefined
  }
  const data = dataLines.join('\n')
  const event = eventName || 'message'
  const payload = parseDataPayload(data)
  const seq = parseEventSeq(id)
  return {
    id,
    event,
    data,
    payload,
    seq,
    terminal: isTerminalSseEvent(event, payload),
  }
}

function isAbortLikeError(error: unknown): boolean {
  if (error instanceof Error && (error.name === 'AbortError' || error.name === 'TimeoutError')) {
    return true
  }
  return typeof error === 'object' && error !== null && (error as { code?: unknown }).code === 20
}

function describeError(error: unknown): string {
  if (error instanceof Error) {
    return error.message || error.name
  }
  return typeof error === 'string' ? error : 'unknown'
}

/**
 * 创建 SSE 客户端并立即发起连接。
 * 回调约定：onOpen 在响应 2xx 后触发；onEvent 仅对未重复且 seq 递增（或无法解析 seq）的事件触发；
 * 收到终态事件或流结束时触发 onClose；无法建立连接或非 2xx 响应触发 onError 后再触发 onClose(error)。
 */
export function createSseClient(options: SseClientOptions): SseClientHandle {
  const context = resolveRequestContext(options.context)
  const url = buildRequestUrl(options.url)
  const extraHeaders: Record<string, string | undefined | null> = {
    Accept: 'text/event-stream',
  }
  const trimmedInitialLastEventId = options.lastEventId?.trim()
  if (trimmedInitialLastEventId) {
    extraHeaders['Last-Event-ID'] = trimmedInitialLastEventId
  }
  if (options.headers) {
    Object.assign(extraHeaders, options.headers)
  }
  const headers = buildRequestHeaders(context, extraHeaders)

  const controller = new AbortController()
  let closeRequested = false
  let finalized = false
  let lastEventId: string | undefined = trimmedInitialLastEventId || undefined
  let maxSeenSeq = parseEventSeq(lastEventId) ?? 0
  let activeReader: ReadableStreamDefaultReader<Uint8Array> | undefined

  const finalize = (reason: SseCloseReason, error?: HarnessApiError) => {
    if (finalized) {
      return
    }
    finalized = true
    closeRequested = true
    try {
      options.onClose?.({
        reason,
        lastEventId,
        maxSeenSeq,
        ...(error ? { error } : {}),
      })
    } catch {
      // 回调异常不影响客户端收尾
    }
  }

  const cancelActiveReader = (): Promise<void> => {
    const reader = activeReader
    if (!reader) {
      return Promise.resolve()
    }
    activeReader = undefined
    try {
      return reader.cancel().catch(() => undefined)
    } catch {
      return Promise.resolve()
    }
  }

  const requestAbort = () => {
    closeRequested = true
    controller.abort()
    void cancelActiveReader()
  }

  const close = () => {
    if (finalized) {
      return
    }
    requestAbort()
  }

  const externalSignal = options.signal
  const onExternalAbort = () => {
    requestAbort()
  }
  if (externalSignal) {
    if (externalSignal.aborted) {
      closeRequested = true
      controller.abort()
    } else {
      externalSignal.addEventListener('abort', onExternalAbort, { once: true })
    }
  }

  const dispatchEvent = (event: SseEvent): 'delivered' | 'skipped' | 'terminal' => {
    if (event.id) {
      lastEventId = event.id
    }
    if (event.seq !== undefined) {
      if (event.seq <= maxSeenSeq) {
        return 'skipped'
      }
      maxSeenSeq = event.seq
    }
    try {
      options.onEvent?.(event)
    } catch {
      // 订阅者回调异常不影响后续事件解析
    }
    return event.terminal ? 'terminal' : 'delivered'
  }

  const run = async () => {
    try {
      if (closeRequested) {
        finalize('closed')
        return
      }
      const response = await fetch(url, {
        method: 'GET',
        headers,
        signal: controller.signal,
        cache: 'no-store',
      })
      if (!response.ok) {
        const headerTraceId =
          typeof response.headers?.get === 'function' ? response.headers.get('X-Trace-Id') : null
        const error = await parseErrorResponse(response, (headerTraceId || '').trim() || context.traceId)
        if (!closeRequested) {
          options.onError?.(error)
        }
        finalize('error', error)
        return
      }
      if (closeRequested) {
        finalize('closed')
        return
      }
      options.onOpen?.()
      if (!response.body) {
        finalize(closeRequested ? 'closed' : 'eof')
        return
      }

      const reader = response.body.getReader()
      activeReader = reader
      const decoder = new TextDecoder()
      let buffer = ''
      let terminalHit = false

      const drainFrames = (): SseEvent[] => {
        const events: SseEvent[] = []
        while (true) {
          const boundary = findFrameBoundary(buffer)
          if (!boundary) {
            break
          }
          const frame = buffer.slice(0, boundary.index)
          buffer = buffer.slice(boundary.index + boundary.length)
          const parsed = parseSseFrame(frame)
          if (parsed) {
            events.push(parsed)
          }
        }
        return events
      }

      while (!terminalHit) {
        const { value, done } = await reader.read()
        if (done) {
          break
        }
        if (value) {
          buffer += decoder.decode(value, { stream: true })
        }
        for (const event of drainFrames()) {
          const outcome = dispatchEvent(event)
          if (outcome === 'terminal') {
            terminalHit = true
            break
          }
        }
        if (closeRequested) {
          break
        }
      }

      if (terminalHit) {
        activeReader = undefined
        try {
          await reader.cancel()
        } catch {
          // 忽略取消异常
        }
        finalize('terminal')
        return
      }
      if (closeRequested) {
        activeReader = undefined
        finalize('closed')
        return
      }

      buffer += decoder.decode()
      if (buffer.trim() !== '') {
        const tail = parseSseFrame(buffer)
        buffer = ''
        if (tail) {
          const outcome = dispatchEvent(tail)
          if (outcome === 'terminal') {
            activeReader = undefined
            try {
              await reader.cancel()
            } catch {
              // 忽略取消异常
            }
            finalize('terminal')
            return
          }
        }
      }
      activeReader = undefined
      finalize(closeRequested ? 'closed' : 'eof')
    } catch (error) {
      activeReader = undefined
      if (closeRequested) {
        finalize('closed')
        return
      }
      if (isHarnessApiError(error)) {
        try {
          options.onError?.(error)
        } catch {
          // 忽略回调异常
        }
        finalize('error', error)
        return
      }
      if (externalSignal?.aborted || isAbortLikeError(error)) {
        finalize('closed')
        return
      }
      const wrapped = new HarnessApiError({
        status: 0,
        code: 0,
        errorCode: 'SSE_CONNECTION_ERROR',
        message: 'SSE 连接失败或已中断',
        details: { cause: describeError(error), url },
        traceId: context.traceId,
      })
      try {
        options.onError?.(wrapped)
      } catch {
        // 忽略回调异常
      }
      finalize('error', wrapped)
    } finally {
      if (externalSignal) {
        externalSignal.removeEventListener('abort', onExternalAbort)
      }
    }
  }

  void run()

  return {
    close,
    lastEventId: () => lastEventId,
    maxSeenSeq: () => maxSeenSeq,
    closed: () => finalized,
  }
}
