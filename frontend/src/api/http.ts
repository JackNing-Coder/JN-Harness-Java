/**
 * 控制台统一 HTTP 客户端：合并 base URL 与路径、自动附加上下文请求头、
 * 支持超时与 AbortSignal 组合取消，并把非 2xx 响应解析为统一 HarnessApiError。
 */
import { getHarnessEnv } from '../config/env'
import type { HarnessErrorBody, JsonObject } from './types'

/** 默认请求超时时间（毫秒）。 */
export const DEFAULT_TIMEOUT_MS = 15000

export const HEADER_TENANT_ID = 'X-Tenant-Id'
export const HEADER_USER_ID = 'X-User-Id'
export const HEADER_ROLE = 'X-Role'
export const HEADER_TRACE_ID = 'X-Trace-Id'
export const HEADER_SERVICE_TOKEN = 'X-Service-Token'

export type QueryPrimitive = string | number | boolean
export type QueryValue = QueryPrimitive | null | undefined | QueryPrimitive[]
export type QueryParams = Record<string, QueryValue>

/** 单次请求可覆盖的上下文（未提供时取当前运行配置）。 */
export interface RequestContext {
  tenantId?: string
  userId?: string
  role?: string
  traceId?: string
  /** 显式传入时覆盖运行配置的 serviceToken；传空字符串可关闭令牌头。 */
  serviceToken?: string
}

/** 解析后的请求上下文。 */
export interface ResolvedRequestContext {
  tenantId: string
  userId: string
  role: string
  traceId: string
  serviceToken: string
}

/** 统一 API 错误：非 2xx 响应、网络异常、超时与主动取消均以此类型抛出。 */
export interface HarnessApiErrorInit {
  status: number
  code: number
  errorCode: string
  message: string
  details?: JsonObject
  traceId?: string
}

export class HarnessApiError extends Error {
  readonly status: number
  readonly code: number
  readonly errorCode: string
  readonly details?: JsonObject
  readonly traceId: string

  constructor(init: HarnessApiErrorInit) {
    super(init.message)
    this.name = 'HarnessApiError'
    this.status = init.status
    this.code = init.code
    this.errorCode = init.errorCode
    this.details = init.details
    this.traceId = init.traceId ?? ''
  }

  /** 供界面统一展示 errorCode / message / traceId。 */
  toDisplayText(): string {
    const head = [this.errorCode, this.message].filter((part) => part && part.trim() !== '').join(': ')
    return this.traceId ? `${head}（traceId: ${this.traceId}）` : head
  }
}

export function isHarnessApiError(value: unknown): value is HarnessApiError {
  if (value instanceof HarnessApiError) {
    return true
  }
  return (
    typeof value === 'object' &&
    value !== null &&
    (value as { name?: unknown }).name === 'HarnessApiError' &&
    typeof (value as { errorCode?: unknown }).errorCode === 'string' &&
    typeof (value as { status?: unknown }).status === 'number'
  )
}

/** 将任意异常规整为可展示的 HarnessApiError。 */
export function normalizeApiError(error: unknown, fallbackTraceId = ''): HarnessApiError {
  if (isHarnessApiError(error)) {
    return error
  }
  if (error instanceof Error) {
    return new HarnessApiError({
      status: 0,
      code: 0,
      errorCode: 'UNKNOWN_ERROR',
      message: error.message || '请求失败',
      traceId: fallbackTraceId,
    })
  }
  return new HarnessApiError({
    status: 0,
    code: 0,
    errorCode: 'UNKNOWN_ERROR',
    message: typeof error === 'string' && error.trim() !== '' ? error : '请求失败',
    traceId: fallbackTraceId,
  })
}

/** 生成短 UUID 形式的 traceId（16 位十六进制）。 */
export function generateTraceId(): string {
  const cryptoObj = (globalThis as { crypto?: Crypto }).crypto
  if (cryptoObj && typeof cryptoObj.randomUUID === 'function') {
    return cryptoObj.randomUUID().replace(/-/g, '').slice(0, 16)
  }
  let text = ''
  while (text.length < 16) {
    text += Math.floor(Math.random() * 0x100000000)
      .toString(16)
      .padStart(8, '0')
  }
  return text.slice(0, 16)
}

