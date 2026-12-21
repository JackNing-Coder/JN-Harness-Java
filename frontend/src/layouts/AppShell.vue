<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { RouterLink, RouterView, useRoute } from 'vue-router'
import type { HarnessRuntimeOverrides } from '../config/env'
import { CONSOLE_NAV_ITEMS } from '../router'
import { useContextStore } from '../stores/context'

const ROLE_OPTIONS = ['TENANT_USER', 'TENANT_ADMIN', 'PLATFORM_AUDITOR'] as const

const contextStore = useContextStore()
const route = useRoute()

const sidebarCollapsed = ref(false)
const settingsOpen = ref(false)
const applyingContext = ref(false)

const tenantDraft = ref(contextStore.tenantId)
const userDraft = ref(contextStore.userId)
const roleDraft = ref(contextStore.role)

const settingsDraft = reactive({
  apiBaseUrl: contextStore.apiBaseUrl,
  tenantId: contextStore.tenantId,
  userId: contextStore.userId,
  role: contextStore.role,
})

watch(
  () => [contextStore.tenantId, contextStore.userId, contextStore.role] as const,
  ([tenant, user, role]) => {
    tenantDraft.value = tenant
    userDraft.value = user
    roleDraft.value = role
  },
)

function isActive(path: string): boolean {
  if (path === '/') {
    return route.path === '/'
  }
  return route.path === path || route.path.startsWith(`${path}/`)
}

const currentNav = computed(() => CONSOLE_NAV_ITEMS.find((item) => isActive(item.path)))
const currentTitle = computed(() => currentNav.value?.title ?? '概览')

const connectionStatus = computed(() => contextStore.connection.status)
const connectionLabel = computed(() => {
  switch (connectionStatus.value) {
    case 'checking':
      return '检测中'
    case 'online':
      return '后端在线'
    case 'offline':
      return '后端离线'
    default:
      return '未检测'
  }
})
const lastCheckedText = computed(() => {
  const checkedAt = contextStore.connection.checkedAt
  return checkedAt ? new Date(checkedAt).toLocaleTimeString() : ''
})
const connectionTitle = computed(() =>
  lastCheckedText.value ? `最近检测：${lastCheckedText.value}` : '尚未检测后端连接',
)
const isOffline = computed(() => connectionStatus.value === 'offline')
const connectionErrorText = computed(() => contextStore.connection.error?.toDisplayText() ?? '')

const seedErrorText = computed(() => contextStore.seedError?.toDisplayText() ?? '')
const seedFeedbackVisible = computed(() => Boolean(contextStore.seedResult || contextStore.seedError))
const seedSummary = computed(() => {
  const result = contextStore.seedResult
  if (!result) {
    return ''
  }
  const stateText = result.alreadySeeded ? '已存在（幂等跳过）' : '初始化完成'
  return `${stateText}；租户 ${result.tenantId}，工具 ${result.toolIds.length} 个、Agent ${result.agentIds.length} 个、文档 ${result.documentIds.length} 个、会话 ${result.sessionId}、执行 ${result.executionId}`
})

async function applyTenant(): Promise<void> {
  const value = tenantDraft.value.trim()
  if (!value || value === contextStore.tenantId) {
    tenantDraft.value = contextStore.tenantId
    return
  }
  applyingContext.value = true
  try {
    await contextStore.setTenantId(value)
  } finally {
    applyingContext.value = false
  }
}

async function applyUserId(): Promise<void> {
  const value = userDraft.value.trim()
  if (!value || value === contextStore.userId) {
    userDraft.value = contextStore.userId
    return
  }
  applyingContext.value = true
  try {
    await contextStore.setUserId(value)
  } finally {
    applyingContext.value = false
  }
}

async function applyRole(): Promise<void> {
  const value = roleDraft.value.trim().toUpperCase()
  if (!value || value === contextStore.role) {
    roleDraft.value = contextStore.role
    return
  }
  applyingContext.value = true
  try {
    await contextStore.setRole(value)
  } finally {
    applyingContext.value = false
  }
}

