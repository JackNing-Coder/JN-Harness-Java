/**
 * 域 store 内部辅助：按资源维护 loading / error / 最近请求序号，
 * 统一执行请求并在成功后应用结果、丢弃过期响应，保证"后发请求优先"。
 */
import { computed, ref } from 'vue'
import type { ComputedRef, Ref } from 'vue'
import { normalizeApiError, type HarnessApiError } from '../api/http'

export interface RequestState {
  loading: Ref<boolean>
  error: Ref<HarnessApiError | null>
  lastSeq: Ref<number>
  begin: () => number
  isLatest: (seq: number) => boolean
  succeed: (seq: number) => boolean
  fail: (seq: number, caught: unknown) => HarnessApiError | null
  reset: () => void
}

export function createRequestState(): RequestState {
  const loading = ref(false)
  const error = ref<HarnessApiError | null>(null) as Ref<HarnessApiError | null>
  const lastSeq = ref(0)

  const begin = (): number => {
    const seq = lastSeq.value + 1
    lastSeq.value = seq
    loading.value = true
    error.value = null
    return seq
  }

  const isLatest = (seq: number): boolean => seq === lastSeq.value

  const succeed = (seq: number): boolean => {
    if (!isLatest(seq)) {
      return false
    }
    loading.value = false
    error.value = null
    return true
  }

  const fail = (seq: number, caught: unknown): HarnessApiError | null => {
    if (!isLatest(seq)) {
      return null
    }
    const normalized = normalizeApiError(caught)
    error.value = normalized
    loading.value = false
    return normalized
  }

  const reset = (): void => {
    lastSeq.value += 1
    loading.value = false
    error.value = null
  }

  return { loading, error, lastSeq, begin, isLatest, succeed, fail, reset }
}

/**
 * 在 RequestState 保护下执行请求：过期响应/错误被丢弃，成功时先应用 onSuccess 再结束 loading。
 * 请求失败不抛出，错误写入 state.error 并返回 undefined。
 */
export async function runTracked<T>(
  state: RequestState,
  task: () => Promise<T>,
  onSuccess?: (data: T) => void,
): Promise<T | undefined> {
  const seq = state.begin()
  try {
    const data = await task()
    if (!state.isLatest(seq)) {
      return undefined
    }
    onSuccess?.(data)
    state.succeed(seq)
    return data
  } catch (caught) {
    state.fail(seq, caught)
    return undefined
  }
}

export interface CombinedRequestState {
  loading: ComputedRef<boolean>
  error: ComputedRef<HarnessApiError | null>
  lastSeq: ComputedRef<number>
}

/** 汇总多个资源状态：任一加载中即 loading，取首个错误，lastSeq 取最大值。 */
export function combineRequestStates(states: RequestState[]): CombinedRequestState {
  const loading = computed(() => states.some((state) => state.loading.value))
  const error = computed<HarnessApiError | null>(() => {
    for (const state of states) {
      if (state.error.value) {
        return state.error.value
      }
    }
    return null
  })
  const lastSeq = computed(() => states.reduce((max, state) => Math.max(max, state.lastSeq.value), 0))
  return { loading, error, lastSeq }
}

/** 按 key 更新列表：已存在则原位替换，不存在则插入到头部。 */
export function upsertByKey<T>(list: T[], item: T, key: (entry: T) => string): T[] {
  const targetKey = key(item)
  const index = list.findIndex((entry) => key(entry) === targetKey)
  if (index < 0) {
    return [item, ...list]
  }
  const next = list.slice()
  next[index] = item
  return next
}
