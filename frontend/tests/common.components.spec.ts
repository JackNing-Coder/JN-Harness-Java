import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { h, nextTick } from 'vue'
import StatePanel from '../src/components/common/StatePanel.vue'
import JsonViewer from '../src/components/common/JsonViewer.vue'
import KeyValueList from '../src/components/common/KeyValueList.vue'
import StatusTag from '../src/components/common/StatusTag.vue'
import EChart from '../src/components/common/EChart.vue'
import EventTimeline from '../src/components/common/EventTimeline.vue'
import RingFlow from '../src/components/common/RingFlow.vue'
import { HarnessApiError } from '../src/api/http'
import {
  formatInlineValue,
  formatJsonValue,
  normalizeRingTrace,
  resolveEntryTone,
  resolveStatusTone,
  type TimelineEntry,
} from '../src/components/common/types'

const echartsMock = vi.hoisted(() => {
  const chart = {
    setOption: vi.fn(),
    on: vi.fn(),
    clear: vi.fn(),
    resize: vi.fn(),
    dispose: vi.fn(),
  }
  return {
    chart,
    use: vi.fn(),
    init: vi.fn(() => chart),
  }
})

vi.mock('echarts/core', () => ({
  use: echartsMock.use,
  init: echartsMock.init,
}))

describe('common/types 辅助函数', () => {
  it('状态色调映射覆盖常见域状态并回退 neutral', () => {
    expect(resolveStatusTone('COMPLETED')).toBe('success')
    expect(resolveStatusTone('passed')).toBe('success')
    expect(resolveStatusTone('SHORT-CIRCUITED')).toBe('danger')
    expect(resolveStatusTone('PENDING')).toBe('warning')
    expect(resolveStatusTone('RUNNING')).toBe('info')
    expect(resolveStatusTone('NOT_EXECUTED')).toBe('neutral')
    expect(resolveStatusTone('')).toBe('neutral')
    expect(resolveStatusTone(null)).toBe('neutral')
    expect(resolveEntryTone({ type: 'run.failed' })).toBe('danger')
    expect(resolveEntryTone({ type: 'tool.call', status: 'PENDING' })).toBe('warning')
    expect(resolveEntryTone({ type: 'custom.event' })).toBe('neutral')
  })

  it('JSON 与行内文本格式化', () => {
    expect(formatJsonValue({ a: 1 }, 2)).toBe('{\n  "a": 1\n}')
    expect(formatJsonValue('原文')).toBe('原文')
    expect(formatJsonValue(undefined)).toBe('undefined')
    expect(formatInlineValue(null)).toBe('—')
    expect(formatInlineValue('  ')).toBe('—')
    expect(formatInlineValue(0)).toBe('0')
    expect(formatInlineValue({ x: 1 })).toBe('{"x":1}')
  })

  it('normalizeRingTrace 补齐规范八环顺序并追加未知环', () => {
    const normalized = normalizeRingTrace([
      { ring: '2:registration', status: 'short_circuited' },
      { ring: '1:blacklist', status: 'passed' },
      { ring: '9:custom', status: 'PASSED' },
    ])
    expect(normalized).toHaveLength(9)
    expect(normalized[0].ring).toBe('1:blacklist')
    expect(normalized[0].status).toBe('PASSED')
    expect(normalized[1].status).toBe('SHORT_CIRCUITED')
    expect(normalized[2].status).toBe('NOT_EXECUTED')
    expect(normalized[7].ring).toBe('8:approval')
    expect(normalized[8].ring).toBe('9:custom')
    expect(normalized[8].label).toBe('扩展环')
  })
})

