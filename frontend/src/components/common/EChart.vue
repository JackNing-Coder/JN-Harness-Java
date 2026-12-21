<script setup lang="ts">
/**
 * ECharts 封装：按需注册图表与组件（Graph/Line/Bar/Pie、Dataset/Grid/Legend/Title/Tooltip、Canvas 渲染器），
 * 监听 option 深度变化并同步 setOption；通过 ResizeObserver 与 window resize 自适应容器尺寸，
 * 卸载时移除监听并 dispose 实例；加载中、空数据与初始化失败以覆盖层展示。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart, GraphChart, LineChart, PieChart } from 'echarts/charts'
import {
  DatasetComponent,
  GridComponent,
  LegendComponent,
  TitleComponent,
  TooltipComponent,
} from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import type { EChartsCoreOption, EChartsType } from 'echarts/core'

echarts.use([
  BarChart,
  GraphChart,
  LineChart,
  PieChart,
  DatasetComponent,
  GridComponent,
  LegendComponent,
  TitleComponent,
  TooltipComponent,
  CanvasRenderer,
])

interface Props {
  option: EChartsCoreOption
  height?: string | number
  loading?: boolean
  empty?: boolean
  loadingText?: string
  emptyText?: string
}

const props = withDefaults(defineProps<Props>(), {
  height: 320,
  loading: false,
  empty: false,
  loadingText: '图表加载中…',
  emptyText: '暂无图表数据',
})

const emit = defineEmits<{ (event: 'chart-click', params: unknown): void }>()

const containerRef = ref<HTMLDivElement | null>(null)
const initFailed = ref(false)
let chart: EChartsType | null = null
let resizeObserver: ResizeObserver | null = null

const heightStyle = computed(() => {
  const height = props.height
  if (height === undefined || height === null || height === '') {
    return '320px'
  }
  return typeof height === 'number' ? `${height}px` : height
})

function handleChartClick(params: unknown): void {
  emit('chart-click', params)
}

function applyOption(): void {
  if (!chart) {
    return
  }
  try {
    chart.setOption(props.option, { notMerge: true })
  } catch {
    // 选项结构异常时不阻塞界面，保留已有渲染内容
  }
}

function clearChart(): void {
  if (!chart) {
    return
  }
  try {
    chart.clear()
  } catch {
    // 忽略清理失败
  }
}

function handleResize(): void {
  if (!chart) {
    return
  }
  try {
    chart.resize()
  } catch {
    // 忽略尺寸调整失败
  }
}

function mountChart(): void {
  const el = containerRef.value
  if (!el) {
    return
  }
  try {
    chart = echarts.init(el)
  } catch {
    chart = null
    initFailed.value = true
    return
  }
  initFailed.value = false
  chart.on('click', handleChartClick)
  if (props.empty) {
    clearChart()
  } else {
    applyOption()
  }
}

function setupObservers(): void {
  const el = containerRef.value
  if (!el) {
    return
  }
  if (typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => handleResize())
    resizeObserver.observe(el)
  }
  if (typeof window !== 'undefined') {
    window.addEventListener('resize', handleResize)
  }
}

onMounted(() => {
  mountChart()
  setupObservers()
})

watch(
  () => props.option,
  () => {
    if (chart && !props.empty) {
      applyOption()
    }
  },
  { deep: true },
)

watch(
  () => props.empty,
  (isEmpty) => {
    if (!chart) {
      return
    }
    if (isEmpty) {
      clearChart()
    } else {
      applyOption()
    }
  },
)

onBeforeUnmount(() => {
  if (resizeObserver) {
    resizeObserver.disconnect()
    resizeObserver = null
  }
  if (typeof window !== 'undefined') {
    window.removeEventListener('resize', handleResize)
  }
  if (chart) {
    try {
      chart.dispose()
    } catch {
      // 忽略释放失败
    }
    chart = null
  }
})

defineExpose({
  getInstance: () => chart,
  resize: handleResize,
})
</script>

<template>
  <div class="echart" :style="{ height: heightStyle }">
    <div ref="containerRef" class="echart-canvas"></div>
    <div v-if="loading" class="echart-overlay" role="status" aria-live="polite">
      <span class="echart-spinner" aria-hidden="true"></span>
      <span>{{ loadingText }}</span>
    </div>
    <div v-else-if="initFailed" class="echart-overlay">图表渲染不可用</div>
    <div v-else-if="empty" class="echart-overlay">{{ emptyText }}</div>
  </div>
</template>

<style scoped>
.echart {
  position: relative;
  width: 100%;
  min-height: 120px;
}

.echart-canvas {
  width: 100%;
  height: 100%;
}

.echart-overlay {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  border: 1px dashed var(--harness-border);
  border-radius: var(--harness-radius);
  background: rgba(255, 255, 255, 0.9);
  color: var(--harness-text-muted);
  font-size: 13px;
}

.echart-spinner {
  width: 14px;
  height: 14px;
  border: 2px solid var(--harness-border);
  border-top-color: var(--harness-primary);
  border-radius: 50%;
  animation: echart-spin 0.8s linear infinite;
}

@keyframes echart-spin {
  to {
    transform: rotate(360deg);
  }
}
</style>