function refreshConnection(): void {
  void contextStore.refresh()
}

async function handleSeed(): Promise<void> {
  await contextStore.seedDemo()
}

function openSettings(): void {
  settingsDraft.apiBaseUrl = contextStore.apiBaseUrl
  settingsDraft.tenantId = contextStore.tenantId
  settingsDraft.userId = contextStore.userId
  settingsDraft.role = contextStore.role
  settingsOpen.value = true
}

async function applySettings(): Promise<void> {
  const patch: HarnessRuntimeOverrides = {}
  if (settingsDraft.apiBaseUrl.trim()) {
    patch.apiBaseUrl = settingsDraft.apiBaseUrl.trim()
  }
  if (settingsDraft.tenantId.trim()) {
    patch.tenantId = settingsDraft.tenantId.trim()
  }
  if (settingsDraft.userId.trim()) {
    patch.userId = settingsDraft.userId.trim()
  }
  if (settingsDraft.role.trim()) {
    patch.role = settingsDraft.role.trim()
  }
  await contextStore.applyOverrides(patch)
  settingsOpen.value = false
}

async function resetSettings(): Promise<void> {
  await contextStore.resetOverrides()
  settingsOpen.value = false
}

onMounted(() => {
  refreshConnection()
})
</script>

<template>
  <div class="app-shell">
    <aside class="app-shell__sidebar" :class="{ 'is-collapsed': sidebarCollapsed }">
      <div class="sidebar__brand" :title="sidebarCollapsed ? 'JN Harness 控制台' : undefined">
        <span class="sidebar__logo" aria-hidden="true">JH</span>
        <div v-if="!sidebarCollapsed" class="sidebar__brand-text">
          <strong>JN Harness</strong>
          <span>控制台工作台</span>
        </div>
      </div>
      <nav class="sidebar__nav" aria-label="控制台导航">
        <RouterLink
          v-for="item in CONSOLE_NAV_ITEMS"
          :key="item.path"
          :to="item.path"
          class="nav-item"
          :class="{ 'is-active': isActive(item.path) }"
          :title="sidebarCollapsed ? item.title : undefined"
        >
          <span class="nav-item__icon" aria-hidden="true">{{ item.shortLabel }}</span>
          <span v-if="!sidebarCollapsed" class="nav-item__title">{{ item.title }}</span>
        </RouterLink>
      </nav>
      <div class="sidebar__footer">
        <button
          type="button"
          class="btn btn--ghost sidebar__toggle"
          :aria-label="sidebarCollapsed ? '展开导航' : '折叠导航'"
          :title="sidebarCollapsed ? '展开导航' : '折叠导航'"
          @click="sidebarCollapsed = !sidebarCollapsed"
        >
          <span aria-hidden="true">{{ sidebarCollapsed ? '»' : '«' }}</span>
          <span v-if="!sidebarCollapsed">折叠导航</span>
        </button>
      </div>
    </aside>

    <div class="app-shell__main">
      <header class="topbar">
        <div class="topbar__heading">
          <h1 class="topbar__title">{{ currentTitle }}</h1>
          <span class="topbar__subtitle">JN Harness 控制台</span>
        </div>
        <div class="topbar__context">
          <label class="field-inline">
            <span>租户</span>
            <input
              v-model="tenantDraft"
              class="input input--compact"
              type="text"
              spellcheck="false"
              aria-label="租户标识"
              :disabled="applyingContext"
              @change="applyTenant"
              @keyup.enter="applyTenant"
            />
          </label>
          <label class="field-inline">
            <span>用户</span>
            <input
              v-model="userDraft"
              class="input input--compact"
              type="text"
              spellcheck="false"
              aria-label="用户标识"
              :disabled="applyingContext"
              @change="applyUserId"
              @keyup.enter="applyUserId"
            />
          </label>
          <label class="field-inline">
            <span>角色</span>
            <select
              v-model="roleDraft"
              class="input input--compact"
              aria-label="主体角色"
              :disabled="applyingContext"
              @change="applyRole"
            >
              <option v-for="roleOption in ROLE_OPTIONS" :key="roleOption" :value="roleOption">
                {{ roleOption }}
              </option>
            </select>
          </label>
          <span
            class="connection-badge"
            :class="`is-${connectionStatus}`"
            :title="connectionTitle"
            role="status"
          >
            <span class="connection-badge__dot" aria-hidden="true"></span>
            {{ connectionLabel }}
          </span>
          <button
            type="button"
            class="btn btn--ghost"
            :disabled="contextStore.overviewLoading"
            @click="refreshConnection"
          >
            {{ contextStore.overviewLoading ? '刷新中…' : '刷新连接' }}
          </button>
          <button
            type="button"
            class="btn btn--primary"
            :disabled="contextStore.seeding"
            @click="handleSeed"
          >
            {{ contextStore.seeding ? '初始化中…' : '初始化演示数据' }}
          </button>
          <button type="button" class="btn" @click="openSettings">设置</button>
        </div>
      </header>

      <main class="app-shell__content">
        <section v-if="isOffline" class="offline-banner" role="alert">
          <div class="offline-banner__body">
            <strong class="offline-banner__title">后端服务未连接</strong>
            <p class="offline-banner__text">
              控制台无法访问后端接口<span v-if="connectionErrorText">（{{ connectionErrorText }}）</span
              >，请先启动本地后端后重试；离线状态下页面不会白屏，各面板会在重试后恢复加载。
            </p>
            <p class="offline-banner__hint">
              启动方式：在 <code>JN-Harness-Java/backend</code> 目录执行
              <code>mvn -pl harness-app spring-boot:run</code>，或运行
              <code>./scripts/start-local.ps1</code>（Linux/macOS 使用
              <code>./scripts/start-local.sh</code>）。
            </p>
            <p class="offline-banner__hint">
              如后端已启动，请在“设置”中检查 API 地址（当前：
              <code>{{ contextStore.apiBaseUrl || '同源 /api 代理' }}</code>）。
            </p>
          </div>
          <div class="offline-banner__actions">
            <button
              type="button"
              class="btn btn--primary"
              :disabled="contextStore.overviewLoading"
              @click="refreshConnection"
            >
              {{ contextStore.overviewLoading ? '重试中…' : '重试连接' }}
            </button>
            <button type="button" class="btn" @click="openSettings">打开设置</button>
          </div>
        </section>

        <section
          v-if="seedFeedbackVisible"
          class="feedback-strip"
          :class="{ 'is-error': Boolean(contextStore.seedError) }"
          role="status"
        >
          <div class="feedback-strip__body">
            <template v-if="contextStore.seedError">
              <strong>初始化演示数据失败：</strong>
              <span class="harness-mono">{{ seedErrorText }}</span>
            </template>
            <template v-else>
              <strong>演示数据已就绪：</strong>
              <span>{{ seedSummary }}</span>
            </template>
          </div>
          <button type="button" class="btn-link" @click="contextStore.clearSeedFeedback()">
            关闭
          </button>
        </section>

        <div class="app-shell__view">
          <!-- 上下文版本变化时重新挂载当前面板，确保租户/用户/角色/API 地址切换后刷新数据 -->
          <RouterView v-slot="{ Component, route: resolvedRoute }">
            <component :is="Component" :key="`${resolvedRoute.fullPath}|${contextStore.version}`" />
          </RouterView>
        </div>
      </main>
    </div>

    <div v-if="settingsOpen" class="drawer-backdrop" @click.self="settingsOpen = false">
      <aside class="settings-drawer" role="dialog" aria-modal="true" aria-label="控制台设置">
        <header class="settings-drawer__header">
          <div>
            <h2>控制台设置</h2>
            <p>修改会写入浏览器 localStorage 并立即刷新当前面板；服务令牌不会保存到本地。</p>
          </div>
          <button type="button" class="btn-link" @click="settingsOpen = false">关闭</button>
        </header>
        <div class="settings-drawer__body">
          <label class="form-field">
            <span>API 地址</span>
            <input
              v-model="settingsDraft.apiBaseUrl"
              class="input"
              type="text"
              placeholder="http://localhost:8080"
              spellcheck="false"
            />
            <small>后端服务根地址，末尾无需斜杠；代理模式下请求同源 <code>/api</code>。</small>
          </label>
          <label class="form-field">
            <span>租户标识</span>
            <input v-model="settingsDraft.tenantId" class="input" type="text" spellcheck="false" />
          </label>
          <label class="form-field">
            <span>用户标识</span>
            <input v-model="settingsDraft.userId" class="input" type="text" spellcheck="false" />
          </label>
          <label class="form-field">
            <span>角色</span>
            <select v-model="settingsDraft.role" class="input">
              <option v-for="roleOption in ROLE_OPTIONS" :key="roleOption" :value="roleOption">
                {{ roleOption }}
              </option>
            </select>
          </label>
          <section class="settings-info">
            <h3>当前运行配置</h3>
            <dl>
              <div>
                <dt>服务令牌</dt>
                <dd>
                  {{
                    contextStore.serviceTokenConfigured
                      ? '已配置（来自构建期注入，界面不回显）'
                      : '未配置'
                  }}
                </dd>
              </div>
              <div>
                <dt>代理模式</dt>
                <dd>
                  {{
                    contextStore.useProxy
                      ? `已启用，目标 ${contextStore.proxyTarget || '同源 /api'}`
                      : '未启用（直接请求 API 地址）'
                  }}
                </dd>
              </div>
              <div>
                <dt>连接状态</dt>
                <dd>
                  {{ connectionLabel
                  }}{{ lastCheckedText ? `（最近检测 ${lastCheckedText}）` : '' }}
                </dd>
              </div>
            </dl>
            <p class="settings-note">
              服务令牌仅通过构建期环境变量 <code>HARNESS_SERVICE_TOKEN</code>
              注入，不写入 localStorage、不在界面回显；共享或生产环境建议由反向代理注入请求头。
            </p>
          </section>
        </div>
        <footer class="settings-drawer__footer">
          <button type="button" class="btn" @click="resetSettings">重置为注入配置</button>
          <button type="button" class="btn btn--primary" @click="applySettings">
            应用并刷新
          </button>
        </footer>
      </aside>
    </div>
  </div>