describe('StatePanel', () => {
  it('加载态优先展示且不渲染默认插槽', () => {
    const wrapper = mount(StatePanel, {
      props: { loading: true },
      slots: { default: () => h('div', { class: 'content' }, '内容') },
    })
    expect(wrapper.find('.state-loading').exists()).toBe(true)
    expect(wrapper.text()).toContain('加载中…')
    expect(wrapper.find('.content').exists()).toBe(false)
  })

  it('错误态展示 errorCode/message/traceId 并触发重试', async () => {
    const error = new HarnessApiError({
      status: 500,
      code: 500,
      errorCode: 'INTERNAL_ERROR',
      message: '后端异常',
      traceId: 'trace-1',
    })
    const wrapper = mount(StatePanel, { props: { error, errorTitle: '加载失败' } })
    expect(wrapper.find('.state-error').exists()).toBe(true)
    expect(wrapper.find('.state-error-code').text()).toBe('INTERNAL_ERROR')
    expect(wrapper.find('.state-error-message').text()).toBe('后端异常')
    expect(wrapper.find('.state-error-trace').text()).toContain('traceId: trace-1')
    await wrapper.find('.state-retry-button').trigger('click')
    expect(wrapper.emitted('retry')).toHaveLength(1)
  })

  it('字符串错误与隐藏重试按钮', () => {
    const wrapper = mount(StatePanel, { props: { error: '网络异常', showRetry: false } })
    expect(wrapper.find('.state-error-message').text()).toBe('网络异常')
    expect(wrapper.find('.state-error-code').exists()).toBe(false)
    expect(wrapper.find('.state-retry-button').exists()).toBe(false)
  })

  it('空态与正常内容态', () => {
    const emptyWrapper = mount(StatePanel, { props: { empty: true, emptyText: '暂无任务' } })
    expect(emptyWrapper.find('.state-empty').text()).toContain('暂无任务')
    const contentWrapper = mount(StatePanel, {
      slots: { default: () => h('div', { class: 'content' }, '内容') },
    })
    expect(contentWrapper.find('.content').text()).toBe('内容')
  })
})

describe('StatusTag', () => {
  it('按状态推断色调并支持覆盖 label/tone/size', () => {
    const success = mount(StatusTag, { props: { status: 'COMPLETED' } })
    expect(success.classes()).toContain('tone-success')
    expect(success.text()).toBe('COMPLETED')
    const danger = mount(StatusTag, { props: { status: 'SHORT_CIRCUITED', label: '拦截', size: 'sm' } })
    expect(danger.classes()).toContain('tone-danger')
    expect(danger.classes()).toContain('size-sm')
    expect(danger.text()).toBe('拦截')
    const neutral = mount(StatusTag, { props: { status: 'WHATEVER' } })
    expect(neutral.classes()).toContain('tone-neutral')
    const overridden = mount(StatusTag, { props: { status: 'COMPLETED', tone: 'warning' } })
    expect(overridden.classes()).toContain('tone-warning')
  })
})

describe('KeyValueList', () => {
  it('展示空值破折号、对象 JSON 与 record 模式', () => {
    const wrapper = mount(KeyValueList, {
      props: {
        items: [
          { label: '租户', value: 'demo-tenant' },
          { label: '空值', value: null },
          { label: '空白', value: '   ' },
          { label: '计数', value: 0 },
          { label: '对象', value: { a: 1 } },
        ],
      },
    })
    const values = wrapper.findAll('.kv-value').map((node) => node.text())
    expect(values).toEqual(['demo-tenant', '—', '—', '0', '{"a":1}'])
    const recordWrapper = mount(KeyValueList, { props: { record: { status: 'ACTIVE', id: 'x' } } })
    expect(recordWrapper.findAll('.kv-label').map((node) => node.text())).toEqual(['status', 'id'])
    const emptyWrapper = mount(KeyValueList, { props: { items: [] } })
    expect(emptyWrapper.find('.kv-empty').text()).toBe('暂无字段')
  })
})

