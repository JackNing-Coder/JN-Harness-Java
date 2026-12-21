<script setup lang="ts">
/**
 * 治理八环流程图：按 DecideKernel 规范顺序渲染八环，区分通过（PASSED）、
 * 短路（SHORT_CIRCUITED）与未执行（NOT_EXECUTED）三态；缺失环补为未执行，
 * 命中环（优先取 hitRing，否则取首个短路环）高亮并展示 errorCode。
 */
import { computed } from 'vue'
import StatusTag from './StatusTag.vue'
import {
  normalizeRingTrace,
  ringLabelOf,
  ringStatusLabel,
  type GovernanceRingStepLike,
  type NormalizedRingStep,
} from './types'

interface Props {
  steps?: ReadonlyArray<GovernanceRingStepLike>
  hitRing?: string | null
  errorCode?: string | null
  compact?: boolean
  title?: string
}

const props = withDefaults(defineProps<Props>(), {
  steps: () => [],
  hitRing: '',
  errorCode: '',
  compact: false,
  title: '',
})

interface RingCell extends NormalizedRingStep {
  statusLabel: string
  statusClass: string
  isHit: boolean
}

const normalizedSteps = computed(() => normalizeRingTrace(props.steps))

const derivedHitRing = computed<string>(() => {
  const explicit = typeof props.hitRing === 'string' ? props.hitRing.trim() : ''
  if (explicit) {
    return explicit
  }
  const shorted = normalizedSteps.value.find((step) => step.status === 'SHORT_CIRCUITED')
  return shorted ? shorted.ring : ''
})

const derivedErrorCode = computed(() =>
  typeof props.errorCode === 'string' ? props.errorCode.trim() : '',
)

const cells = computed<RingCell[]>(() =>
  normalizedSteps.value.map((step) => {
    const status = typeof step.status === 'string' ? step.status : 'NOT_EXECUTED'
    let statusClass = 'status-unknown'
    if (status === 'PASSED') {
      statusClass = 'status-passed'
    } else if (status === 'SHORT_CIRCUITED') {
      statusClass = 'status-short-circuited'
    } else if (status === 'NOT_EXECUTED') {
      statusClass = 'status-not-executed'
    }
    const isHit = derivedHitRing.value !== '' && step.ring === derivedHitRing.value
    return {
      ...step,
      statusLabel: ringStatusLabel(status),
      statusClass,
      isHit,
    }
  }),
)

const executedCount = computed(
  () => cells.value.filter((cell) => cell.status !== 'NOT_EXECUTED').length,
)

const hitRingText = computed(() => (derivedHitRing.value ? ringLabelOf(derivedHitRing.value) : ''))

const summaryText = computed(() => {
  if (derivedHitRing.value) {
    return `命中 ${hitRingText.value}`
  }
  return `已执行 ${executedCount.value}/${cells.value.length} 环`
})
</script>

<template>
  <section class="ring-flow" :class="{ 'is-compact': compact }">
    <header class="ring-header">
      <span v-if="title" class="ring-title">{{ title }}</span>
      <span class="ring-summary" :class="{ 'is-hit': derivedHitRing !== '' }">{{ summaryText }}</span>
      <slot name="extra" />
    </header>

    <div class="ring-steps" role="list">
      <div
        v-for="cell in cells"
        :key="cell.ring"
        class="ring-step"
        :class="[cell.statusClass, { 'is-hit': cell.isHit }]"
        role="listitem"
        :title="`${cell.ring}：${cell.description}`"
        :data-ring="cell.ring"
        :data-status="cell.status"
      >
        <span class="ring-index">{{ cell.index }}</span>
        <span class="ring-label">{{ cell.label }}</span>
        <span class="ring-status">{{ cell.statusLabel }}</span>
        <span v-if="cell.isHit" class="ring-hit-badge">命中</span>
      </div>
    </div>

    <footer class="ring-footer">
      <div class="ring-legend">
        <span class="legend-item legend-passed">通过</span>
        <span class="legend-item legend-short-circuited">短路</span>
        <span class="legend-item legend-not-executed">未执行</span>
      </div>
      <div v-if="derivedHitRing || derivedErrorCode" class="ring-hit-detail">
        <span v-if="derivedHitRing" class="ring-hit-ring">命中环：{{ hitRingText }}</span>
        <StatusTag v-if="derivedErrorCode" :status="derivedErrorCode" tone="danger" size="sm" />
      </div>
    </footer>
  </section>
