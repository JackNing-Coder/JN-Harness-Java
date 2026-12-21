<script setup lang="ts">
/**
 * 通用状态面板：统一处理加载中 / 错误（errorCode、message、traceId）/ 空数据 / 正常内容四种状态，
 * 错误态默认提供重试按钮并抛出 retry 事件，支持通过插槽自定义各状态内容。
 */
import { computed } from 'vue'
import type { HarnessApiError } from '../../api/http'

export interface StatePanelErrorInfo {
  errorCode: string
  message: string
  traceId: string
}

interface Props {
  loading?: boolean
  error?: HarnessApiError | Error | string | null
  empty?: boolean
  loadingText?: string
  emptyText?: string
  errorTitle?: string
  showRetry?: boolean
  retryText?: string
  compact?: boolean
}

const props = withDefaults(defineProps<Props>(), {
  loading: false,
  error: null,
  empty: false,
  loadingText: '加载中…',
  emptyText: '暂无数据',
  errorTitle: '加载失败',
  showRetry: true,
  retryText: '重试',
  compact: false,
})

const emit = defineEmits<{ (event: 'retry'): void }>()

const errorInfo = computed<StatePanelErrorInfo | null>(() => {
  const err = props.error
  if (!err) {
    return null
  }
  if (typeof err === 'string') {
    return { errorCode: '', message: err, traceId: '' }
  }
  const maybe = err as Partial<HarnessApiError>
  const errorCode = typeof maybe.errorCode === 'string' ? maybe.errorCode : ''
  const message =
    typeof maybe.message === 'string' && maybe.message.trim() !== '' ? maybe.message : '请求失败'
  const traceId = typeof maybe.traceId === 'string' ? maybe.traceId : ''
  return { errorCode, message, traceId }
})

const state = computed<'loading' | 'error' | 'empty' | 'content'>(() => {
  if (props.loading) {
    return 'loading'
  }
  if (errorInfo.value) {
    return 'error'
  }
  if (props.empty) {
    return 'empty'
  }
  return 'content'
})

function handleRetry(): void {
  emit('retry')
}
</script>

<template>
  <div class="state-panel" :class="[`state-${state}`, { 'is-compact': compact }]">
    <div v-if="state === 'loading'" class="state-block state-loading" role="status" aria-live="polite">
      <span class="state-spinner" aria-hidden="true"></span>
      <span class="state-text">{{ loadingText }}</span>
    </div>
    <div v-else-if="state === 'error'" class="state-block state-error" role="alert">
      <slot name="error" :error="errorInfo">
        <div class="state-error-title">{{ errorTitle }}</div>
        <div class="state-error-detail">
          <span v-if="errorInfo?.errorCode" class="state-error-code">{{ errorInfo.errorCode }}</span>
          <span class="state-error-message">{{ errorInfo?.message }}</span>
        </div>
        <div v-if="errorInfo?.traceId" class="state-error-trace">traceId: {{ errorInfo.traceId }}</div>
        <button v-if="showRetry" type="button" class="state-retry-button" @click="handleRetry">
          {{ retryText }}
        </button>
      </slot>
    </div>
    <div v-else-if="state === 'empty'" class="state-block state-empty">
      <slot name="empty">
        <span class="state-text">{{ emptyText }}</span>
      </slot>
    </div>
    <slot v-else />
  </div>
</template>

<style scoped>
.state-panel {
  width: 100%;
}

.state-block {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  padding: 28px 16px;
  border: 1px dashed var(--harness-border);
  border-radius: var(--harness-radius);
  background: var(--harness-surface);
  color: var(--harness-text-muted);
  text-align: center;
}

.is-compact .state-block {
  padding: 14px 12px;
}

.state-loading {
  flex-direction: row;
}

.state-spinner {
  width: 14px;
  height: 14px;
  border: 2px solid var(--harness-border);
  border-top-color: var(--harness-primary);
  border-radius: 50%;
  animation: state-panel-spin 0.8s linear infinite;
}

@keyframes state-panel-spin {
  to {
    transform: rotate(360deg);
  }
}

.state-text {
  font-size: 13px;
}

.state-error {
  border-color: #fecaca;
  background: #fef2f2;
  color: #991b1b;
}

.state-error-title {
  font-weight: 600;
  font-size: 13px;
  color: #b91c1c;
}

.state-error-detail {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 6px;
  font-size: 13px;
}

.state-error-code {
  display: inline-block;
  padding: 1px 6px;
  border-radius: 4px;
  background: #fee2e2;
  border: 1px solid #fca5a5;
  color: #b91c1c;
  font-family: var(--harness-font-mono);
  font-size: 12px;
}

.state-error-message {
  color: #7f1d1d;
}

.state-error-trace {
  font-family: var(--harness-font-mono);
  font-size: 12px;
  color: #991b1b;
  word-break: break-all;
}

.state-retry-button {
  margin-top: 4px;
  padding: 5px 14px;
  border: 1px solid #f87171;
  border-radius: 6px;
  background: #ffffff;
  color: #b91c1c;
  font-size: 13px;
  line-height: 1.4;
  cursor: pointer;
}

.state-retry-button:hover {
  background: #fee2e2;
}
</style>
