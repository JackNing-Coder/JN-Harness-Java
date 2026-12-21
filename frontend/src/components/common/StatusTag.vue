<script setup lang="ts">
/**
 * 状态标签：按状态字面量自动推断语义色调（成功/信息/警告/危险/中性），
 * 支持通过 tone 覆盖色调、通过 label 覆盖展示文本与 sm/md 两种尺寸。
 */
import { computed } from 'vue'
import { resolveStatusTone, type StatusTone } from './types'

interface Props {
  status: string
  label?: string
  tone?: StatusTone
  size?: 'sm' | 'md'
}

const props = withDefaults(defineProps<Props>(), {
  label: '',
  tone: undefined,
  size: 'md',
})

const effectiveTone = computed<StatusTone>(() => props.tone ?? resolveStatusTone(props.status))

const displayText = computed(() => {
  const text = props.label && props.label.trim() !== '' ? props.label : props.status
  return text && text.trim() !== '' ? text : '—'
})
</script>

<template>
  <span
    class="status-tag"
    :class="[`tone-${effectiveTone}`, `size-${size}`]"
    :title="status || displayText"
  >
    <span class="status-dot" aria-hidden="true"></span>
    <span class="status-text">{{ displayText }}</span>
  </span>
</template>

<style scoped>
.status-tag {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  max-width: 100%;
  padding: 2px 8px;
  border: 1px solid var(--harness-border);
  border-radius: 999px;
  background: #f8fafc;
  color: var(--harness-text-muted);
  font-size: 12px;
  line-height: 1.5;
  white-space: nowrap;
  vertical-align: middle;
}

.size-sm {
  padding: 1px 6px;
  font-size: 11px;
  gap: 4px;
}

.status-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
  flex: none;
}

.size-sm .status-dot {
  width: 5px;
  height: 5px;
}

.status-text {
  overflow: hidden;
  text-overflow: ellipsis;
}

.tone-success {
  border-color: #bbf7d0;
  background: #f0fdf4;
  color: #15803d;
}

.tone-info {
  border-color: #bfdbfe;
  background: #eff6ff;
  color: #1d4ed8;
}

.tone-warning {
  border-color: #fde68a;
  background: #fffbeb;
  color: #b45309;
}

.tone-danger {
  border-color: #fecaca;
  background: #fef2f2;
  color: #b91c1c;
}

.tone-neutral {
  border-color: var(--harness-border);
  background: #f8fafc;
  color: var(--harness-text-muted);
}
</style>
