import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'

/**
 * Vite 构建与开发配置：读取全部环境变量（不受 VITE_ 前缀限制），
 * 将合并后的运行配置注入 __HARNESS_ENV__，供 src/config/env.ts 消费。
 */
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '')
  const apiBaseUrl = env.VITE_HARNESS_API_BASE_URL || env.HARNESS_API_BASE_URL || 'http://localhost:8080'
  const useProxy = String(env.VITE_HARNESS_USE_PROXY || 'false').trim().toLowerCase() === 'true'
  const proxyTarget = env.VITE_HARNESS_PROXY_TARGET || apiBaseUrl
  const injectedEnv = {
    apiBaseUrl,
    tenantId: env.VITE_HARNESS_TENANT_ID || env.HARNESS_TENANT_ID || 'demo-tenant',
    userId: env.VITE_HARNESS_USER_ID || env.HARNESS_USER_ID || 'demo-user',
    role: env.VITE_HARNESS_ROLE || env.HARNESS_ROLE || 'TENANT_USER',
    serviceToken: env.HARNESS_SERVICE_TOKEN || env.VITE_HARNESS_SERVICE_TOKEN || '',
    useProxy,
    proxyTarget,
  }
  return {
    plugins: [vue()],
    define: {
      __HARNESS_ENV__: JSON.stringify(injectedEnv),
    },
    server: {
      port: 5173,
      strictPort: false,
      proxy: useProxy
        ? {
            '/api': {
              target: proxyTarget,
              changeOrigin: true,
            },
          }
        : undefined,
    },
    preview: {
      port: 5173,
    },
    test: {
      environment: 'jsdom',
      include: ['tests/**/*.spec.ts'],
    },
  }
})