function firstNonBlank(...candidates: Array<string | undefined | null>): string {
  for (const candidate of candidates) {
    if (typeof candidate === 'string' && candidate.trim() !== '') {
      return candidate.trim()
    }
  }
  return ''
}

/** 解析单次请求的上下文：显式覆盖 > 运行配置 > 内置默认值，并生成缺失的 traceId。 */
export function resolveRequestContext(overrides: RequestContext = {}): ResolvedRequestContext {
  const env = getHarnessEnv()
  const serviceToken =
    overrides.serviceToken !== undefined ? overrides.serviceToken.trim() : env.serviceToken
  return {
    tenantId: firstNonBlank(overrides.tenantId, env.tenantId),
    userId: firstNonBlank(overrides.userId, env.userId),
    role: firstNonBlank(overrides.role, env.role).toUpperCase(),
    traceId: firstNonBlank(overrides.traceId, generateTraceId()),
    serviceToken,
  }
}

function removeHeaderCaseInsensitive(headers: Record<string, string>, name: string): void {
  const lower = name.toLowerCase()
  for (const key of Object.keys(headers)) {
    if (key.toLowerCase() === lower) {
      delete headers[key]
    }
  }
}

function hasHeaderCaseInsensitive(headers: Record<string, string>, name: string): boolean {
  const lower = name.toLowerCase()
  return Object.keys(headers).some((key) => key.toLowerCase() === lower)
}

/** 构造请求头：自动附加 X-Tenant-Id/X-User-Id/X-Role/X-Trace-Id 与可选 X-Service-Token。 */
export function buildRequestHeaders(
  context: ResolvedRequestContext,
  extraHeaders?: Record<string, string | undefined | null>,
): Record<string, string> {
  const headers: Record<string, string> = {
    [HEADER_TENANT_ID]: context.tenantId,
    [HEADER_USER_ID]: context.userId,
    [HEADER_ROLE]: context.role,
    [HEADER_TRACE_ID]: context.traceId,
  }
  if (context.serviceToken) {
    headers[HEADER_SERVICE_TOKEN] = context.serviceToken
  }
  if (extraHeaders) {
    for (const [key, value] of Object.entries(extraHeaders)) {
      if (value === undefined || value === null) {
        continue
      }
      removeHeaderCaseInsensitive(headers, key)
      headers[key] = value
    }
  }
  return headers
}

function buildQueryString(query?: QueryParams): string {
  if (!query) {
    return ''
  }
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(query)) {
    if (value === undefined || value === null) {
      continue
    }
    if (Array.isArray(value)) {
      for (const item of value) {
        if (item === undefined || item === null || item === '') {
          continue
        }
        params.append(key, String(item))
      }
    } else if (value !== '') {
      params.append(key, String(value))
    }
  }
  return params.toString()
}

/** 拼接 base URL、路径与查询参数；path 为绝对地址时直接使用。 */
export function buildRequestUrl(path: string, query?: QueryParams, baseUrl?: string): string {
  const rawPath = (path ?? '').trim()
  let url: string
  if (/^https?:\/\//i.test(rawPath)) {
    url = rawPath
  } else {
    const resolvedBase =
      baseUrl === undefined ? getHarnessEnv().apiBaseUrl : baseUrl.trim().replace(/\/+$/, '')
    const normalizedPath = rawPath.startsWith('/') ? rawPath : `/${rawPath}`
    url = resolvedBase ? `${resolvedBase}${normalizedPath}` : normalizedPath
  }
  const queryString = buildQueryString(query)
  if (!queryString) {
    return url
  }
  return url.includes('?') ? `${url}&${queryString}` : `${url}?${queryString}`
}

export interface RequestOptions {
  method?: string
  query?: QueryParams
  body?: unknown
  headers?: Record<string, string | undefined | null>
  signal?: AbortSignal
  /** 超时毫秒数；默认 DEFAULT_TIMEOUT_MS，<=0 表示不设超时。 */
  timeoutMs?: number
  context?: RequestContext
  /** 覆盖当前运行配置的 base URL。 */
  baseUrl?: string
}

