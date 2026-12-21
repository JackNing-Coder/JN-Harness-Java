/// <reference types="vite/client" />

/** 构建期由 vite.config.ts 注入的合并环境变量。 */
interface HarnessInjectedEnv {
  readonly apiBaseUrl: string
  readonly tenantId: string
  readonly userId: string
  readonly role: string
  readonly serviceToken: string
  readonly useProxy: boolean
  readonly proxyTarget: string
}

declare const __HARNESS_ENV__: HarnessInjectedEnv
