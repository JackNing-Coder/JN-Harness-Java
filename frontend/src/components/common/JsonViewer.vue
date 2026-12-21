<script setup lang="ts">
/**
 * JSON 查看器：格式化展示任意 JSON 值，等宽字体、可限制最大高度并滚动；
 * 可选标题与复制按钮（剪贴板不可用时展示复制失败，不抛出异常）。
 */
import { computed, onBeforeUnmount, ref } from 'vue'
import { formatJsonValue } from './types'

interface Props {
  value: unknown
  title?: string
  maxHeight?: string | number
  copyable?: boolean
  compact?: boolean
}

const props = withDefaults(defineProps<Props>(), {
  title: '',
  maxHeight: 320,
  copyable: true,
  compact: false,
})

const formatted = computed(() => formatJsonValue(props.value, props.compact ? 0 : 2))

const maxHeightStyle = computed<string | undefined>(() => {
  const height = props.maxHeight
  if (height === undefined || height === null || height === '') {
    return undefined
  }
  return typeof height === 'number' ? `${height}px` : height
})

const copyState = ref<'idle' | 'copied' | 'failed'>('idle')
let copyTimer: ReturnType<typeof setTimeout> | undefined

const copyLabel = computed(() => {
  if (copyState.value === 'copied') {
    return '已复制'
  }
  if (copyState.value === 'failed') {
    return '复制失败'
  }
  return '复制'
})

async function handleCopy(): Promise<void> {
  try {
    const clipboard = typeof navigator !== 'undefined' ? navigator.clipboard : undefined
    if (!clipboard || typeof clipboard.writeText !== 'function') {
      throw new Error('clipboard unavailable')
    }
    await clipboard.writeText(formatted.value)
    copyState.value = 'copied'
  } catch {
    copyState.value = 'failed'
  }
  if (copyTimer !== undefined) {
    clearTimeout(copyTimer)
  }
  copyTimer = setTimeout(() => {
    copyState.value = 'idle'
  }, 1600)
}

onBeforeUnmount(() => {
  if (copyTimer !== undefined) {
    clearTimeout(copyTimer)
    copyTimer = undefined
  }
})
</script>

<template>
  <div class="json-viewer" :class="{ 'is-compact': compact }">
    <div v-if="title || copyable" class="json-toolbar">
      <span class="json-title" :title="title">{{ title }}</span>
      <button
        v-if="copyable"
        type="button"
        class="json-copy"
        :class="{ 'is-done': copyState === 'copied', 'is-failed': copyState === 'failed' }"
        @click="handleCopy"
      >
        {{ copyLabel }}
      </button>
    </div>
    <pre class="json-body" :style="{ maxHeight: maxHeightStyle }"><code>{{ formatted }}</code></pre>
  </div>
</template>

<style scoped>
.json-viewer {
  width: 100%;
  border: 1px solid var(--harness-border);
  border-radius: var(--harness-radius);
  background: #f8fafc;
  overflow: hidden;
}

.json-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 4px 8px 4px 10px;
  border-bottom: 1px solid var(--harness-border);
  background: #f1f5f9;
}

.json-title {
  font-size: 12px;
  color: var(--harness-text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.json-copy {
  padding: 2px 8px;
  border: 1px solid var(--harness-border);
  border-radius: 4px;
  background: #ffffff;
  color: var(--harness-text-muted);
  font-size: 11px;
  line-height: 1.5;
  cursor: pointer;
  flex: none;
}

.json-copy:hover {
  border-color: #b8c2d3;
  color: var(--harness-text);
}

.json-copy.is-done {
  border-color: #bbf7d0;
  color: #15803d;
}

.json-copy.is-failed {
  border-color: #fecaca;
  color: #b91c1c;
}

.json-body {
  margin: 0;
  padding: 10px 12px;
  overflow: auto;
  font-family: var(--harness-font-mono);
  font-size: 12px;
  line-height: 1.55;
  color: var(--harness-text);
  white-space: pre;
  tab-size: 2;
}

.is-compact .json-body {
  padding: 6px 8px;
  font-size: 11px;
}
</style>
