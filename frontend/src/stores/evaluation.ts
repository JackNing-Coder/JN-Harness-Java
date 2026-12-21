/**
 * 质量评测域 store：概览、数据集、RAG/Agent 任务与报告、基线、历史趋势、
 * 回归映射与变更回归触发结果；任务支持单条刷新以配合 RUNNING 轮询。
 */
import { defineStore } from 'pinia'
import { ref } from 'vue'
import {
  createEvaluationDataset,
  createEvaluationTask,
  createRegressionMapping,
  getEvaluationBaseline,
  getEvaluationChange,
  getEvaluationOverview,
  getEvaluationTask,
  getEvaluationTaskReport,
  getEvaluationTrends,
  listEvaluationDatasets,
  listEvaluationTasks,
  listRegressionMappings,
  rerunEvaluationTask,
  triggerRegression as requestTriggerRegression,
  type EvaluationTaskQuery,
  type EvaluationTrendQuery,
} from '../api/console'
import type { ApiCallOptions } from '../api/http'
import type {
  EvaluationBaselineDto,
  EvaluationChangeDto,
  EvaluationDatasetCreateRequest,
  EvaluationDatasetDto,
  EvaluationOverviewDto,
  EvaluationReportDto,
  EvaluationTaskCreateRequest,
  EvaluationTaskDto,
  EvaluationTrendsDto,
  RegressionMappingCreateRequest,
  RegressionMappingDto,
  RegressionTriggerRequest,
  RegressionTriggerResultDto,
} from '../api/types'
import { combineRequestStates, createRequestState, runTracked, upsertByKey } from './helpers'

