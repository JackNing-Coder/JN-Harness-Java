/**
 * 异步资源组合式函数：统一管理 loading / empty / error / retry 状态，
 * 通过 AbortController 取消旧请求，并以请求序号保证"后发请求优先"
 * （seq !== latestSeq 的过期响应或错误一律丢弃）。
 */
import { computed, getCurrentScope, onScopeDispose, ref, shallowRef, watch } from 'vue'
import type { ComputedRef, Ref, ShallowRef, WatchSource } from 'vue'
import { normalizeApiError, type HarnessApiError } from '../api/http'

export type AsyncResourceStatus = 'idle' | 'loading' | 'success' | 'empty' | 'error'

export interface AsyncResourceContext {
  /** 本次请求对应的 AbortSignal，新请求发起或 cancel 时会被中止。 */
  signal: AbortSignal
  /** 递增的请求序号，用于识别过期响应。 */
  seq: number
}

export type AsyncResourceFetcher<T> = (context: AsyncResourceContext) => Promise<T>

export interface UseAsyncResourceOptions<T> {
  /** 创建后是否立即加载，默认 false；与 watch 同时使用时控制是否立即触发。 */
  immediate?: boolean
  /** 初始数据（reset 时恢复），默认 undefined。 */
  initialData?: T
  /** 自定义空数据判定；默认将 undefined/null、空数组、空字符串及 items 为空的对象视为空。 */
  isEmpty?: (data: T) => boolean
  /** 观察源变化时自动重新加载（后发请求优先）。 */
  watch?: WatchSource | WatchSource[]
  onSuccess?: (data: T) => void
  onError?: (error: HarnessApiError) => void
}

export interface AsyncResource<T> {
  data: ShallowRef<T | undefined>
  status: Ref<AsyncResourceStatus>
  loading: ComputedRef<boolean>
  isEmpty: ComputedRef<boolean>
  error: ShallowRef<HarnessApiError | null>
  errorMessage: ComputedRef<string>
  lastUpdatedAt: Ref<number | null>
  /** 最近一次发起（或取消/重置时递增）的请求序号。 */
  requestSeq: Ref<number>
  load: () => Promise<T | undefined>
  reload: () => Promise<T | undefined>
  retry: () => Promise<T | undefined>
  cancel: () => void
  reset: () => void
}

function defaultIsEmpty(data: unknown): boolean {
  if (data === undefined || data === null) {
    return true
  }
  if (Array.isArray(data)) {
    return data.length === 0
  }
  if (typeof data === 'string') {
    return data.trim() === ''
  }
  if (typeof data === 'object') {
    const record = data as Record<string, unknown>
    if (Array.isArray(record.items)) {
      return record.items.length === 0
    }
  }
  return false
}

export function useAsyncResource<T>(
  fetcher: AsyncResourceFetcher<T>,
  options: UseAsyncResourceOptions<T> = {},
): AsyncResource<T> {
  const isEmptyFn = options.isEmpty ?? defaultIsEmpty
  const data = shallowRef<T | undefined>(options.initialData) as ShallowRef<T | undefined>
  const status = ref<AsyncResourceStatus>('idle')
  const error = shallowRef<HarnessApiError | null>(null)
  const lastUpdatedAt = ref<number | null>(null)
  const requestSeq = ref(0)

  let latestSeq = 0
  let controller: AbortController | null = null
  let disposed = false

  const isEmpty = computed<boolean>(() => {
    if (data.value === undefined) {
      return true
    }
    return isEmptyFn(data.value)
  })

  const loading = computed(() => status.value === 'loading')
  const errorMessage = computed(() => (error.value ? error.value.toDisplayText() : ''))

  function syncSeq(seq: number): void {
    latestSeq = seq
    requestSeq.value = seq
  }

  function restoreStatusAfterCancel(): void {
    if (status.value !== 'loading') {
      return
    }
    if (data.value === undefined) {
      status.value = 'idle'
      return
    }
    status.value = isEmptyFn(data.value) ? 'empty' : 'success'
  }

  const load = async (): Promise<T | undefined> => {
    const seq = latestSeq + 1
    syncSeq(seq)
    if (controller) {
      controller.abort()
    }
    const currentController = new AbortController()
    controller = currentController
    error.value = null
    status.value = 'loading'
    try {
      const result = await fetcher({ signal: currentController.signal, seq })
      if (seq !== latestSeq || disposed) {
        return undefined
      }
      data.value = result
      lastUpdatedAt.value = Date.now()
      status.value = result === undefined || isEmptyFn(result) ? 'empty' : 'success'
      options.onSuccess?.(result)
      return result
    } catch (caught) {
      if (seq !== latestSeq || disposed) {
        return undefined
      }
      const apiError = normalizeApiError(caught)
      error.value = apiError
      status.value = 'error'
      options.onError?.(apiError)
      return undefined
    } finally {
      if (controller === currentController) {
        controller = null
      }
    }
  }

  const cancel = (): void => {
    syncSeq(latestSeq + 1)
    if (controller) {
      controller.abort()
      controller = null
    }
    restoreStatusAfterCancel()
  }

  const reset = (): void => {
    syncSeq(latestSeq + 1)
    if (controller) {
      controller.abort()
      controller = null
    }
    data.value = options.initialData
    error.value = null
    status.value = 'idle'
    lastUpdatedAt.value = null
  }

  if (options.watch !== undefined) {
    watch(options.watch, () => void load(), { immediate: options.immediate === true })
  } else if (options.immediate === true) {
    void load()
  }

  if (getCurrentScope()) {
    onScopeDispose(() => {
      disposed = true
      cancel()
    })
  }

  return {
    data,
    status,
    loading,
    isEmpty,
    error,
    errorMessage,
    lastUpdatedAt,
    requestSeq,
    load,
    reload: load,
    retry: load,
    cancel,
    reset,
  }
}