/** 业务 API 封装透传的调用控制项（取消、超时、上下文与额外请求头）。 */
export type ApiCallOptions = Pick<RequestOptions, 'signal' | 'timeoutMs' | 'context' | 'headers'>

function isRawBody(value: unknown): value is BodyInit {
  if (typeof value === 'string') {
    return true
  }
  if (typeof FormData !== 'undefined' && value instanceof FormData) {
    return true
  }
  if (typeof URLSearchParams !== 'undefined' && value instanceof URLSearchParams) {
    return true
  }
  if (typeof Blob !== 'undefined' && value instanceof Blob) {
    return true
  }
  if (typeof ArrayBuffer !== 'undefined' && (value instanceof ArrayBuffer || ArrayBuffer.isView(value))) {
    return true
  }
  if (typeof ReadableStream !== 'undefined' && value instanceof ReadableStream) {
    return true
  }
  return false
}

function readResponseHeader(response: Response, name: string): string | undefined {
  const headers = response.headers as Headers | undefined
  if (headers && typeof headers.get === 'function') {
    const value = headers.get(name)
    return value === null ? undefined : value
  }
  return undefined
}

function isJsonContentType(contentType: string | undefined): boolean {
  return typeof contentType === 'string' && contentType.toLowerCase().includes('json')
}