export const useEvaluationStore = defineStore('evaluation', () => {
  const overview = ref<EvaluationOverviewDto | null>(null)
  const datasets = ref<EvaluationDatasetDto[]>([])
  const tasks = ref<EvaluationTaskDto[]>([])
  const taskQuery = ref<EvaluationTaskQuery>({})
  const selectedTaskId = ref<string | null>(null)
  const selectedTask = ref<EvaluationTaskDto | null>(null)
  const taskReport = ref<EvaluationReportDto | null>(null)
  const baseline = ref<EvaluationBaselineDto | null>(null)
  const trends = ref<EvaluationTrendsDto | null>(null)
  const trendQuery = ref<EvaluationTrendQuery>({})
  const regressionMappings = ref<RegressionMappingDto[]>([])
  const lastRegression = ref<RegressionTriggerResultDto | null>(null)
  const lastChange = ref<EvaluationChangeDto | null>(null)

  const overviewState = createRequestState()
  const datasetsState = createRequestState()
  const tasksState = createRequestState()
  const taskState = createRequestState()
  const reportState = createRequestState()
  const rerunState = createRequestState()
  const baselineState = createRequestState()
  const trendsState = createRequestState()
  const mappingsState = createRequestState()
  const createDatasetState = createRequestState()
  const createTaskState = createRequestState()
  const createMappingState = createRequestState()
  const triggerState = createRequestState()
  const changeState = createRequestState()
  const combined = combineRequestStates([
    overviewState,
    datasetsState,
    tasksState,
    taskState,
    reportState,
    rerunState,
    baselineState,
    trendsState,
    mappingsState,
    createDatasetState,
    createTaskState,
    createMappingState,
    triggerState,
    changeState,
  ])

  function loadOverview(options?: ApiCallOptions) {
    return runTracked(overviewState, () => getEvaluationOverview(options), (data) => {
      overview.value = data
    })
  }

  function loadDatasets(options?: ApiCallOptions) {
    return runTracked(datasetsState, () => listEvaluationDatasets(options), (data) => {
      datasets.value = data.items
    })
  }

  async function createDataset(request: EvaluationDatasetCreateRequest, options?: ApiCallOptions) {
    const result = await runTracked(
      createDatasetState,
      () => createEvaluationDataset(request, options),
      (data) => {
        datasets.value = upsertByKey(datasets.value, data, (item) => item.datasetId)
      },
    )
    if (result) {
      await loadOverview()
    }
    return result
  }

  function loadTasks(query?: EvaluationTaskQuery, options?: ApiCallOptions) {
    if (query !== undefined) {
      taskQuery.value = { ...query }
    }
    return runTracked(tasksState, () => listEvaluationTasks(taskQuery.value, options), (data) => {
      tasks.value = data.items
    })
  }

  async function createTask(request: EvaluationTaskCreateRequest, options?: ApiCallOptions) {
    const result = await runTracked(
      createTaskState,
      () => createEvaluationTask(request, options),
      (data) => {
        selectedTaskId.value = data.taskId
        selectedTask.value = data
        tasks.value = upsertByKey(tasks.value, data, (item) => item.taskId)
      },
    )
    if (result) {
      await loadOverview()
    }
    return result
  }

  async function loadTask(taskId: string, options?: ApiCallOptions) {
    const id = taskId.trim()
    if (!id) {
      return undefined
    }
    return runTracked(taskState, () => getEvaluationTask(id, options), (data) => {
      selectedTaskId.value = data.taskId
      selectedTask.value = data
      tasks.value = upsertByKey(tasks.value, data, (item) => item.taskId)
    })
  }

  async function loadTaskReport(taskId: string, options?: ApiCallOptions) {
    const id = taskId.trim()
    if (!id) {
      return undefined
    }
    return runTracked(reportState, () => getEvaluationTaskReport(id, options), (data) => {
      selectedTaskId.value = data.taskId
      taskReport.value = data
    })
  }

  async function rerunTask(taskId: string, options?: ApiCallOptions) {
    const id = taskId.trim()
    if (!id) {
      return undefined
    }
    const result = await runTracked(
      rerunState,
      () => rerunEvaluationTask(id, options),
      (data) => {
        selectedTaskId.value = data.taskId
        selectedTask.value = data
        tasks.value = upsertByKey(tasks.value, data, (item) => item.taskId)
      },
    )
    if (result) {
      await loadOverview()
    }
    return result
  }

  function loadBaseline(query?: EvaluationTaskQuery, options?: ApiCallOptions) {
    return runTracked(
      baselineState,
      () => getEvaluationBaseline(query ?? taskQuery.value, options),
      (data) => {
        baseline.value = data
      },
    )
  }

  function loadTrends(query?: EvaluationTrendQuery, options?: ApiCallOptions) {
    if (query !== undefined) {
      trendQuery.value = { ...query }
    }
    return runTracked(trendsState, () => getEvaluationTrends(trendQuery.value, options), (data) => {
      trends.value = data
    })
  }

  function loadRegressionMappings(options?: ApiCallOptions) {
    return runTracked(mappingsState, () => listRegressionMappings(options), (data) => {
      regressionMappings.value = data.items
    })
  }

  function createMapping(request: RegressionMappingCreateRequest, options?: ApiCallOptions) {
    return runTracked(
      createMappingState,
      () => createRegressionMapping(request, options),
      (data) => {
        regressionMappings.value = upsertByKey(
          regressionMappings.value,
          data,
          (item) => item.mappingId,
        )
      },
    )
  }

  async function triggerRegression(request: RegressionTriggerRequest, options?: ApiCallOptions) {
    const result = await runTracked(
      triggerState,
      () => requestTriggerRegression(request, options),
      (data) => {
        lastRegression.value = data
        for (const task of data.tasks ?? []) {
          tasks.value = upsertByKey(tasks.value, task, (item) => item.taskId)
        }
      },
    )
    if (result) {
      await loadOverview()
    }
    return result
  }

  async function loadChange(changeId: string, options?: ApiCallOptions) {
    const id = changeId.trim()
    if (!id) {
      return undefined
    }
    return runTracked(changeState, () => getEvaluationChange(id, options), (data) => {
      lastChange.value = data
    })
  }

  function clearTaskSelection(): void {
    selectedTaskId.value = null
    selectedTask.value = null
    taskReport.value = null
  }

  function reset(): void {
    for (const state of [
      overviewState,
      datasetsState,
      tasksState,
      taskState,
      reportState,
      rerunState,
      baselineState,
      trendsState,
      mappingsState,
      createDatasetState,
      createTaskState,
      createMappingState,
      triggerState,
      changeState,
    ]) {
      state.reset()
    }
    overview.value = null
    datasets.value = []
    tasks.value = []
    taskQuery.value = {}
    selectedTaskId.value = null
    selectedTask.value = null
    taskReport.value = null
    baseline.value = null
    trends.value = null
    trendQuery.value = {}
    regressionMappings.value = []
    lastRegression.value = null
    lastChange.value = null
  }

  return {
    overview,
    datasets,
    tasks,
    taskQuery,
    selectedTaskId,
    selectedTask,
    taskReport,
    baseline,
    trends,
    trendQuery,
    regressionMappings,
    lastRegression,
    lastChange,
    overviewLoading: overviewState.loading,
    overviewError: overviewState.error,
    datasetsLoading: datasetsState.loading,
    datasetsError: datasetsState.error,
    tasksLoading: tasksState.loading,
    tasksError: tasksState.error,
    taskLoading: taskState.loading,
    taskError: taskState.error,
    reportLoading: reportState.loading,
    reportError: reportState.error,
    rerunLoading: rerunState.loading,
    rerunError: rerunState.error,
    baselineLoading: baselineState.loading,
    baselineError: baselineState.error,
    trendsLoading: trendsState.loading,
    trendsError: trendsState.error,
    mappingsLoading: mappingsState.loading,
    mappingsError: mappingsState.error,
    createDatasetLoading: createDatasetState.loading,
    createDatasetError: createDatasetState.error,
    createTaskLoading: createTaskState.loading,
    createTaskError: createTaskState.error,
    createMappingLoading: createMappingState.loading,
    createMappingError: createMappingState.error,
    triggerLoading: triggerState.loading,
    triggerError: triggerState.error,
    changeLoading: changeState.loading,
    changeError: changeState.error,
    loading: combined.loading,
    error: combined.error,
    lastSeq: combined.lastSeq,
    loadOverview,
    loadDatasets,
    createDataset,
    loadTasks,
    createTask,
    loadTask,
    loadTaskReport,
    rerunTask,
    loadBaseline,
    loadTrends,
    loadRegressionMappings,
    createMapping,
    triggerRegression,
    loadChange,
    clearTaskSelection,
    reset,
  }
})