</template>

<style scoped>
.app-shell {
  display: flex;
  min-height: 100vh;
  background: var(--harness-bg);
}

.app-shell__sidebar {
  display: flex;
  flex-direction: column;
  width: 220px;
  flex-shrink: 0;
  background: #101828;
  color: #e4e7ec;
  transition: width 0.18s ease;
}

.app-shell__sidebar.is-collapsed {
  width: 64px;
}

.sidebar__brand {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 16px 14px;
  border-bottom: 1px solid rgba(255, 255, 255, 0.08);
}

.sidebar__logo {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  flex-shrink: 0;
  border-radius: 8px;
  background: var(--harness-primary);
  color: #ffffff;
  font-weight: 700;
  font-size: 13px;
  letter-spacing: 0.02em;
}

.sidebar__brand-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
  line-height: 1.3;
}

.sidebar__brand-text strong {
  font-size: 14px;
  white-space: nowrap;
}

.sidebar__brand-text span {
  font-size: 12px;
  color: #98a2b3;
  white-space: nowrap;
}

.sidebar__nav {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 12px 10px;
  flex: 1;
  overflow-y: auto;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 10px;
  border-radius: var(--harness-radius);
  color: #cbd5e1;
  text-decoration: none;
  font-size: 13px;
  white-space: nowrap;
}

