import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { clearRuntimeOverrides, getHarnessEnv, saveRuntimeOverrides } from '../src/config/env'
import {
  DEFAULT_TIMEOUT_MS,
  HarnessApiError,
  generateTraceId,
  isHarnessApiError,
  normalizeApiError,
  post,
  request,
} from '../src/api/http'

type GlobalWithEnv = typeof globalThis & { __HARNESS_ENV__?: Record<string, unknown> }

describe('env 默认值与构建期注入优先级', () => {
  beforeEach(() => {
    localStorage.clear()
    ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {}
  })

  afterEach(() => {
    delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
    localStorage.clear()
  })

  it('空注入时回退内置默认值', () => {
    const env = getHarnessEnv()
    expect(env.apiBaseUrl).toBe('http://localhost:8080')
    expect(env.tenantId).toBe('demo-tenant')
    expect(env.userId).toBe('demo-user')
    expect(env.role).toBe('TENANT_USER')
    expect(env.serviceToken).toBe('')
    expect(env.useProxy).toBe(false)
    expect(env.proxyTarget).toBe('http://localhost:8080')
  })

  it('构建期注入值优先于默认值并规范化基础地址', () => {
    ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {
      apiBaseUrl: 'http://backend.example:8080/',
      tenantId: 'tenant-injected',
      userId: 'user-injected',
      role: 'platform_auditor',
      serviceToken: 'token-injected',
      useProxy: false,
      proxyTarget: '',
    }
    const env = getHarnessEnv()
    expect(env.apiBaseUrl).toBe('http://backend.example:8080')
    expect(env.tenantId).toBe('tenant-injected')
    expect(env.userId).toBe('user-injected')
    expect(env.role).toBe('PLATFORM_AUDITOR')
    expect(env.serviceToken).toBe('token-injected')
    expect(env.useProxy).toBe(false)
    expect(env.proxyTarget).toBe('http://backend.example:8080')
  })

  it('useProxy=true 时 apiBaseUrl 置空且代理目标回退到基础地址', () => {
    ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {
      apiBaseUrl: 'http://backend.example:8080',
      useProxy: true,
      proxyTarget: '',
    }
    const env = getHarnessEnv()
    expect(env.useProxy).toBe(true)
    expect(env.apiBaseUrl).toBe('')
    expect(env.proxyTarget).toBe('http://backend.example:8080')
  })

  it('令牌为空注入时不产生令牌头配置并支持显式覆盖', () => {
    ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {
      serviceToken: 'token-from-env',
    }
    expect(getHarnessEnv().serviceToken).toBe('token-from-env')
    saveRuntimeOverrides({ tenantId: 'runtime-tenant' })
    expect(getHarnessEnv().tenantId).toBe('runtime-tenant')
    expect(getHarnessEnv().serviceToken).toBe('token-from-env')
    clearRuntimeOverrides()
    expect(getHarnessEnv().tenantId).toBe('demo-tenant')
  })
})

