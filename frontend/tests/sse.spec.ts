import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  createSseClient,
  parseEventSeq,
  parseSseFrame,
  type SseClientHandle,
  type SseCloseInfo,
  type SseEvent,
} from '../src/api/sse'
import { HarnessApiError } from '../src/api/http'

type GlobalWithEnv = typeof globalThis & { __HARNESS_ENV__?: Record<string, unknown> }

const LF = String.fromCharCode(10)
const CR = String.fromCharCode(13)
const CRLF = CR + LF
const encoder = new TextEncoder()

function frame(id: string, event: string | undefined, data: string): string {
  const lines = [`id: ${id}`]
  if (event) {
    lines.push(`event: ${event}`)
  }
  for (const line of data.split(LF)) {
    lines.push(`data: ${line}`)
  }
  return lines.join(LF) + LF + LF
}

function streamResponse(
  chunks: Array<string | Uint8Array>,
  options: { keepOpen?: boolean; onCancel?: () => void } = {},
): Response {
  const stream = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) {
        controller.enqueue(typeof chunk === 'string' ? encoder.encode(chunk) : chunk)
      }
      if (!options.keepOpen) {
        controller.close()
      }
    },
    cancel() {
      options.onCancel?.()
    },
  })
  return new Response(stream, {
    status: 200,
    headers: { 'Content-Type': 'text/event-stream' },
  })
}