.nav-item:hover {
  background: rgba(255, 255, 255, 0.08);
  color: #ffffff;
  text-decoration: none;
}

.nav-item.is-active {
  background: rgba(37, 99, 235, 0.28);
  color: #ffffff;
  font-weight: 600;
}

.nav-item__icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  flex-shrink: 0;
  border-radius: 6px;
  background: rgba(255, 255, 255, 0.1);
  font-size: 12px;
  font-weight: 600;
}

.nav-item.is-active .nav-item__icon {
  background: var(--harness-primary);
}

.nav-item__title {
  overflow: hidden;
  text-overflow: ellipsis;
}

.sidebar__footer {
  padding: 10px;
  border-top: 1px solid rgba(255, 255, 255, 0.08);
}

.sidebar__toggle {
  width: 100%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  color: #cbd5e1;
  border-color: rgba(255, 255, 255, 0.16);
  background: transparent;
}

.sidebar__toggle:hover:not(:disabled) {
  background: rgba(255, 255, 255, 0.08);
  color: #ffffff;
}

.app-shell__main {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-width: 0;
  min-height: 100vh;
}

.topbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 20px;
  background: var(--harness-surface);
  border-bottom: 1px solid var(--harness-border);
  position: sticky;
  top: 0;
  z-index: 20;
}

