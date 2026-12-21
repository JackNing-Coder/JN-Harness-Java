/**
 * 可观测域 store：Trace 列表与链路详情（含关联日志/审计）、结构化日志筛选、
 * 指标快照与时间序列、审计查询、告警规则/活动告警与手动评估结果。
 */
import { defineStore } from 'pinia'
import { ref } from 'vue'
import {
  evaluateObservabilityAlerts,
  getMetricsSnapshot,
  getMetricsTimeseries,
  getObservabilityAlerts,
  getObservabilityTrace,
  listAuditLogs,
  listObservabilityLogs,
  listObservabilityTraces,
  type AuditLogsQuery,
  type MetricsRangeQuery,
  type MetricsTimeseriesQuery,
  type ObservabilityLogsQuery,
  type ObservabilityTracesQuery,
} from '../api/console'
import type { ApiCallOptions } from '../api/http'
import type {
  ObservabilityAlertEvaluationDto,
  ObservabilityAlertsDto,
  ObservabilityAuditDto,
  ObservabilityLogDto,
  ObservabilityMetricSnapshotDto,
  ObservabilityMetricTimeseriesDto,
  ObservabilityTraceDetailDto,
  ObservabilityTraceSummaryDto,
} from '../api/types'
import { combineRequestStates, createRequestState, runTracked } from './helpers'