</template>

<style scoped>
.ring-flow {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 14px 16px;
  border: 1px solid var(--harness-border);
  border-radius: var(--harness-radius);
  background: var(--harness-surface);
}

.is-compact {
  gap: 8px;
  padding: 10px 12px;
}

.ring-header {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.ring-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--harness-text);
}

.ring-summary {
  padding: 2px 8px;
  border: 1px solid var(--harness-border);
  border-radius: 999px;
  background: #f8fafc;
  color: var(--harness-text-muted);
  font-size: 12px;
  line-height: 1.5;
}

.ring-summary.is-hit {
  border-color: #fecaca;
  background: #fef2f2;
  color: #b91c1c;
}

.ring-steps {
  display: flex;
  flex-wrap: wrap;
  gap: 20px 24px;
  padding: 4px 2px;
}

.ring-step {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  flex: 1 1 108px;
  min-width: 98px;
  padding: 8px 6px;
  border: 1px solid var(--harness-border);
  border-radius: 8px;
  background: #f8fafc;
  color: var(--harness-text-muted);
  text-align: center;
}

.ring-step:not(:last-child)::after {
  content: '→';
  position: absolute;
  right: -19px;
  top: 50%;
  transform: translateY(-50%);
  color: #9aa4b5;
  font-size: 13px;
  line-height: 1;
}

.ring-index {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  border-radius: 50%;
  background: #cbd5e1;
  color: #475569;
  font-size: 11px;
  font-weight: 600;
  line-height: 1;
}

.ring-label {
  font-size: 12px;
  font-weight: 600;
  color: inherit;
  word-break: break-word;
}

.ring-status {
  font-size: 11px;
  line-height: 1.4;
}

.ring-step.status-passed {
  border-color: #86efac;
  background: #f0fdf4;
  color: #166534;
}

.ring-step.status-passed .ring-index {
  background: var(--harness-success);
  color: #ffffff;
}

.ring-step.status-short-circuited {
  border-color: #f87171;
  background: #fef2f2;
  color: #991b1b;
}

.ring-step.status-short-circuited .ring-index {
  background: var(--harness-danger);
  color: #ffffff;
}

.ring-step.status-not-executed {
  border-style: dashed;
  background: #f8fafc;
  color: #7c8698;
}

.ring-step.status-unknown {
  border-color: #fde68a;
  background: #fffbeb;
  color: #b45309;
}

.ring-step.status-unknown .ring-index {
  background: var(--harness-warning);
  color: #ffffff;
}

.ring-step.is-hit {
  border-color: var(--harness-danger);
  box-shadow: 0 0 0 2px rgba(220, 38, 38, 0.22);
}

.ring-hit-badge {
  position: absolute;
  top: -8px;
  right: -6px;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--harness-danger);
  color: #ffffff;
  font-size: 10px;
  line-height: 1.5;
  white-space: nowrap;
}

.ring-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
}

.ring-legend {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  font-size: 11px;
  color: var(--harness-text-muted);
}

.legend-item {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.legend-item::before {
  content: '';
  width: 9px;
  height: 9px;
  border-radius: 2px;
  border: 1px solid transparent;
}

.legend-passed::before {
  border-color: #86efac;
  background: #f0fdf4;
}

.legend-short-circuited::before {
  border-color: #f87171;
  background: #fef2f2;
}

.legend-not-executed::before {
  border: 1px dashed var(--harness-border);
  background: #f8fafc;
}

.ring-hit-detail {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 12px;
  color: var(--harness-text);
}

.ring-hit-ring {
  font-weight: 600;
  color: #b91c1c;
}

.is-compact .ring-steps {
  gap: 16px 20px;
}

.is-compact .ring-step {
  padding: 6px 4px;
  min-width: 88px;
}

.is-compact .ring-step:not(:last-child)::after {
  right: -17px;
  font-size: 11px;
}

.is-compact .ring-label {
  font-size: 11px;
}
</style>