describe('http 请求封装', () => {
  const fetchMock = vi.fn()

  function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}): Response {
    return new Response(JSON.stringify(body), {
      status,
      headers: { 'Content-Type': 'application/json', ...headers },
    })
  }

  function lastCall(): { url: string; init: RequestInit } {
    const call = fetchMock.mock.calls.at(-1)
    expect(call).toBeDefined()
    return { url: String(call![0]), init: call![1] as RequestInit }
  }

  beforeEach(() => {
    localStorage.clear()
    ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {}
    fetchMock.mockReset()
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    vi.useRealTimers()
    delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
    localStorage.clear()
  })

  it('默认请求自动附带租户/用户/角色与自动生成的 traceId，令牌为空时不发送令牌头', async () => {
    fetchMock.mockResolvedValue(jsonResponse({ ok: true }))
    const first = await request<{ ok: boolean }>('/api/console/overview')
    expect(first).toEqual({ ok: true })
    const firstCall = lastCall()
    expect(firstCall.url).toBe('http://localhost:8080/api/console/overview')
    expect(firstCall.init.method).toBe('GET')
    expect(firstCall.init.body).toBeUndefined()
    const headers = firstCall.init.headers as Record<string, string>
    expect(headers['X-Tenant-Id']).toBe('demo-tenant')
    expect(headers['X-User-Id']).toBe('demo-user')
    expect(headers['X-Role']).toBe('TENANT_USER')
    expect(headers['X-Trace-Id']).toMatch(/^[0-9a-f]{16}$/)
    expect(headers['X-Service-Token']).toBeUndefined()
    expect(headers.Accept).toBe('application/json')

    fetchMock.mockResolvedValue(jsonResponse({ ok: true }))
    await request('/api/console/overview')
    const secondHeaders = lastCall().init.headers as Record<string, string>
    expect(secondHeaders['X-Trace-Id']).not.toBe(headers['X-Trace-Id'])
  })

  it('仅在配置服务令牌时附加 X-Service-Token，并支持上下文覆盖与查询参数拼接', async () => {
    ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = { serviceToken: 'svc-secret' }
    fetchMock.mockResolvedValue(jsonResponse({ items: [], total: 0 }))
    await request('/api/console/llm/metering', {
      query: { limit: 10, model: undefined, keyword: '', tags: ['a', 'b'], flag: false },
      context: { tenantId: 'tenant-x', userId: 'user-x', role: 'platform_auditor', traceId: 'trace-fixed-001' },
    })
    const { url, init } = lastCall()
    expect(url).toBe('http://localhost:8080/api/console/llm/metering?limit=10&tags=a&tags=b&flag=false')
    const headers = init.headers as Record<string, string>
    expect(headers['X-Service-Token']).toBe('svc-secret')
    expect(headers['X-Tenant-Id']).toBe('tenant-x')
    expect(headers['X-User-Id']).toBe('user-x')
    expect(headers['X-Role']).toBe('PLATFORM_AUDITOR')
    expect(headers['X-Trace-Id']).toBe('trace-fixed-001')

    fetchMock.mockResolvedValue(jsonResponse({ ok: true }))
    await request('/api/console/overview', { context: { serviceToken: '' } })
    expect((lastCall().init.headers as Record<string, string>)['X-Service-Token']).toBeUndefined()
  })

  it('POST 请求序列化 JSON 请求体并应用运行时覆盖后的租户头', async () => {
    saveRuntimeOverrides({ tenantId: 'runtime-tenant', userId: 'runtime-user', role: 'admin' })
    fetchMock.mockResolvedValue(jsonResponse({ accepted: true }))
    const result = await post<{ accepted: boolean }>('/api/console/demo/seed', { key: 'value', n: 2 })
    expect(result).toEqual({ accepted: true })
    const { init } = lastCall()
    expect(init.method).toBe('POST')
    expect(init.body).toBe('{"key":"value","n":2}')
    const headers = init.headers as Record<string, string>
    expect(headers['Content-Type']).toBe('application/json')
    expect(headers['X-Tenant-Id']).toBe('runtime-tenant')
    expect(headers['X-User-Id']).toBe('runtime-user')
    expect(headers['X-Role']).toBe('ADMIN')
  })

  it('404 与 400 统一错误体解析为 HarnessApiError', async () => {
    fetchMock.mockResolvedValueOnce(
      jsonResponse(
        {
          error: { code: 40400, errorCode: 'NOT_FOUND', message: '资源不存在', details: { resource: 'session' } },
          traceId: 'trace-body-404',
        },
        404,
        { 'X-Trace-Id': 'trace-header-404' },
      ),
    )
    const notFound = await request('/api/console/sessions/missing').catch((error: unknown) => error)
    expect(notFound).toBeInstanceOf(HarnessApiError)
    expect(isHarnessApiError(notFound)).toBe(true)
    const nf = notFound as HarnessApiError
    expect(nf.status).toBe(404)
    expect(nf.code).toBe(40400)
    expect(nf.errorCode).toBe('NOT_FOUND')
    expect(nf.message).toBe('资源不存在')
    expect(nf.details).toEqual({ resource: 'session' })
    expect(nf.traceId).toBe('trace-body-404')
    expect(nf.toDisplayText()).toContain('NOT_FOUND')
    expect(nf.toDisplayText()).toContain('trace-body-404')

    fetchMock.mockResolvedValueOnce(
      jsonResponse(
        { error: { code: 40001, errorCode: 'VALIDATION_ERROR', message: '缺少请求头 X-Tenant-Id' } },
        400,
        { 'X-Trace-Id': 'trace-header-400' },
      ),
    )
    const badRequest = await request('/api/console/overview').catch((error: unknown) => error)
    expect(isHarnessApiError(badRequest)).toBe(true)
    const br = badRequest as HarnessApiError
    expect(br.status).toBe(400)
    expect(br.code).toBe(40001)
    expect(br.errorCode).toBe('VALIDATION_ERROR')
    expect(br.message).toBe('缺少请求头 X-Tenant-Id')
    expect(br.traceId).toBe('trace-header-400')

    fetchMock.mockResolvedValueOnce(
      new Response('gateway error', {
        status: 502,
        headers: { 'Content-Type': 'text/plain', 'X-Trace-Id': 'trace-gateway' },
      }),
    )
    const gateway = (await request('/api/console/overview').catch((error: unknown) => error)) as HarnessApiError
    expect(gateway.status).toBe(502)
    expect(gateway.code).toBe(502)
    expect(gateway.errorCode).toBe('HTTP_502')
    expect(gateway.message).toContain('502')
    expect(gateway.traceId).toBe('trace-gateway')
  })

  it('超时默认 15s，可配置超时并抛出 REQUEST_TIMEOUT', async () => {
    expect(DEFAULT_TIMEOUT_MS).toBe(15000)
    vi.useFakeTimers()
    fetchMock.mockImplementation((_url: string, init?: RequestInit) => {
      return new Promise((_resolve, reject) => {
        const signal = init?.signal
        if (signal?.aborted) {
          reject(new DOMException('Aborted', 'AbortError'))
          return
        }
        signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')))
      })
    })
    const pending = request('/api/console/slow', { timeoutMs: 30 })
    const assertion = expect(pending).rejects.toMatchObject({
      status: 0,
      code: 0,
      errorCode: 'REQUEST_TIMEOUT',
    })
    await vi.advanceTimersByTimeAsync(40)
    await assertion
  })

  it('支持 AbortSignal 组合取消并区分主动取消与网络错误', async () => {
    const preAborted = new AbortController()
    preAborted.abort()
    await expect(request('/api/console/overview', { signal: preAborted.signal })).rejects.toMatchObject({
      errorCode: 'REQUEST_ABORTED',
      status: 0,
    })
    expect(fetchMock).not.toHaveBeenCalled()

    fetchMock.mockImplementation((_url: string, init?: RequestInit) => {
      return new Promise((_resolve, reject) => {
        init?.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')))
      })
    })
    const controller = new AbortController()
    const pending = request('/api/console/slow', { signal: controller.signal, timeoutMs: 5000 })
    const assertion = expect(pending).rejects.toMatchObject({ errorCode: 'REQUEST_ABORTED', status: 0 })
    controller.abort()
    await assertion

    fetchMock.mockRejectedValueOnce(new TypeError('Failed to fetch'))
    const networkError = await request('/api/console/overview').catch((error: unknown) => error)
    expect(networkError).toBeInstanceOf(HarnessApiError)
    const ne = networkError as HarnessApiError
    expect(ne.errorCode).toBe('NETWORK_ERROR')
    expect(ne.status).toBe(0)
    expect(ne.message).toContain('无法连接后端服务')
    expect(ne.traceId).toMatch(/^[0-9a-f]{16}$/)
    expect(normalizeApiError(new Error('boom')).errorCode).toBe('UNKNOWN_ERROR')
    expect(generateTraceId()).toMatch(/^[0-9a-f]{16}$/)
  })
})