describe('SSE 客户端', () => {
  const fetchMock = vi.fn()

  beforeEach(() => {
    localStorage.clear()
    ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {}
    fetchMock.mockReset()
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
    localStorage.clear()
  })

  it('按帧解析多帧、多行 data、注释行，并处理跨 chunk 与多字节字符', async () => {
    const text = [
      ': keepalive comment',
      '',
      'id: exec-1:1',
      'event: message',
      'data: {"type":"step","text":"中文内容"}',
      '',
      'id: exec-1:2',
      'event: custom',
      'data: first line',
      'data: second line',
      '',
      '',
    ].join(CRLF)
    const bytes = encoder.encode(text)
    const chunks: Uint8Array[] = []
    for (let i = 0; i < bytes.length; i += 7) {
      chunks.push(bytes.slice(i, i + 7))
    }
    fetchMock.mockResolvedValue(streamResponse(chunks))

    const events: SseEvent[] = []
    const errors: HarnessApiError[] = []
    let opened = false
    let closeInfo: SseCloseInfo | undefined
    const closed = new Promise<SseCloseInfo>((resolve) => {
      const handle = createSseClient({
        url: '/api/protocol/sse/exec-1',
        onOpen: () => {
          opened = true
        },
        onEvent: (event) => events.push(event),
        onError: (error) => errors.push(error),
        onClose: (info) => {
          closeInfo = info
          resolve(info)
        },
      })
      expect(handle.closed()).toBe(false)
    })

    const info = await closed
    expect(opened).toBe(true)
    expect(errors).toEqual([])
    expect(events).toHaveLength(2)
    expect(events[0]).toMatchObject({
      id: 'exec-1:1',
      event: 'message',
      seq: 1,
      terminal: false,
      payload: { type: 'step', text: '中文内容' },
    })
    expect(events[0].data).toBe('{"type":"step","text":"中文内容"}')
    expect(events[1]).toMatchObject({
      id: 'exec-1:2',
      event: 'custom',
      seq: 2,
      terminal: false,
    })
    expect(events[1].data).toBe(['first line', 'second line'].join(LF))
    expect(events[1].payload).toBeUndefined()
    expect(closeInfo?.reason).toBe('eof')
    expect(info.lastEventId).toBe('exec-1:2')
    expect(info.maxSeenSeq).toBe(2)
  })

  it('断点续传携带 Last-Event-ID 与上下文请求头，未提供 lastEventId 时不发送该头', async () => {
    ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {
      tenantId: 'tenant-sse',
      userId: 'user-sse',
      role: 'platform_auditor',
      serviceToken: 'svc-token',
    }
    fetchMock.mockImplementation(() => Promise.resolve(streamResponse([])))

    await new Promise<SseCloseInfo>((resolve) => {
      createSseClient({
        url: '/api/protocol/sse/exec-9',
        lastEventId: 'exec-9:5',
        headers: { 'X-Custom': 'yes' },
        onClose: resolve,
      })
    })
    const [calledUrl, init] = fetchMock.mock.calls[0] as [string, RequestInit]
    expect(calledUrl).toBe('http://localhost:8080/api/protocol/sse/exec-9')
    expect(init.method).toBe('GET')
    const headers = init.headers as Record<string, string>
    expect(headers.Accept).toBe('text/event-stream')
    expect(headers['Last-Event-ID']).toBe('exec-9:5')
    expect(headers['X-Tenant-Id']).toBe('tenant-sse')
    expect(headers['X-User-Id']).toBe('user-sse')
    expect(headers['X-Role']).toBe('PLATFORM_AUDITOR')
    expect(headers['X-Service-Token']).toBe('svc-token')
    expect(headers['X-Custom']).toBe('yes')
    expect(headers['X-Trace-Id']).toMatch(/^[0-9a-f]{16}$/)

    await new Promise<SseCloseInfo>((resolve) => {
      createSseClient({
        url: '/api/protocol/agui/runs/exec-10/events/stream',
        onClose: resolve,
      })
    })
    const [, secondInit] = fetchMock.mock.calls[1] as [string, RequestInit]
    const secondHeaders = secondInit.headers as Record<string, string>
    expect(secondHeaders['Last-Event-ID']).toBeUndefined()
    expect(secondHeaders.Accept).toBe('text/event-stream')
  })

  it('按 seq 去重：起始 lastEventId 与重复序号均不重复回调', async () => {
    const body =
      frame('exec-1:1', 'message', '{"seq":1}') +
      frame('exec-1:2', 'message', '{"seq":2}') +
      frame('exec-1:2', 'message', '{"seq":2}') +
      frame('exec-1:3', 'message', '{"seq":3}')
    fetchMock.mockResolvedValue(streamResponse([body]))

    const events: SseEvent[] = []
    let handle: SseClientHandle | undefined
    const info = await new Promise<SseCloseInfo>((resolve) => {
      handle = createSseClient({
        url: '/api/protocol/sse/exec-1',
        lastEventId: 'exec-1:1',
        onEvent: (event) => events.push(event),
        onClose: (closeInfo) => resolve(closeInfo),
      })
    })
    expect(events.map((event) => event.seq)).toEqual([2, 3])
    expect(info.reason).toBe('eof')
    expect(info.maxSeenSeq).toBe(3)
    expect(info.lastEventId).toBe('exec-1:3')
    expect(handle?.maxSeenSeq()).toBe(3)
    expect(handle?.lastEventId()).toBe('exec-1:3')
  })

  it('收到终态事件后自动结束并取消流读取，后续事件不再回调', async () => {
    let cancelled = false
    let closeCount = 0
    const body =
      frame('exec-2:1', 'message', '{"step":1}') +
      frame('exec-2:2', 'run.finished', '{"status":"COMPLETED"}') +
      frame('exec-2:3', 'message', '{"step":3}')
    fetchMock.mockResolvedValue(
      streamResponse([body], {
        keepOpen: true,
        onCancel: () => {
          cancelled = true
        },
      }),
    )

    const events: SseEvent[] = []
    const errors: HarnessApiError[] = []
    let handle: SseClientHandle | undefined
    const info = await new Promise<SseCloseInfo>((resolve) => {
      handle = createSseClient({
        url: '/api/protocol/sse/exec-2',
        onEvent: (event) => events.push(event),
        onError: (error) => errors.push(error),
        onClose: (closeInfo) => {
          closeCount += 1
          resolve(closeInfo)
        },
      })
    })
    await new Promise((resolve) => setTimeout(resolve, 0))

    expect(info.reason).toBe('terminal')
    expect(info.lastEventId).toBe('exec-2:2')
    expect(info.maxSeenSeq).toBe(2)
    expect(events).toHaveLength(2)
    expect(events[1].event).toBe('run.finished')
    expect(events[1].terminal).toBe(true)
    expect(events[1].payload).toEqual({ status: 'COMPLETED' })
    expect(errors).toEqual([])
    expect(cancelled).toBe(true)
    expect(closeCount).toBe(1)
    expect(handle?.closed()).toBe(true)
  })

  it('close() 可主动中断读取并触发 closed 收尾，不产生错误回调', async () => {
    let cancelled = false
    let resolveFirst: ((event: SseEvent) => void) | undefined
    const firstEvent = new Promise<SseEvent>((resolve) => {
      resolveFirst = resolve
    })
    fetchMock.mockResolvedValue(
      streamResponse([frame('exec-3:1', 'message', '{"step":1}')], {
        keepOpen: true,
        onCancel: () => {
          cancelled = true
        },
      }),
    )
    const events: SseEvent[] = []
    const errors: HarnessApiError[] = []
    const closed = new Promise<SseCloseInfo>((resolve) => {
      const handle = createSseClient({
        url: '/api/protocol/sse/exec-3',
        onEvent: (event) => {
          events.push(event)
          resolveFirst?.(event)
        },
        onError: (error) => errors.push(error),
        onClose: resolve,
      })
      void firstEvent.then(() => handle.close())
    })

    const info = await closed
    await new Promise((resolve) => setTimeout(resolve, 0))
    expect(info.reason).toBe('closed')
    expect(events).toHaveLength(1)
    expect(errors).toEqual([])
    expect(cancelled).toBe(true)
  })

  it('非 2xx 响应解析统一错误体，网络失败包装为 SSE_CONNECTION_ERROR', async () => {
    fetchMock.mockResolvedValueOnce(
      new Response(
        JSON.stringify({
          error: { code: 40400, errorCode: 'NOT_FOUND', message: '执行记录不存在' },
          traceId: 'trace-sse-404',
        }),
        { status: 404, headers: { 'Content-Type': 'application/json' } },
      ),
    )
    const errors: HarnessApiError[] = []
    const info = await new Promise<SseCloseInfo>((resolve) => {
      createSseClient({
        url: '/api/protocol/sse/missing',
        onError: (error) => errors.push(error),
        onClose: (closeInfo) => resolve(closeInfo),
      })
    })
    expect(info.reason).toBe('error')
    expect(info.error).toBeInstanceOf(HarnessApiError)
    expect(info.error?.status).toBe(404)
    expect(info.error?.errorCode).toBe('NOT_FOUND')
    expect(info.error?.traceId).toBe('trace-sse-404')
    expect(errors).toHaveLength(1)
    expect(errors[0].message).toBe('执行记录不存在')

    fetchMock.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    const networkErrors: HarnessApiError[] = []
    const networkInfo = await new Promise<SseCloseInfo>((resolve) => {
      createSseClient({
        url: '/api/protocol/sse/exec-4',
        onError: (error) => networkErrors.push(error),
        onClose: (closeInfo) => resolve(closeInfo),
      })
    })
    expect(networkInfo.reason).toBe('error')
    expect(networkInfo.error?.errorCode).toBe('SSE_CONNECTION_ERROR')
    expect(networkErrors).toHaveLength(1)
    expect(networkErrors[0].errorCode).toBe('SSE_CONNECTION_ERROR')
  })

  it('单帧解析支持 CRLF、注释忽略与非法 id 序号', () => {
    const crlfFrame = [': comment', 'id: e:7', 'event: run.step', 'data: {"a":1}', ''].join(CRLF)
    expect(parseSseFrame(crlfFrame)).toMatchObject({
      id: 'e:7',
      event: 'run.step',
      seq: 7,
      terminal: false,
      payload: { a: 1 },
    })
    expect(parseSseFrame(': comment only')).toBeUndefined()
    expect(parseSseFrame('id: e:8')).toBeUndefined()
    expect(parseEventSeq('exec-1:12')).toBe(12)
    expect(parseEventSeq('12')).toBe(12)
    expect(parseEventSeq('abc')).toBeUndefined()
    expect(parseEventSeq(undefined)).toBeUndefined()
  })
})
