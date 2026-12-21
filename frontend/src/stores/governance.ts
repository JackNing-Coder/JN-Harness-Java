/**
 * 工具治理域 store：八环判定结果与历史、工具与策略、凭据签发/核销（明文仅保留在内存，
 * 可显式清除）、审批任务列表与状态流转操作；后发请求优先。
 */
import { defineStore } from 'pinia'
import { ref } from 'vue'
import {
  approveGovernanceApproval,
  consumeGovernanceApproval,
  consumeGovernanceCredential,
  createGovernanceApproval,
  decideGovernance,
  getGovernanceApproval,
  getGovernanceDecision,
  getGovernanceOverview,
  getGovernancePolicy,
  issueGovernanceCredential,
  listGovernanceApprovals,
  listGovernanceCredentials,
  listGovernanceDecisions,
  listGovernanceTools,
  rejectGovernanceApproval,
} from '../api/console'
import type { ApiCallOptions } from '../api/http'
import type {
  GovernanceApprovalConsumeRequest,
  GovernanceApprovalCreateRequest,
  GovernanceApprovalDecisionRequest,
  GovernanceApprovalDto,
  GovernanceCredentialConsumeRequest,
  GovernanceCredentialConsumedDto,
  GovernanceCredentialIssueRequest,
  GovernanceCredentialMetadataDto,
  GovernanceDecideRequest,
  GovernanceDecideResponse,
  GovernanceDecisionDto,
  GovernanceIssuedCredentialDto,
  GovernanceOverviewDto,
  GovernancePolicyDto,
  GovernanceToolDto,
} from '../api/types'
import { combineRequestStates, createRequestState, runTracked, upsertByKey } from './helpers'

