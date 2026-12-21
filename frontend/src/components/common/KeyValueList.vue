<script setup lang="ts">
/**
 * 键值列表：展示 items 数组或 record 对象，空值显示破折号，对象/数组以紧凑 JSON 展示；
 * 可通过 value 作用域插槽自定义单项值渲染。
 */
import { computed } from 'vue'
import { formatInlineValue, type KeyValueItem } from './types'

interface Props {
  items?: ReadonlyArray<KeyValueItem>
  record?: Record<string, unknown> | null
  columns?: 1 | 2 | 3
  emptyText?: string
  monoAll?: boolean
}

const props = withDefaults(defineProps<Props>(), {
  items: undefined,
  record: null,
  columns: 2,
  emptyText: '暂无字段',
  monoAll: false,
})

const resolvedItems = computed<KeyValueItem[]>(() => {
  if (props.items && props.items.length > 0) {
    return [...props.items]
  }
  if (props.record) {
    return Object.entries(props.record).map(([label, value]) => ({ label, value }))
  }
  return []
})

function isMono(item: KeyValueItem): boolean {
  if (props.monoAll || item.mono) {
    return true
  }
  if (typeof item.value === 'number' || typeof item.value === 'boolean') {
    return true
  }
  if (item.value !== null && typeof item.value === 'object') {
    return true
  }
  return false
}

function displayValue(value: unknown): string {
  return formatInlineValue(value)
}
</script>

<template>
  <div class="key-value-list" :class="`cols-${columns}`">
    <div v-if="resolvedItems.length === 0" class="kv-empty">{{ emptyText }}</div>
    <dl v-else class="kv-grid">
      <div v-for="item in resolvedItems" :key="item.label" class="kv-item">
        <dt class="kv-label" :title="item.hint || item.label">{{ item.label }}</dt>
        <dd class="kv-value" :class="{ 'is-mono': isMono(item) }">
          <slot name="value" :item="item" :value="item.value" :text="displayValue(item.value)">
            {{ displayValue(item.value) }}
          </slot>
        </dd>
      </div>
    </dl>
  </div>
</template>

<style scoped>
.key-value-list {
  width: 100%;
}

.kv-grid {
  display: grid;
  gap: 8px 16px;
  margin: 0;
}

.cols-1 .kv-grid {
  grid-template-columns: 1fr;
}

.cols-2 .kv-grid {
  grid-template-columns: repeat(2, minmax(0, 1fr));
}

.cols-3 .kv-grid {
  grid-template-columns: repeat(3, minmax(0, 1fr));
}

@media (max-width: 720px) {
  .cols-2 .kv-grid,
  .cols-3 .kv-grid {
    grid-template-columns: 1fr;
  }
}

.kv-item {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
  padding: 6px 10px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  background: #f8fafc;
}

.kv-label {
  font-size: 12px;
  color: var(--harness-text-muted);
  word-break: break-word;
}

.kv-value {
  margin: 0;
  font-size: 13px;
  color: var(--harness-text);
  word-break: break-word;
  white-space: pre-wrap;
}

.kv-value.is-mono {
  font-family: var(--harness-font-mono);
  font-size: 12px;
}

.kv-empty {
  padding: 12px;
  border: 1px dashed var(--harness-border);
  border-radius: var(--harness-radius);
  color: var(--harness-text-muted);
  font-size: 13px;
  text-align: center;
}
</style>