describe('JsonViewer', () => {
  const originalClipboard = Object.getOwnPropertyDescriptor(navigator, 'clipboard')

  afterEach(() => {
    if (originalClipboard) {
      Object.defineProperty(navigator, 'clipboard', originalClipboard)
    } else {
      Reflect.deleteProperty(navigator, 'clipboard')
    }
  })

  it('格式化展示 JSON 并支持复制成功反馈', async () => {
    const writeText = vi.fn(async () => undefined)
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText },
      configurable: true,
    })
    const wrapper = mount(JsonViewer, { props: { value: { b: 2, a: [1] }, title: '原始载荷' } })
    expect(wrapper.find('.json-title').text()).toBe('原始载荷')
    expect(wrapper.find('code').text()).toBe('{\n  "b": 2,\n  "a": [\n    1\n  ]\n}')
    await wrapper.find('.json-copy').trigger('click')
    await flushPromises()
    expect(writeText).toHaveBeenCalledTimes(1)
    expect(wrapper.find('.json-copy').text()).toBe('已复制')
  })

  it('剪贴板不可用时展示复制失败且 copyable=false 隐藏按钮', async () => {
    Object.defineProperty(navigator, 'clipboard', { value: undefined, configurable: true })
    const wrapper = mount(JsonViewer, { props: { value: 'plain text' } })
    expect(wrapper.find('code').text()).toBe('plain text')
    await wrapper.find('.json-copy').trigger('click')
    await flushPromises()
    expect(wrapper.find('.json-copy').text()).toBe('复制失败')
    const noCopy = mount(JsonViewer, { props: { value: 1, copyable: false } })
    expect(noCopy.find('.json-copy').exists()).toBe(false)
  })
})

describe('EventTimeline', () => {
  const entries: TimelineEntry[] = [
    { id: 'e1', seq: 1, type: 'run.started', timestamp: '2026-12-20T10:00:00Z', title: '开始执行', description: '输入已接收' },
    { id: 'e2', seq: 2, type: 'tool.call', status: 'PENDING', payload: { tool: 'search', args: { q: 'x' } } },
    { id: 'e3', seq: 4, type: 'run.failed', status: 'FAILED', meta: 'executionId=exec-1' },
  ]

  it('渲染条目并在序号缺口处插入提示', () => {
    const wrapper = mount(EventTimeline, { props: { entries, title: '事件流' } })
    expect(wrapper.find('.timeline-title').text()).toBe('事件流')
    expect(wrapper.findAll('.timeline-item')).toHaveLength(3)
    expect(wrapper.findAll('.timeline-gap')).toHaveLength(1)
    expect(wrapper.find('.timeline-gap').text()).toContain('#2 → #4')
    expect(wrapper.find('.timeline-gap').text()).toContain('缺失 1 条')
    expect(wrapper.text()).toContain('tool.call')
    expect(wrapper.text()).toContain('executionId=exec-1')
    expect(wrapper.find('.timeline-item.tone-danger').exists()).toBe(true)
    expect(wrapper.find('.timeline-payload').exists()).toBe(true)
    expect(wrapper.find('.timeline-seq').text()).toBe('#1')
  })

  it('可关闭缺口提示与载荷折叠', () => {
    const wrapper = mount(EventTimeline, {
      props: { entries, highlightGaps: false, showPayload: false },
    })
    expect(wrapper.find('.timeline-gap').exists()).toBe(false)
    expect(wrapper.find('.timeline-payload').exists()).toBe(false)
  })

  it('空态与加载态', () => {
    const emptyWrapper = mount(EventTimeline, { props: { entries: [], emptyText: '暂无事件流' } })
    expect(emptyWrapper.find('.timeline-state').text()).toBe('暂无事件流')
    const loadingWrapper = mount(EventTimeline, { props: { entries: [], loading: true } })
    expect(loadingWrapper.find('.timeline-state').text()).toBe('事件加载中…')
  })
})

