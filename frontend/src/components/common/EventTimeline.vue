<script setup lang="ts">
/**
 * 事件时间线：按给定顺序渲染事件（序号、类型、状态、时间、标题/描述、可折叠载荷 JSON），
 * 当相邻数字序号出现缺口时插入"序号不连续"提示，便于 SSE 断点续传场景核对事件完整性。
 */
import { computed } from 'vue'
import JsonViewer from './JsonViewer.vue'
import StatusTag from './StatusTag.vue'
import { formatTimestamp, resolveEntryTone, type StatusTone, type TimelineEntry } from './types'

interface Props {
  entries: ReadonlyArray<TimelineEntry>
  title?: string
  loading?: boolean
  emptyText?: string
  maxHeight?: string | number
  showPayload?: boolean
  highlightGaps?: boolean
  dense?: boolean
}

const props = withDefaults(defineProps<Props>(), {
  title: '',
  loading: false,
  emptyText: '暂无事件',
  maxHeight: undefined,
  showPayload: true,
  highlightGaps: true,
  dense: false,
})

interface GapInfo {
  from: number
  to: number
  missing: number
}

interface TimelineRow {
  key: string
  entry: TimelineEntry
  tone: StatusTone
  seqText: string
  timestampText: string
  gapBefore: GapInfo | null
  hasPayload: boolean
}

const rows = computed<TimelineRow[]>(() => {
  const result: TimelineRow[] = []
  let previousSeq: number | null = null
  props.entries.forEach((entry, index) => {
    const seq =
      typeof entry.seq === 'number' && Number.isFinite(entry.seq) ? entry.seq : null
    let gapBefore: GapInfo | null = null
    if (
      props.highlightGaps &&
      seq !== null &&
      previousSeq !== null &&
      seq > previousSeq + 1
    ) {
      gapBefore = {
        from: previousSeq,
        to: seq,
        missing: seq - previousSeq - 1,
      }
    }
    if (seq !== null) {
      previousSeq = seq
    }
    const id = typeof entry.id === 'string' ? entry.id.trim() : ''
    const key = id || `${seq !== null ? `seq-${seq}` : entry.type || 'event'}-${index}`
    result.push({
      key,
      entry,
      tone: resolveEntryTone(entry),
      seqText: seq !== null ? `#${seq}` : '',
      timestampText: formatTimestamp(entry.timestamp),
      gapBefore,
      hasPayload: entry.payload !== undefined && entry.payload !== null,
    })
  })
  return result
})

const listMaxHeight = computed<string | undefined>(() => {
  const height = props.maxHeight
  if (height === undefined || height === null || height === '') {
    return undefined
  }
  return typeof height === 'number' ? `${height}px` : height
})
</script>

<template>
  <section class="event-timeline" :class="{ 'is-dense': dense }">
    <header v-if="title || $slots.header" class="timeline-header">
      <span v-if="title" class="timeline-title">{{ title }}</span>
      <span class="timeline-count">共 {{ entries.length }} 条</span>
      <slot name="header" />
    </header>

    <div v-if="loading" class="timeline-state" role="status" aria-live="polite">事件加载中…</div>
    <div v-else-if="rows.length === 0" class="timeline-state">{{ emptyText }}</div>
    <ol v-else class="timeline-list" :style="{ maxHeight: listMaxHeight }">
      <template v-for="row in rows" :key="row.key">
        <li v-if="row.gapBefore" class="timeline-gap" role="note">
          序号不连续：#{{ row.gapBefore.from }} → #{{ row.gapBefore.to }}（缺失
          {{ row.gapBefore.missing }} 条）
        </li>
        <li class="timeline-item" :class="`tone-${row.tone}`" :data-seq="row.entry.seq">
          <span class="timeline-marker" aria-hidden="true"></span>
          <div class="timeline-body">
            <div class="timeline-meta">
              <span v-if="row.seqText" class="timeline-seq">{{ row.seqText }}</span>
              <span class="timeline-type">{{ row.entry.type }}</span>
              <StatusTag v-if="row.entry.status" :status="row.entry.status" size="sm" />
              <span v-if="row.timestampText" class="timeline-time">{{ row.timestampText }}</span>
            </div>
            <div v-if="row.entry.title" class="timeline-item-title">{{ row.entry.title }}</div>
            <div v-if="row.entry.description" class="timeline-desc">{{ row.entry.description }}</div>
            <div v-if="row.entry.meta" class="timeline-extra">{{ row.entry.meta }}</div>
            <details v-if="showPayload && row.hasPayload" class="timeline-payload">
              <summary>查看载荷</summary>
              <JsonViewer :value="row.entry.payload" :max-height="220" compact />
            </details>
          </div>
        </li>
      </template>
    </ol>
  </section>
