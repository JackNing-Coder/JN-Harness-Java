import { describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { nextTick, ref } from 'vue'
import { HarnessApiError, type HarnessApiErrorInit } from '../src/api/http'
import {
  useAsyncResource,
  type AsyncResourceContext,
  type AsyncResourceFetcher,
} from '../src/composables/useAsyncResource'

interface Deferred<T> {
  promise: Promise<T>
  resolve: (value: T) => void
  reject: (reason?: unknown) => void
}

function createDeferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

function createApiError(overrides: Partial<HarnessApiErrorInit> = {}): HarnessApiError {
  return new HarnessApiError({
    status: 500,
    code: 500,
    errorCode: 'INTERNAL_ERROR',
    message: '后端异常',
    traceId: 'trace-err',
    ...overrides,
  })
}

describe('useAsyncResource 异步资源状态机', () => {
  it('后发请求优先：旧请求被中止且过期响应丢弃', async () => {
    const first = createDeferred<string>()
    const second = createDeferred<string>()
    const signals: AbortSignal[] = []
    const fetcher = vi.fn((context: AsyncResourceContext): Promise<string> => {
      signals.push(context.signal)
      return signals.length === 1 ? first.promise : second.promise
    })
    const resource = useAsyncResource(fetcher)

    const firstLoad = resource.load()
    expect(resource.status.value).toBe('loading')
    expect(resource.loading.value).toBe(true)
    expect(resource.requestSeq.value).toBe(1)

    const secondLoad = resource.load()
    expect(signals[0].aborted).toBe(true)
    expect(signals[1].aborted).toBe(false)
    expect(resource.requestSeq.value).toBe(2)

    second.resolve('new')
    await expect(secondLoad).resolves.toBe('new')
    expect(resource.data.value).toBe('new')
    expect(resource.status.value).toBe('success')
    expect(resource.loading.value).toBe(false)

    first.resolve('old')
    await expect(firstLoad).resolves.toBeUndefined()
    expect(resource.data.value).toBe('new')
    expect(resource.status.value).toBe('success')
    expect(resource.error.value).toBeNull()
    expect(resource.requestSeq.value).toBe(2)
  })

  it('过期请求的迟到错误不会覆盖最新成功状态', async () => {
    const first = createDeferred<string>()
    const second = createDeferred<string>()
    const fetcher = vi.fn((context: AsyncResourceContext): Promise<string> => {
      return context.seq === 1 ? first.promise : second.promise
    })
    const resource = useAsyncResource(fetcher)

    const firstLoad = resource.load()
    const secondLoad = resource.load()

    second.resolve('fresh')
    await secondLoad
    expect(resource.status.value).toBe('success')
    expect(resource.data.value).toBe('fresh')

    first.reject(createApiError())
    await expect(firstLoad).resolves.toBeUndefined()
    expect(resource.status.value).toBe('success')
    expect(resource.data.value).toBe('fresh')
    expect(resource.error.value).toBeNull()
  })

  it('空结果进入 empty 状态，支持自定义 isEmpty', async () => {
    const fetcher = vi.fn(async (_context: AsyncResourceContext) => ({
      items: [] as string[],
      total: 0,
    }))
    const resource = useAsyncResource(fetcher)
    expect(resource.status.value).toBe('idle')
    expect(resource.isEmpty.value).toBe(true)

    await resource.load()
    expect(resource.status.value).toBe('empty')
    expect(resource.isEmpty.value).toBe(true)
    expect(resource.loading.value).toBe(false)

    fetcher.mockResolvedValueOnce({ items: ['a'], total: 1 })
    await resource.reload()
    expect(resource.status.value).toBe('success')
    expect(resource.isEmpty.value).toBe(false)
    expect(resource.data.value?.items).toEqual(['a'])

    const customFetcher = vi.fn(async (): Promise<{ items: string[]; total: number }> => ({
      items: ['stub'],
      total: 0,
    }))
    const custom = useAsyncResource(customFetcher, {
      isEmpty: (data) => data.total === 0,
    })
    await custom.load()
    expect(custom.status.value).toBe('empty')
    expect(custom.isEmpty.value).toBe(true)
  })

  it('错误→重试→成功状态机与回调', async () => {
    const apiError = createApiError()
    const fetcher: AsyncResourceFetcher<string> = vi.fn(async (): Promise<string> => {
      throw apiError
    })
    const onSuccess = vi.fn()
    const onError = vi.fn()
    const resource = useAsyncResource(fetcher, { onSuccess, onError })
    expect(resource.status.value).toBe('idle')

    await expect(resource.load()).resolves.toBeUndefined()
    expect(resource.status.value).toBe('error')
    expect(resource.loading.value).toBe(false)
    expect(resource.error.value).toBe(apiError)
    expect(resource.error.value?.errorCode).toBe('INTERNAL_ERROR')
    expect(resource.error.value?.status).toBe(500)
    expect(resource.error.value?.traceId).toBe('trace-err')
    expect(resource.errorMessage.value).toBe('INTERNAL_ERROR: 后端异常（traceId: trace-err）')
    expect(resource.data.value).toBeUndefined()
    expect(resource.lastUpdatedAt.value).toBeNull()
    expect(onError).toHaveBeenCalledWith(apiError)
    expect(onSuccess).not.toHaveBeenCalled()

    vi.mocked(fetcher).mockResolvedValueOnce('ok')
    const result = await resource.retry()
    expect(result).toBe('ok')
    expect(resource.status.value).toBe('success')
    expect(resource.error.value).toBeNull()
    expect(resource.errorMessage.value).toBe('')
    expect(resource.data.value).toBe('ok')
    expect(resource.lastUpdatedAt.value).not.toBeNull()
    expect(resource.requestSeq.value).toBe(2)
    expect(onSuccess).toHaveBeenCalledWith('ok')
    expect(fetcher).toHaveBeenCalledTimes(2)
  })

  it('非 HarnessApiError 异常会被规整为可展示错误', async () => {
    const fetcher = vi.fn(async (): Promise<string> => {
      throw new Error('boom')
    })
    const resource = useAsyncResource(fetcher)
    await resource.load()
    expect(resource.status.value).toBe('error')
    expect(resource.error.value?.errorCode).toBe('UNKNOWN_ERROR')
    expect(resource.error.value?.status).toBe(0)
    expect(resource.errorMessage.value).toContain('boom')
  })

  it('取消进行中的请求会中止 signal 并恢复为空闲状态', async () => {
    const deferred = createDeferred<string>()
    let capturedSignal: AbortSignal | undefined
    const fetcher = vi.fn((context: AsyncResourceContext): Promise<string> => {
      capturedSignal = context.signal
      return deferred.promise
    })
    const resource = useAsyncResource(fetcher)

    const loading = resource.load()
    expect(resource.status.value).toBe('loading')

    resource.cancel()
    expect(capturedSignal?.aborted).toBe(true)
    expect(resource.status.value).toBe('idle')
    expect(resource.loading.value).toBe(false)
    expect(resource.requestSeq.value).toBe(2)

    deferred.resolve('late')
    await expect(loading).resolves.toBeUndefined()
    expect(resource.data.value).toBeUndefined()
    expect(resource.status.value).toBe('idle')
    expect(resource.error.value).toBeNull()
  })

  it('已有数据时取消加载会保留上一次成功结果', async () => {
    const first = createDeferred<string>()
    const second = createDeferred<string>()
    const fetcher = vi.fn((context: AsyncResourceContext): Promise<string> => {
      return context.seq === 1 ? first.promise : second.promise
    })
    const resource = useAsyncResource(fetcher)

    const firstLoad = resource.load()
    first.resolve('first')
    await firstLoad
    expect(resource.status.value).toBe('success')
    expect(resource.data.value).toBe('first')

    const secondLoad = resource.load()
    expect(resource.status.value).toBe('loading')
    resource.cancel()
    expect(resource.status.value).toBe('success')
    expect(resource.data.value).toBe('first')
    expect(resource.loading.value).toBe(false)

    second.resolve('second')
    await expect(secondLoad).resolves.toBeUndefined()
    expect(resource.data.value).toBe('first')
    expect(resource.status.value).toBe('success')
  })

  it('reset 恢复初始数据并清理错误与更新时间', async () => {
    const fetcher = vi
      .fn(async (): Promise<string> => 'loaded')
      .mockRejectedValueOnce(createApiError())
    const resource = useAsyncResource(fetcher, { initialData: 'initial' })
    expect(resource.data.value).toBe('initial')

    await resource.load()
    expect(resource.status.value).toBe('error')
    expect(resource.error.value).not.toBeNull()
    expect(resource.lastUpdatedAt.value).toBeNull()

    await resource.load()
    expect(resource.status.value).toBe('success')
    expect(resource.lastUpdatedAt.value).not.toBeNull()

    resource.reset()
    expect(resource.data.value).toBe('initial')
    expect(resource.status.value).toBe('idle')
    expect(resource.error.value).toBeNull()
    expect(resource.lastUpdatedAt.value).toBeNull()
    expect(resource.loading.value).toBe(false)
  })

  it('watch 观察源变化时自动重新加载', async () => {
    const tenant = ref('tenant-a')
    let call = 0
    const fetcher = vi.fn(async (_context: AsyncResourceContext): Promise<string> => {
      call += 1
      return `${tenant.value}-${call}`
    })
    const resource = useAsyncResource(fetcher, { watch: tenant })
    expect(fetcher).not.toHaveBeenCalled()

    tenant.value = 'tenant-b'
    await nextTick()
    await flushPromises()
    expect(fetcher).toHaveBeenCalledTimes(1)
    expect(resource.data.value).toBe('tenant-b-1')
    expect(resource.status.value).toBe('success')

    tenant.value = 'tenant-c'
    await nextTick()
    await flushPromises()
    expect(fetcher).toHaveBeenCalledTimes(2)
    expect(resource.data.value).toBe('tenant-c-2')
  })

  it('immediate 为 true 时创建后立即加载', async () => {
    const fetcher = vi.fn(async (): Promise<string> => 'init')
    const resource = useAsyncResource(fetcher, { immediate: true })
    expect(resource.status.value).toBe('loading')
    await flushPromises()
    expect(resource.data.value).toBe('init')
    expect(resource.status.value).toBe('success')
  })
})