describe('RingFlow', () => {
  it('规范八环三态渲染并高亮命中环与 errorCode', () => {
    const wrapper = mount(RingFlow, {
      props: {
        steps: [
          { ring: '1:blacklist', status: 'PASSED' },
          { ring: '2:registration', status: 'SHORT_CIRCUITED' },
        ],
        hitRing: '2:registration',
        errorCode: 'TOOL_L3_FORBIDDEN',
      },
    })
    const cells = wrapper.findAll('.ring-step')
    expect(cells).toHaveLength(8)
    expect(cells[0].classes()).toContain('status-passed')
    expect(cells[1].classes()).toContain('status-short-circuited')
    expect(cells[1].classes()).toContain('is-hit')
    expect(cells[1].find('.ring-hit-badge').text()).toBe('命中')
    for (let index = 2; index < 8; index += 1) {
      expect(cells[index].classes()).toContain('status-not-executed')
      expect(cells[index].attributes('data-status')).toBe('NOT_EXECUTED')
    }
    expect(wrapper.text()).toContain('TOOL_L3_FORBIDDEN')
    expect(wrapper.find('.ring-hit-ring').text()).toContain('2:registration（注册与指纹）')
    expect(wrapper.find('.ring-summary').text()).toContain('命中')
  })

  it('未显式传入 hitRing 时推断首个短路环', () => {
    const wrapper = mount(RingFlow, {
      props: {
        steps: [
          { ring: '1:blacklist', status: 'PASSED' },
          { ring: '3:role-risk', status: 'SHORT_CIRCUITED' },
        ],
      },
    })
    const hit = wrapper.find('.ring-step.is-hit')
    expect(hit.exists()).toBe(true)
    expect(hit.attributes('data-ring')).toBe('3:role-risk')
  })

  it('空步骤时全部为未执行', () => {
    const wrapper = mount(RingFlow)
    expect(wrapper.findAll('.ring-step.status-not-executed')).toHaveLength(8)
    expect(wrapper.find('.ring-summary').text()).toBe('已执行 0/8 环')
  })
})

describe('EChart', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    echartsMock.init.mockImplementation(() => echartsMock.chart)
  })

  it('初始化、应用 option、响应窗口 resize 并在卸载时 dispose', async () => {
    const option = { series: [{ type: 'line', data: [1, 2] }] }
    const wrapper = mount(EChart, {
      props: { option, height: 240 },
      attrs: { style: 'width: 400px' },
    })
    expect(echartsMock.init).toHaveBeenCalledTimes(1)
    expect(echartsMock.chart.setOption).toHaveBeenCalledWith(option, { notMerge: true })
    expect(wrapper.find('.echart').attributes('style')).toContain('height: 240px')

    await wrapper.setProps({ option: { series: [{ type: 'bar', data: [3] }] } })
    await nextTick()
    expect(echartsMock.chart.setOption).toHaveBeenCalledTimes(2)

    window.dispatchEvent(new Event('resize'))
    expect(echartsMock.chart.resize).toHaveBeenCalledTimes(1)

    const clickHandler = echartsMock.chart.on.mock.calls.find(([name]) => name === 'click')?.[1] as
      | ((params: unknown) => void)
      | undefined
    expect(typeof clickHandler).toBe('function')
    clickHandler?.({ dataIndex: 0 })
    expect(wrapper.emitted('chart-click')?.[0]).toEqual([{ dataIndex: 0 }])

    wrapper.unmount()
    expect(echartsMock.chart.dispose).toHaveBeenCalledTimes(1)

    window.dispatchEvent(new Event('resize'))
    expect(echartsMock.chart.resize).toHaveBeenCalledTimes(1)
  })

  it('空数据与加载态覆盖层展示，空态清空图表', async () => {
    const wrapper = mount(EChart, {
      props: { option: { series: [] }, empty: true, emptyText: '暂无指标' },
    })
    expect(wrapper.find('.echart-overlay').text()).toBe('暂无指标')
    expect(echartsMock.chart.clear).toHaveBeenCalledTimes(1)

    await wrapper.setProps({ loading: true, empty: false })
    expect(wrapper.find('.echart-overlay').text()).toContain('图表加载中…')
    expect(echartsMock.chart.setOption).toHaveBeenCalledTimes(1)
  })
})