async function parseSuccessResponse<T>(response: Response): Promise<T> {
  if (response.status === 204 || response.status === 205) {
    return undefined as T
  }
  const text = await response.text()
  if (!text) {
    return undefined as T
  }
  const contentType = readResponseHeader(response, 'Content-Type')
  if (isJsonContentType(contentType)) {
    return JSON.parse(text) as T
  }
  try {
    return JSON.parse(text) as T
  } catch {
    return text as unknown as T
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function toErrorCode(errorValue: unknown, status: number): number {
  if (typeof errorValue === 'number' && Number.isFinite(errorValue)) {
    return errorValue
  }
  if (typeof errorValue === 'string' && errorValue.trim() !== '' && !Number.isNaN(Number(errorValue))) {
    return Number(errorValue)
  }
  return status
}

export async function parseErrorResponse(response: Response, fallbackTraceId: string): Promise<HarnessApiError> {
  let text = ''
  try {
    text = await response.text()
  } catch {
    text = ''
  }
  let parsed: unknown
  if (text) {
    try {
      parsed = JSON.parse(text)
    } catch {
      parsed = undefined
    }
  }
  const body = isRecord(parsed) ? (parsed as Partial<HarnessErrorBody> & Record<string, unknown>) : undefined
  const errorRecord = body && isRecord(body.error) ? body.error : undefined
  const bodyTraceId =
    body && typeof body.traceId === 'string' && body.traceId.trim() !== '' ? body.traceId.trim() : undefined
  const headerTraceId = readResponseHeader(response, HEADER_TRACE_ID)?.trim()
  const traceId = bodyTraceId || headerTraceId || fallbackTraceId
  const errorCode =
    errorRecord && typeof errorRecord.errorCode === 'string' && errorRecord.errorCode.trim() !== ''
      ? errorRecord.errorCode
      : `HTTP_${response.status}`
  const message =
    errorRecord && typeof errorRecord.message === 'string' && errorRecord.message.trim() !== ''
      ? errorRecord.message
      : `请求失败（HTTP ${response.status}）`
  const details =
    errorRecord && isRecord(errorRecord.details) ? (errorRecord.details as JsonObject) : undefined
  return new HarnessApiError({
    status: response.status,
    code: toErrorCode(errorRecord?.code, response.status),
    errorCode,
    message,
    details,
    traceId,
  })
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
 * 发起一次控制台 API 请求。
 * 每次调用按当前运行配置（含 localStorage 覆盖）解析上下文，未显式传入 traceId 时自动生成。
 */
export async function request<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const context = resolveRequestContext(options.context)
  const url = buildRequestUrl(path, options.query, options.baseUrl)
  const method = (options.method ?? 'GET').toUpperCase()
  const headers = buildRequestHeaders(context, options.headers)

  let body: BodyInit | undefined
  if (options.body !== undefined && options.body !== null) {
    if (isRawBody(options.body)) {
      body = options.body
      if (typeof options.body === 'string' && !hasHeaderCaseInsensitive(headers, 'Content-Type')) {
        headers['Content-Type'] = 'application/json'
      }
    } else {
      body = JSON.stringify(options.body)
      if (!hasHeaderCaseInsensitive(headers, 'Content-Type')) {
        headers['Content-Type'] = 'application/json'
      }
    }
  }
  if (!hasHeaderCaseInsensitive(headers, 'Accept')) {
    headers.Accept = 'application/json'
  }

  const timeoutMs = options.timeoutMs === undefined ? DEFAULT_TIMEOUT_MS : options.timeoutMs
  const externalSignal = options.signal
  if (externalSignal?.aborted) {
    throw new HarnessApiError({
      status: 0,
      code: 0,
      errorCode: 'REQUEST_ABORTED',
      message: '请求已取消',
      traceId: context.traceId,
    })
  }

  const controller = new AbortController()
  let timedOut = false
  let abortedByCaller = false
  let timer: ReturnType<typeof setTimeout> | undefined

  const onExternalAbort = () => {
    abortedByCaller = true
    controller.abort()
  }
  if (externalSignal) {
    externalSignal.addEventListener('abort', onExternalAbort, { once: true })
  }
  if (timeoutMs > 0) {
    timer = setTimeout(() => {
      timedOut = true
      controller.abort()
    }, timeoutMs)
  }

  try {
    const response = await fetch(url, {
      method,
      headers,
      body,
      signal: controller.signal,
    })
    const headerTraceId = readResponseHeader(response, HEADER_TRACE_ID)?.trim()
    const responseTraceId = headerTraceId || context.traceId
    if (!response.ok) {
      throw await parseErrorResponse(response, responseTraceId)
    }
    return await parseSuccessResponse<T>(response)
  } catch (error) {
    if (isHarnessApiError(error)) {
      throw error
    }
    if (timedOut) {
      throw new HarnessApiError({
        status: 0,
        code: 0,
        errorCode: 'REQUEST_TIMEOUT',
        message: `请求超时（超过 ${timeoutMs}ms）`,
        details: { timeoutMs, url },
        traceId: context.traceId,
      })
    }
    if (abortedByCaller || externalSignal?.aborted || isAbortLikeError(error)) {
      throw new HarnessApiError({
        status: 0,
        code: 0,
        errorCode: 'REQUEST_ABORTED',
        message: '请求已取消',
        traceId: context.traceId,
      })
    }
    throw new HarnessApiError({
      status: 0,
      code: 0,
      errorCode: 'NETWORK_ERROR',
      message: '无法连接后端服务，请确认服务已启动或地址配置正确',
      details: { cause: describeError(error), url },
      traceId: context.traceId,
    })
  } finally {
    if (timer !== undefined) {
      clearTimeout(timer)
    }
    if (externalSignal) {
      externalSignal.removeEventListener('abort', onExternalAbort)
    }
  }
}

/** GET 便捷方法。 */
export function get<T>(path: string, options: Omit<RequestOptions, 'method' | 'body'> = {}): Promise<T> {
  return request<T>(path, { ...options, method: 'GET' })
}

/** POST 便捷方法。 */
export function post<T>(
  path: string,
  body?: unknown,
  options: Omit<RequestOptions, 'method' | 'body'> = {},
): Promise<T> {
  return request<T>(path, { ...options, method: 'POST', body })
}

/** PUT 便捷方法。 */
export function put<T>(
  path: string,
  body?: unknown,
  options: Omit<RequestOptions, 'method' | 'body'> = {},
): Promise<T> {
  return request<T>(path, { ...options, method: 'PUT', body })
}

/** DELETE 便捷方法。 */
export function del<T>(
  path: string,
  options: Omit<RequestOptions, 'method' | 'body'> = {},
): Promise<T> {
  return request<T>(path, { ...options, method: 'DELETE' })
}