export const useObservabilityStore = defineStore('observability', () => {
  const traces = ref<ObservabilityTraceSummaryDto[]>([])
  const traceQuery = ref<ObservabilityTracesQuery>({})
  const selectedTraceId = ref<string | null>(null)
  const traceDetail = ref<ObservabilityTraceDetailDto | null>(null)

  const logs = ref<ObservabilityLogDto[]>([])
  const logQuery = ref<ObservabilityLogsQuery>({})

  const metricSnapshot = ref<ObservabilityMetricSnapshotDto | null>(null)
  const metricTimeseries = ref<ObservabilityMetricTimeseriesDto | null>(null)
  const metricQuery = ref<MetricsTimeseriesQuery>({})

  const audits = ref<ObservabilityAuditDto[]>([])
  const auditQuery = ref<AuditLogsQuery>({})

  const alerts = ref<ObservabilityAlertsDto | null>(null)
  const lastAlertEvaluation = ref<ObservabilityAlertEvaluationDto | null>(null)

  const tracesState = createRequestState()
  const traceDetailState = createRequestState()
  const logsState = createRequestState()
  const snapshotState = createRequestState()
  const timeseriesState = createRequestState()
  const auditsState = createRequestState()
  const alertsState = createRequestState()
  const evaluateAlertsState = createRequestState()
  const combined = combineRequestStates([
    tracesState,
    traceDetailState,
    logsState,
    snapshotState,
    timeseriesState,
    auditsState,
    alertsState,
    evaluateAlertsState,
  ])

  function loadTraces(query?: ObservabilityTracesQuery, options?: ApiCallOptions) {
    if (query !== undefined) {
      traceQuery.value = { ...query }
    }
    return runTracked(
      tracesState,
      () => listObservabilityTraces(traceQuery.value, options),
      (data) => {
        traces.value = data.items
      },
    )
  }

  async function loadTraceDetail(traceId: string, options?: ApiCallOptions) {
    const id = traceId.trim()
    if (!id) {
      return undefined
    }
    return runTracked(
      traceDetailState,
      () => getObservabilityTrace(id, options),
      (data) => {
        selectedTraceId.value = id
        traceDetail.value = data
      },
    )
  }

  function clearSelectedTrace(): void {
    selectedTraceId.value = null
    traceDetail.value = null
  }

  function loadLogs(query?: ObservabilityLogsQuery, options?: ApiCallOptions) {
    if (query !== undefined) {
      logQuery.value = { ...query }
    }
    return runTracked(logsState, () => listObservabilityLogs(logQuery.value, options), (data) => {
      logs.value = data.items
    })
  }

  /** 合并指标查询条件（from/to/bucketMs），未提供的字段保持原值。 */
  function setMetricQuery(patch: MetricsTimeseriesQuery): void {
    const next: MetricsTimeseriesQuery = { ...metricQuery.value }
    if (patch.from !== undefined) {
      next.from = patch.from
    }
    if (patch.to !== undefined) {
      next.to = patch.to
    }
    if (patch.bucketMs !== undefined) {
      next.bucketMs = patch.bucketMs
    }
    metricQuery.value = next
  }

  function loadMetricSnapshot(query?: MetricsRangeQuery, options?: ApiCallOptions) {
    const effective: MetricsRangeQuery =
      query ?? { from: metricQuery.value.from, to: metricQuery.value.to }
    return runTracked(snapshotState, () => getMetricsSnapshot(effective, options), (data) => {
      metricSnapshot.value = data
    })
  }

  function loadMetricTimeseries(query?: MetricsTimeseriesQuery, options?: ApiCallOptions) {
    if (query !== undefined) {
      metricQuery.value = { ...query }
    }
    return runTracked(
      timeseriesState,
      () => getMetricsTimeseries(metricQuery.value, options),
      (data) => {
        metricTimeseries.value = data
      },
    )
  }

  /** 同时刷新指标快照与时间序列（共用 metricQuery 的 from/to/bucketMs）。 */
  async function loadMetrics(query?: MetricsTimeseriesQuery, options?: ApiCallOptions) {
    if (query !== undefined) {
      metricQuery.value = { ...query }
    }
    const range: MetricsRangeQuery = { from: metricQuery.value.from, to: metricQuery.value.to }
    await Promise.all([
      loadMetricSnapshot(range, options),
      loadMetricTimeseries(undefined, options),
    ])
  }

  function loadAudits(query?: AuditLogsQuery, options?: ApiCallOptions) {
    if (query !== undefined) {
      auditQuery.value = { ...query }
    }
    return runTracked(auditsState, () => listAuditLogs(auditQuery.value, options), (data) => {
      audits.value = data.items
    })
  }

  function loadAlerts(options?: ApiCallOptions) {
    return runTracked(alertsState, () => getObservabilityAlerts(options), (data) => {
      alerts.value = data
    })
  }

  async function evaluateAlerts(query?: MetricsRangeQuery, options?: ApiCallOptions) {
    const effective: MetricsRangeQuery =
      query ?? { from: metricQuery.value.from, to: metricQuery.value.to }
    const result = await runTracked(
      evaluateAlertsState,
      () => evaluateObservabilityAlerts(effective, options),
      (data) => {
        lastAlertEvaluation.value = data
      },
    )
    if (result) {
      await loadAlerts()
    }
    return result
  }

  function reset(): void {
    for (const state of [
      tracesState,
      traceDetailState,
      logsState,
      snapshotState,
      timeseriesState,
      auditsState,
      alertsState,
      evaluateAlertsState,
    ]) {
      state.reset()
    }
    traces.value = []
    traceQuery.value = {}
    selectedTraceId.value = null
    traceDetail.value = null
    logs.value = []
    logQuery.value = {}
    metricSnapshot.value = null
    metricTimeseries.value = null
    metricQuery.value = {}
    audits.value = []
    auditQuery.value = {}
    alerts.value = null
    lastAlertEvaluation.value = null
  }

  return {
    traces,
    traceQuery,
    selectedTraceId,
    traceDetail,
    logs,
    logQuery,
    metricSnapshot,
    metricTimeseries,
    metricQuery,
    audits,
    auditQuery,
    alerts,
    lastAlertEvaluation,
    tracesLoading: tracesState.loading,
    tracesError: tracesState.error,
    traceDetailLoading: traceDetailState.loading,
    traceDetailError: traceDetailState.error,
    logsLoading: logsState.loading,
    logsError: logsState.error,
    snapshotLoading: snapshotState.loading,
    snapshotError: snapshotState.error,
    timeseriesLoading: timeseriesState.loading,
    timeseriesError: timeseriesState.error,
    auditsLoading: auditsState.loading,
    auditsError: auditsState.error,
    alertsLoading: alertsState.loading,
    alertsError: alertsState.error,
    evaluateAlertsLoading: evaluateAlertsState.loading,
    evaluateAlertsError: evaluateAlertsState.error,
    loading: combined.loading,
    error: combined.error,
    lastSeq: combined.lastSeq,
    loadTraces,
    loadTraceDetail,
    clearSelectedTrace,
    loadLogs,
    setMetricQuery,
    loadMetricSnapshot,
    loadMetricTimeseries,
    loadMetrics,
    loadAudits,
    loadAlerts,
    evaluateAlerts,
    reset,
  }
})
