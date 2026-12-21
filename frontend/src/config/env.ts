/**
 * 控制台运行配置解析：合并构建期注入的 __HARNESS_ENV__（由 vite.config.ts 按
 * VITE_HARNESS_* > HARNESS_* > 内置默认值 合并）、默认值与运行时 localStorage 覆盖。
 * 服务令牌仅来自构建期注入，不写入 localStorage，也不在界面上回显明文。
 */

/** 解析后的前端运行配置。 */
export interface HarnessEnv {
  readonly apiBaseUrl: string
  readonly tenantId: string
  readonly userId: string
  readonly role: string
  readonly serviceToken: string
  readonly useProxy: boolean
  readonly proxyTarget: string
}

/** 可在运行时通过 localStorage 覆盖的字段。 */
export interface HarnessRuntimeOverrides {
  apiBaseUrl?: string
  tenantId?: string
  userId?: string
  role?: string
}

/** 运行配置内置默认值（与 design.md D12 一致）。 */
export const HARNESS_ENV_DEFAULTS: HarnessEnv = Object.freeze({
  apiBaseUrl: 'http://localhost:8080',
  tenantId: 'demo-tenant',
  userId: 'demo-user',
  role: 'TENANT_USER',
  serviceToken: '',
  useProxy: false,
  proxyTarget: 'http://localhost:8080',
})

/** localStorage 中保存运行时覆盖的键名。 */
export const HARNESS_OVERRIDE_STORAGE_KEY = 'jn-harness-java.console.overrides'

const OVERRIDE_FIELDS: ReadonlyArray<keyof HarnessRuntimeOverrides> = [
  'apiBaseUrl',
  'tenantId',
  'userId',
  'role',
]

/** 读取构建期注入配置；测试可通过 globalThis.__HARNESS_ENV__ 覆盖。 */
function readInjectedEnv(): Partial<HarnessEnv> {
  const globalValue = (globalThis as Record<string, unknown>).__HARNESS_ENV__
  if (globalValue && typeof globalValue === 'object') {
    return globalValue as Partial<HarnessEnv>
  }
  const buildValue = typeof __HARNESS_ENV__ === 'undefined' ? undefined : __HARNESS_ENV__
  return buildValue && typeof buildValue === 'object' ? buildValue : {}
}

function pickText(...candidates: Array<string | undefined | null>): string {
  for (const candidate of candidates) {
    if (typeof candidate === 'string' && candidate.trim() !== '') {
      return candidate.trim()
    }
  }
  return ''
}

function normalizeBaseUrl(value: string): string {
  return value.trim().replace(/\/+$/, '')
}

function parseBoolean(value: unknown): boolean {
  if (typeof value === 'boolean') {
    return value
  }
  if (typeof value === 'string') {
    return value.trim().toLowerCase() === 'true'
  }
  return false
}

function getStorage(): Storage | null {
  try {
    if (typeof window !== 'undefined' && window.localStorage) {
      return window.localStorage
    }
  } catch {
    // 隐私模式或禁用存储时回退为无覆盖
  }
  return null
}

/** 读取 localStorage 中的运行时覆盖，非法内容或缺失时返回空对象。 */
export function loadRuntimeOverrides(): HarnessRuntimeOverrides {
  const storage = getStorage()
  if (!storage) {
    return {}
  }
  try {
    const raw = storage.getItem(HARNESS_OVERRIDE_STORAGE_KEY)
    if (!raw) {
      return {}
    }
    const parsed: unknown = JSON.parse(raw)
    if (!parsed || typeof parsed !== 'object') {
      return {}
    }
    const overrides: HarnessRuntimeOverrides = {}
    for (const field of OVERRIDE_FIELDS) {
      const value = (parsed as Record<string, unknown>)[field]
      if (typeof value === 'string' && value.trim() !== '') {
        overrides[field] = value.trim()
      }
    }
    return overrides
  } catch {
    return {}
  }
}

/** 保存运行时覆盖（仅可覆盖字段），返回实际持久化后的完整覆盖对象。 */
export function saveRuntimeOverrides(partial: HarnessRuntimeOverrides): HarnessRuntimeOverrides {
  const merged = mergeOverrides(loadRuntimeOverrides(), partial)
  const storage = getStorage()
  if (storage) {
    const payload: Record<string, string> = {}
    for (const field of OVERRIDE_FIELDS) {
      const value = merged[field]
      if (value) {
        payload[field] = value
      }
    }
    try {
      if (Object.keys(payload).length === 0) {
        storage.removeItem(HARNESS_OVERRIDE_STORAGE_KEY)
      } else {
        storage.setItem(HARNESS_OVERRIDE_STORAGE_KEY, JSON.stringify(payload))
      }
    } catch {
      // 存储失败不影响内存中的解析结果
    }
  }
  return merged
}

/** 清除运行时覆盖。 */
export function clearRuntimeOverrides(): void {
  const storage = getStorage()
  if (!storage) {
    return
  }
  try {
    storage.removeItem(HARNESS_OVERRIDE_STORAGE_KEY)
  } catch {
    // 忽略存储异常
  }
}

/** 合并两组覆盖，后一组非空字段优先。 */
export function mergeOverrides(
  base: HarnessRuntimeOverrides,
  patch: HarnessRuntimeOverrides,
): HarnessRuntimeOverrides {
  const merged: HarnessRuntimeOverrides = { ...base }
  for (const field of OVERRIDE_FIELDS) {
    const value = patch[field]
    if (typeof value === 'string' && value.trim() !== '') {
      merged[field] = value.trim()
    }
  }
  return merged
}

/**
 * 解析当前生效的运行配置。
 * 优先级：显式 overrides > localStorage 覆盖 > 构建期注入 > 内置默认值。
 * useProxy=true 时 apiBaseUrl 置空以走同源代理，proxyTarget 缺省回退到 apiBaseUrl。
 */
export function resolveHarnessEnv(overrides?: HarnessRuntimeOverrides): HarnessEnv {
  const injected = readInjectedEnv()
  const runtime = overrides === undefined ? loadRuntimeOverrides() : overrides
  const rawBaseUrl = normalizeBaseUrl(
    pickText(runtime.apiBaseUrl, injected.apiBaseUrl, HARNESS_ENV_DEFAULTS.apiBaseUrl),
  )
  const useProxy = parseBoolean(injected.useProxy)
  const proxyTarget = normalizeBaseUrl(
    pickText(injected.proxyTarget, rawBaseUrl, HARNESS_ENV_DEFAULTS.proxyTarget),
  )
  return {
    apiBaseUrl: useProxy ? '' : rawBaseUrl,
    tenantId: pickText(runtime.tenantId, injected.tenantId, HARNESS_ENV_DEFAULTS.tenantId),
    userId: pickText(runtime.userId, injected.userId, HARNESS_ENV_DEFAULTS.userId),
    role: pickText(runtime.role, injected.role, HARNESS_ENV_DEFAULTS.role).toUpperCase(),
    serviceToken: pickText(injected.serviceToken, HARNESS_ENV_DEFAULTS.serviceToken),
    useProxy,
    proxyTarget,
  }
}

/** 便捷入口：每次调用按当前 localStorage 覆盖解析配置。 */
export function getHarnessEnv(): HarnessEnv {
  return resolveHarnessEnv()
}