.topbar__heading {
  display: flex;
  align-items: baseline;
  gap: 10px;
  min-width: 0;
}

.topbar__title {
  margin: 0;
  font-size: 18px;
  font-weight: 600;
  color: var(--harness-text);
}

.topbar__subtitle {
  font-size: 12px;
  color: var(--harness-text-muted);
  white-space: nowrap;
}

.topbar__context {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.field-inline {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--harness-text-muted);
}

.input {
  width: 100%;
  padding: 7px 10px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #ffffff;
  color: var(--harness-text);
  font-size: 13px;
  outline: none;
}

.input:focus {
  border-color: var(--harness-primary);
  box-shadow: 0 0 0 2px rgba(37, 99, 235, 0.14);
}

.input:disabled {
  background: #f2f4f7;
  color: var(--harness-text-muted);
  cursor: not-allowed;
}

.input--compact {
  width: auto;
  min-width: 96px;
  max-width: 170px;
  padding: 4px 8px;
  font-size: 12px;
  background: #f8fafc;
}

.btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 6px 12px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #ffffff;
  color: var(--harness-text);
  font-size: 13px;
  line-height: 1.4;
  cursor: pointer;
  white-space: nowrap;
}

.btn:hover:not(:disabled) {
  border-color: #b8c2d3;
  background: #f8fafc;
}

.btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.btn--primary {
  border-color: var(--harness-primary);
  background: var(--harness-primary);
  color: #ffffff;
}

.btn--primary:hover:not(:disabled) {
  border-color: #1d4ed8;
  background: #1d4ed8;
}

.btn--ghost {
  background: transparent;
}

.btn-link {
  border: none;
  background: transparent;
  color: var(--harness-primary);
  font-size: 12px;
  cursor: pointer;
  padding: 2px 4px;
  white-space: nowrap;
}

.btn-link:hover {
  text-decoration: underline;
}

.connection-badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  border-radius: 999px;
  border: 1px solid var(--harness-border);
  background: #f8fafc;
  color: var(--harness-text-muted);
  font-size: 12px;
  white-space: nowrap;
}

.connection-badge__dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #98a2b3;
}

.connection-badge.is-online {
  border-color: rgba(22, 163, 74, 0.35);
  background: rgba(22, 163, 74, 0.08);
  color: #166534;
}

.connection-badge.is-online .connection-badge__dot {
  background: var(--harness-success);
}

.connection-badge.is-offline {
  border-color: rgba(220, 38, 38, 0.35);
  background: rgba(220, 38, 38, 0.08);
  color: #b91c1c;
}

.connection-badge.is-offline .connection-badge__dot {
  background: var(--harness-danger);
}