</template>

<style scoped>
.event-timeline {
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 100%;
}

.timeline-header {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.timeline-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--harness-text);
}

.timeline-count {
  font-size: 12px;
  color: var(--harness-text-muted);
}

.timeline-state {
  padding: 16px 12px;
  border: 1px dashed var(--harness-border);
  border-radius: var(--harness-radius);
  background: var(--harness-surface);
  color: var(--harness-text-muted);
  font-size: 13px;
  text-align: center;
}

.timeline-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin: 0;
  padding: 0 2px 0 0;
  list-style: none;
  overflow: auto;
}

.timeline-gap {
  padding: 4px 10px;
  border: 1px dashed #f59e0b;
  border-radius: 6px;
  background: #fffbeb;
  color: #b45309;
  font-size: 12px;
}

.timeline-item {
  position: relative;
  display: flex;
  gap: 10px;
  padding: 8px 10px 8px 12px;
  border: 1px solid var(--harness-border);
  border-left: 3px solid #94a3b8;
  border-radius: 6px;
  background: var(--harness-surface);
}

.timeline-item.tone-success {
  border-left-color: var(--harness-success);
}

.timeline-item.tone-info {
  border-left-color: var(--harness-primary);
}

.timeline-item.tone-warning {
  border-left-color: var(--harness-warning);
}

.timeline-item.tone-danger {
  border-left-color: var(--harness-danger);
}

.timeline-marker {
  width: 8px;
  height: 8px;
  margin-top: 6px;
  border-radius: 50%;
  background: #94a3b8;
  flex: none;
}

.tone-success .timeline-marker {
  background: var(--harness-success);
}

.tone-info .timeline-marker {
  background: var(--harness-primary);
}

.tone-warning .timeline-marker {
  background: var(--harness-warning);
}

.tone-danger .timeline-marker {
  background: var(--harness-danger);
}

.timeline-body {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
  flex: 1;
}

.timeline-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.timeline-seq {
  display: inline-block;
  padding: 1px 6px;
  border-radius: 4px;
  background: #e2e8f0;
  color: #334155;
  font-family: var(--harness-font-mono);
  font-size: 11px;
  line-height: 1.4;
}

.timeline-type {
  font-family: var(--harness-font-mono);
  font-size: 12px;
  font-weight: 600;
  color: var(--harness-text);
  word-break: break-all;
}

.timeline-time {
  margin-left: auto;
  font-size: 11px;
  color: var(--harness-text-muted);
  white-space: nowrap;
}

.timeline-item-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--harness-text);
}

.timeline-desc {
  font-size: 13px;
  color: var(--harness-text);
  word-break: break-word;
  white-space: pre-wrap;
}

.timeline-extra {
  font-size: 12px;
  color: var(--harness-text-muted);
  word-break: break-word;
}

.timeline-payload {
  margin-top: 2px;
}

.timeline-payload summary {
  cursor: pointer;
  font-size: 12px;
  color: var(--harness-primary);
  user-select: none;
}

.timeline-payload .json-viewer {
  margin-top: 6px;
}

.is-dense .timeline-list {
  gap: 6px;
}

.is-dense .timeline-item {
  padding: 6px 8px 6px 10px;
}
</style>