export const useGovernanceStore = defineStore('governance', () => {
  const overview = ref<GovernanceOverviewDto | null>(null)
  const tools = ref<GovernanceToolDto[]>([])
  const policy = ref<GovernancePolicyDto | null>(null)
  const decisions = ref<GovernanceDecisionDto[]>([])
  const selectedDecision = ref<GovernanceDecisionDto | null>(null)
  const credentials = ref<GovernanceCredentialMetadataDto[]>([])
  const approvals = ref<GovernanceApprovalDto[]>([])
  const selectedApproval = ref<GovernanceApprovalDto | null>(null)

  const lastDecision = ref<GovernanceDecideResponse | null>(null)
  const issuedCredential = ref<GovernanceIssuedCredentialDto | null>(null)
  const consumedCredential = ref<GovernanceCredentialConsumedDto | null>(null)

  const overviewState = createRequestState()
  const toolsState = createRequestState()
  const policyState = createRequestState()
  const decisionsState = createRequestState()
  const decisionState = createRequestState()
  const credentialsState = createRequestState()
  const approvalsState = createRequestState()
  const approvalState = createRequestState()
  const decideState = createRequestState()
  const issueCredentialState = createRequestState()
  const consumeCredentialState = createRequestState()
  const approvalMutationState = createRequestState()
  const combined = combineRequestStates([
    overviewState,
    toolsState,
    policyState,
    decisionsState,
    decisionState,
    credentialsState,
    approvalsState,
    approvalState,
    decideState,
    issueCredentialState,
    consumeCredentialState,
    approvalMutationState,
  ])

  function loadOverview(options?: ApiCallOptions) {
    return runTracked(overviewState, () => getGovernanceOverview(options), (data) => {
      overview.value = data
    })
  }

  function loadTools(options?: ApiCallOptions) {
    return runTracked(toolsState, () => listGovernanceTools(options), (data) => {
      tools.value = data.items
    })
  }

  function loadPolicy(options?: ApiCallOptions) {
    return runTracked(policyState, () => getGovernancePolicy(options), (data) => {
      policy.value = data
    })
  }

  function loadDecisions(options?: ApiCallOptions) {
    return runTracked(decisionsState, () => listGovernanceDecisions(options), (data) => {
      decisions.value = data.items
    })
  }

  async function loadDecision(decisionId: string, options?: ApiCallOptions) {
    const id = decisionId.trim()
    if (!id) {
      return undefined
    }
    return runTracked(decisionState, () => getGovernanceDecision(id, options), (data) => {
      selectedDecision.value = data
    })
  }

  function loadCredentials(options?: ApiCallOptions) {
    return runTracked(credentialsState, () => listGovernanceCredentials(options), (data) => {
      credentials.value = data.items
    })
  }

  function loadApprovals(options?: ApiCallOptions) {
    return runTracked(approvalsState, () => listGovernanceApprovals(options), (data) => {
      approvals.value = data.items
    })
  }

  async function loadApproval(taskId: string, options?: ApiCallOptions) {
    const id = taskId.trim()
    if (!id) {
      return undefined
    }
    return runTracked(approvalState, () => getGovernanceApproval(id, options), (data) => {
      selectedApproval.value = data
    })
  }

  function upsertApproval(approval: GovernanceApprovalDto): void {
    approvals.value = upsertByKey(approvals.value, approval, (item) => item.taskId)
    if (selectedApproval.value?.taskId === approval.taskId) {
      selectedApproval.value = approval
    }
  }

  async function decide(request: GovernanceDecideRequest, options?: ApiCallOptions) {
    const result = await runTracked(decideState, () => decideGovernance(request, options), (data) => {
      lastDecision.value = data
      if (data.credential) {
        issuedCredential.value = data.credential
      }
      const { credential: _credential, ...decision } = data
      decisions.value = upsertByKey(
        decisions.value,
        decision,
        (item) => item.decisionId,
      )
    })
    if (result) {
      await loadOverview()
    }
    return result
  }

  async function issueCredential(
    request: GovernanceCredentialIssueRequest,
    options?: ApiCallOptions,
  ) {
    const result = await runTracked(
      issueCredentialState,
      () => issueGovernanceCredential(request, options),
      (data) => {
        issuedCredential.value = data
      },
    )
    if (result) {
      await Promise.all([loadCredentials(), loadOverview()])
    }
    return result
  }

  async function consumeCredential(
    request: GovernanceCredentialConsumeRequest,
    options?: ApiCallOptions,
  ) {
    const result = await runTracked(
      consumeCredentialState,
      () => consumeGovernanceCredential(request, options),
      (data) => {
        consumedCredential.value = data
      },
    )
    if (result) {
      await Promise.all([loadCredentials(), loadOverview()])
    }
    return result
  }

  async function createApproval(
    request: GovernanceApprovalCreateRequest,
    options?: ApiCallOptions,
  ) {
    const result = await runTracked(
      approvalMutationState,
      () => createGovernanceApproval(request, options),
      (data) => {
        upsertApproval(data)
      },
    )
    if (result) {
      await loadOverview()
    }
    return result
  }

  async function approveApproval(
    taskId: string,
    request?: GovernanceApprovalDecisionRequest,
    options?: ApiCallOptions,
  ) {
    const id = taskId.trim()
    if (!id) {
      return undefined
    }
    const result = await runTracked(
      approvalMutationState,
      () => approveGovernanceApproval(id, request, options),
      (data) => {
        upsertApproval(data)
      },
    )
    if (result) {
      await loadOverview()
    }
    return result
  }

  async function rejectApproval(
    taskId: string,
    request?: GovernanceApprovalDecisionRequest,
    options?: ApiCallOptions,
  ) {
    const id = taskId.trim()
    if (!id) {
      return undefined
    }
    const result = await runTracked(
      approvalMutationState,
      () => rejectGovernanceApproval(id, request, options),
      (data) => {
        upsertApproval(data)
      },
    )
    if (result) {
      await loadOverview()
    }
    return result
  }

  async function consumeApproval(
    taskId: string,
    request?: GovernanceApprovalConsumeRequest,
    options?: ApiCallOptions,
  ) {
    const id = taskId.trim()
    if (!id) {
      return undefined
    }
    const result = await runTracked(
      approvalMutationState,
      () => consumeGovernanceApproval(id, request, options),
      (data) => {
        upsertApproval(data)
      },
    )
    if (result) {
      await loadOverview()
    }
    return result
  }

  /** 清除一次性凭据明文（签发结果与判定结果中的 credential）。 */
  function clearIssuedCredential(): void {
    issuedCredential.value = null
    if (lastDecision.value?.credential) {
      const { credential: _credential, ...rest } = lastDecision.value
      lastDecision.value = rest
    }
  }

  function clearConsumedCredential(): void {
    consumedCredential.value = null
  }

  function reset(): void {
    for (const state of [
      overviewState,
      toolsState,
      policyState,
      decisionsState,
      decisionState,
      credentialsState,
      approvalsState,
      approvalState,
      decideState,
      issueCredentialState,
      consumeCredentialState,
      approvalMutationState,
    ]) {
      state.reset()
    }
    overview.value = null
    tools.value = []
    policy.value = null
    decisions.value = []
    selectedDecision.value = null
    credentials.value = []
    approvals.value = []
    selectedApproval.value = null
    lastDecision.value = null
    issuedCredential.value = null
    consumedCredential.value = null
  }

  return {
    overview,
    tools,
    policy,
    decisions,
    selectedDecision,
    credentials,
    approvals,
    selectedApproval,
    lastDecision,
    issuedCredential,
    consumedCredential,
    overviewLoading: overviewState.loading,
    overviewError: overviewState.error,
    toolsLoading: toolsState.loading,
    toolsError: toolsState.error,
    policyLoading: policyState.loading,
    policyError: policyState.error,
    decisionsLoading: decisionsState.loading,
    decisionsError: decisionsState.error,
    decisionLoading: decisionState.loading,
    decisionError: decisionState.error,
    credentialsLoading: credentialsState.loading,
    credentialsError: credentialsState.error,
    approvalsLoading: approvalsState.loading,
    approvalsError: approvalsState.error,
    approvalLoading: approvalState.loading,
    approvalError: approvalState.error,
    decideLoading: decideState.loading,
    decideError: decideState.error,
    issueCredentialLoading: issueCredentialState.loading,
    issueCredentialError: issueCredentialState.error,
    consumeCredentialLoading: consumeCredentialState.loading,
    consumeCredentialError: consumeCredentialState.error,
    approvalMutationLoading: approvalMutationState.loading,
    approvalMutationError: approvalMutationState.error,
    loading: combined.loading,
    error: combined.error,
    lastSeq: combined.lastSeq,
    loadOverview,
    loadTools,
    loadPolicy,
    loadDecisions,
    loadDecision,
    loadCredentials,
    loadApprovals,
    loadApproval,
    decide,
    issueCredential,
    consumeCredential,
    createApproval,
    approveApproval,
    rejectApproval,
    consumeApproval,
    clearIssuedCredential,
    clearConsumedCredential,
    reset,
  }
})