.connection-badge.is-checking {
  border-color: rgba(217, 119, 6, 0.35);
  background: rgba(217, 119, 6, 0.08);
  color: #b45309;
}

.connection-badge.is-checking .connection-badge__dot {
  background: var(--harness-warning);
}

.app-shell__content {
  display: flex;
  flex-direction: column;
  gap: 12px;
  flex: 1;
  padding: 16px 20px 24px;
  min-width: 0;
}

.offline-banner {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 16px;
  border: 1px solid rgba(220, 38, 38, 0.35);
  border-radius: var(--harness-radius);
  background: #fef2f2;
  color: #7f1d1d;
}

.offline-banner__body {
  flex: 1;
  min-width: 260px;
}

.offline-banner__title {
  display: block;
  margin-bottom: 4px;
  font-size: 14px;
}

.offline-banner__text,
.offline-banner__hint {
  margin: 4px 0 0;
  font-size: 13px;
}

.offline-banner__hint {
  color: #991b1b;
}

.offline-banner code,
.feedback-strip code,
.settings-drawer code {
  padding: 1px 5px;
  border-radius: 4px;
  background: rgba(15, 23, 42, 0.08);
  font-size: 12px;
}

.offline-banner__actions {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}

.feedback-strip {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
  border: 1px solid rgba(22, 163, 74, 0.35);
  border-radius: var(--harness-radius);
  background: #f0fdf4;
  color: #166534;
  font-size: 13px;
}

.feedback-strip.is-error {
  border-color: rgba(220, 38, 38, 0.35);
  background: #fef2f2;
  color: #b91c1c;
}

.feedback-strip__body {
  flex: 1;
  min-width: 0;
  word-break: break-word;
}

.app-shell__view {
  flex: 1;
  min-width: 0;
}

.drawer-backdrop {
  position: fixed;
  inset: 0;
  z-index: 40;
  display: flex;
  justify-content: flex-end;
  background: rgba(15, 23, 42, 0.45);
}

.settings-drawer {
  display: flex;
  flex-direction: column;
  width: min(460px, 100vw);
  height: 100%;
  background: var(--harness-surface);
  box-shadow: -8px 0 24px rgba(15, 23, 42, 0.18);
}

.settings-drawer__header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 16px 18px;
  border-bottom: 1px solid var(--harness-border);
}

.settings-drawer__header h2 {
  margin: 0 0 4px;
  font-size: 16px;
}

.settings-drawer__header p {
  margin: 0;
  color: var(--harness-text-muted);
  font-size: 12px;
}

.settings-drawer__body {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 14px;
  padding: 16px 18px;
  overflow-y: auto;
}

.form-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 13px;
  color: var(--harness-text);
}

.form-field small {
  color: var(--harness-text-muted);
  font-size: 12px;
}

.settings-info {
  padding: 12px 14px;
  border: 1px solid var(--harness-border);
  border-radius: var(--harness-radius);
  background: #f8fafc;
}

.settings-info h3 {
  margin: 0 0 8px;
  font-size: 13px;
}

.settings-info dl {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin: 0;
}

.settings-info dl > div {
  display: flex;
  gap: 10px;
  font-size: 12px;
}

.settings-info dt {
  width: 72px;
  flex-shrink: 0;
  color: var(--harness-text-muted);
}

.settings-info dd {
  margin: 0;
  color: var(--harness-text);
  word-break: break-word;
}

.settings-note {
  margin: 10px 0 0;
  color: var(--harness-text-muted);
  font-size: 12px;
  line-height: 1.6;
}

.settings-drawer__footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  padding: 12px 18px;
  border-top: 1px solid var(--harness-border);
}

@media (max-width: 900px) {
  .app-shell__sidebar {
    width: 64px;
  }

  .sidebar__brand-text,
  .nav-item__title,
  .sidebar__toggle span:last-child {
    display: none;
  }
}
</style>
