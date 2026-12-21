<script setup lang="ts">
/**
 * 工具治理与权限判定面板：
 * - 判定视图：八环 RingFlow（命中环/errorCode 高亮）、工具注册表（L3 标注"仅计划输出"）、
 *   策略版本信息、判定模拟表单（工具、参数 JSON、污点/冻结窗口/配额等上下文开关）与判定历史。
 * - 凭据与审批区块：一次性凭据签发（明文仅展示一次并提示保存）、核销表单与结果
 *   （展示 CONSUMED / CREDENTIAL_REPLAYED / CREDENTIAL_MISMATCH）、凭据元数据（掩码）；
 *   审批列表/详情、创建审批任务，批准/拒绝/核销按钮按状态禁用并展示领域错误。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import JsonViewer from '../components/common/JsonViewer.vue'
import KeyValueList from '../components/common/KeyValueList.vue'
import RingFlow from '../components/common/RingFlow.vue'
import StatePanel from '../components/common/StatePanel.vue'
import StatusTag from '../components/common/StatusTag.vue'
import { formatTimestamp, ringLabelOf, type KeyValueItem } from '../components/common/types'
import type {
  GovernanceApprovalCreateRequest,
  GovernanceContextInput,
  GovernanceCredentialConsumeRequest,
  GovernanceCredentialIssueRequest,
  GovernanceDecideRequest,
  GovernanceDecisionDto,
  GovernanceToolDto,
  JsonObject,
} from '../api/types'
import { useGovernanceStore } from '../stores/governance'
import { useContextStore } from '../stores/context'

const governanceStore = useGovernanceStore()
const contextStore = useContextStore()

// ---------------------------------------------------------------------------
// 通用辅助
// ---------------------------------------------------------------------------

interface ParsedJson {
  value?: JsonObject
  error?: string
}

function parseJsonObject(text: string, label: string): ParsedJson {
  const trimmed = text.trim()
  if (!trimmed) {
    return { value: {} }
  }
  try {
    const parsed: unknown = JSON.parse(trimmed)
    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return { error: `${label} 必须是 JSON 对象` }
    }
    return { value: parsed as JsonObject }
  } catch {
    return { error: `${label} 不是合法 JSON` }
  }
}

function parseInteger(
  text: string | number | null | undefined,
  label: string,
  allowZero: boolean,
): { value?: number; error?: string } {
  const trimmed = String(text ?? '').trim()
  if (!trimmed) {
    return {}
  }
  const parsed = Number(trimmed)
  if (!Number.isInteger(parsed) || parsed < 0 || (!allowZero && parsed === 0)) {
    return { error: `${label} 必须为${allowZero ? '非负' : '正'}整数` }
  }
  return { value: parsed }
}

function nonEmpty(value: string | number | null | undefined): string | undefined {
  const trimmed = String(value ?? '').trim()
  return trimmed ? trimmed : undefined
}

function toolLabel(tool: GovernanceToolDto): string {
  return `${tool.name}（${tool.toolId}）`
}

// ---------------------------------------------------------------------------
// 判定模拟
// ---------------------------------------------------------------------------

const decideForm = reactive({
  toolId: '',
  paramsText: '{}',
  resourceUrn: '',
  executionId: '',
  tainted: false,
  changeWindowFrozen: false,
  quotaRemaining: '',
  ticketId: '',
  declaredAction: '',
})
const decideFormError = ref('')

const toolOptions = computed<GovernanceToolDto[]>(() => governanceStore.tools)

const selectedDecideTool = computed<GovernanceToolDto | null>(
  () => toolOptions.value.find((tool) => tool.toolId === decideForm.toolId) ?? null,
)

function resetDecideContext(): void {
  decideForm.tainted = false
  decideForm.changeWindowFrozen = false
  decideForm.quotaRemaining = ''
  decideForm.ticketId = ''
  decideForm.declaredAction = ''
  decideFormError.value = ''
}

function applyToolToForms(toolId: string): void {
  decideFormError.value = ''
  decideForm.toolId = toolId
  issueForm.toolId = toolId
  approvalForm.toolId = toolId
}

async function handleDecide(): Promise<void> {
  decideFormError.value = ''
  const toolId = decideForm.toolId.trim()
  if (!toolId) {
    decideFormError.value = '请选择或填写工具标识 toolId'
    return
  }
  const parsedParams = parseJsonObject(decideForm.paramsText, '参数 params')
  if (parsedParams.error) {
    decideFormError.value = parsedParams.error
    return
  }
  const quota = parseInteger(decideForm.quotaRemaining, '剩余配额 quotaRemaining', true)
  if (quota.error) {
    decideFormError.value = quota.error
    return
  }
  const context: GovernanceContextInput = {
    tainted: decideForm.tainted,
    changeWindowFrozen: decideForm.changeWindowFrozen,
  }
  if (quota.value !== undefined) {
    context.quotaRemaining = quota.value
  }
  const ticketId = nonEmpty(decideForm.ticketId)
  if (ticketId) {
    context.ticketId = ticketId
  }
  const declaredAction = nonEmpty(decideForm.declaredAction)
  if (declaredAction) {
    context.declaredAction = declaredAction
  }
  const request: GovernanceDecideRequest = {
    toolId,
    params: parsedParams.value ?? {},
    context,
  }
  const resourceUrn = nonEmpty(decideForm.resourceUrn)
  if (resourceUrn) {
    request.resourceUrn = resourceUrn
  }
  const executionId = nonEmpty(decideForm.executionId)
  if (executionId) {
    request.executionId = executionId
  }
  const result = await governanceStore.decide(request)
  if (result) {
    if (result.credential) {
      lastIssuedParamsText.value = decideForm.paramsText
    }
    await governanceStore.loadDecisions()
  }
}

const lastDecision = computed(() => governanceStore.lastDecision)

const lastDecisionItems = computed<KeyValueItem[]>(() => {
  const decision = lastDecision.value
  if (!decision) {
    return []
  }
  return [
    { label: 'decisionId', value: decision.decisionId, mono: true },
    { label: '工具 toolId', value: decision.toolId, mono: true },
    { label: '效果 effect', value: decision.effect },
    { label: '结论 conclusion', value: decision.conclusion },
    { label: '派生动作 derivedAction', value: decision.derivedAction },
    { label: '风险等级 riskLevel', value: decision.riskLevel },
    { label: '原因 reason', value: decision.reason },
    { label: '命中环 hitRing', value: decision.hitRing ? ringLabelOf(decision.hitRing) : '' },
    { label: '命中规则 hitRuleId', value: decision.hitRuleId, mono: true },
    { label: 'errorCode', value: decision.errorCode, mono: true },
    { label: '凭据 ID credentialId', value: decision.credentialId, mono: true },
    { label: '审批任务 approvalTaskId', value: decision.approvalTaskId, mono: true },
    { label: 'traceId', value: decision.traceId, mono: true },
    { label: 'executionId', value: decision.executionId, mono: true },
    { label: 'paramsDigest', value: decision.paramsDigest, mono: true },
    { label: 'createdAt', value: formatTimestamp(decision.createdAt) },
  ]
})

// ---------------------------------------------------------------------------
// 策略包
// ---------------------------------------------------------------------------

const policy = computed(() => governanceStore.policy)

const policyItems = computed<KeyValueItem[]>(() => {
  const current = policy.value
  if (!current) {
    return []
  }
  return [
    { label: '策略版本 version', value: current.version },
    {
      label: '黑名单 blacklist',
      value: current.blacklist?.length ? current.blacklist.join(', ') : '',
      mono: true,
    },
    {
      label: '禁止参数 forbiddenParams',
      value: current.forbiddenParams?.length ? current.forbiddenParams.join(', ') : '',
      mono: true,
    },
    {
      label: '禁止模式 forbiddenPatterns',
      value: current.forbiddenPatterns?.length ? current.forbiddenPatterns.join(', ') : '',
      mono: true,
    },
    { label: '数值上限 maxNumericParams', value: current.maxNumericParams },
    {
      label: '告警 alerts',
      value: current.alerts?.length ? current.alerts.join(', ') : '',
      mono: true,
    },
  ]
})

// ---------------------------------------------------------------------------
// 一次性凭据
// ---------------------------------------------------------------------------

const issueForm = reactive({
  toolId: '',
  paramsText: '{}',
  ttlSeconds: '',
  resourceUrn: '',
  executionId: '',
})
const issueFormError = ref('')
const lastIssuedParamsText = ref('{}')

const consumeForm = reactive({
  token: '',
  toolId: '',
  paramsText: '{}',
  traceId: '',
  executionId: '',
})
const consumeFormError = ref('')

const issuedCredential = computed(() => governanceStore.issuedCredential)
const consumedCredential = computed(() => governanceStore.consumedCredential)
const consumeError = computed(() => governanceStore.consumeCredentialError)

const consumedItems = computed<KeyValueItem[]>(() => {
  const consumed = consumedCredential.value
  if (!consumed) {
    return []
  }
  return [
    { label: '核销状态 status', value: consumed.status },
    { label: 'credentialId', value: consumed.credentialId, mono: true },
    { label: '工具 toolId', value: consumed.toolId, mono: true },
    { label: 'userId', value: consumed.userId, mono: true },
    { label: 'agentId', value: consumed.agentId, mono: true },
    { label: 'chainId', value: consumed.chainId, mono: true },
    { label: '链深 depth', value: consumed.depth },
    { label: 'audience', value: consumed.audience, mono: true },
    { label: 'paramsDigest', value: consumed.paramsDigest, mono: true },
    { label: 'traceId', value: consumed.traceId, mono: true },
    { label: 'executionId', value: consumed.executionId, mono: true },
    { label: '签发时间 issuedAt', value: formatTimestamp(consumed.issuedAt) },
    { label: '过期时间 expiresAt', value: formatTimestamp(consumed.expiresAt) },
    { label: '核销时间 consumedAt', value: formatTimestamp(consumed.consumedAt) },
  ]
})

async function handleIssueCredential(): Promise<void> {
  issueFormError.value = ''
  const toolId = issueForm.toolId.trim()
  if (!toolId) {
    issueFormError.value = '请选择或填写工具标识 toolId'
    return
  }
  const parsedParams = parseJsonObject(issueForm.paramsText, '参数 params')
  if (parsedParams.error) {
    issueFormError.value = parsedParams.error
    return
  }
  const ttl = parseInteger(issueForm.ttlSeconds, '有效期 ttlSeconds', false)
  if (ttl.error) {
    issueFormError.value = ttl.error
    return
  }
  const request: GovernanceCredentialIssueRequest = {
    toolId,
    params: parsedParams.value ?? {},
  }
  if (ttl.value !== undefined) {
    request.ttlSeconds = ttl.value
  }
  const resourceUrn = nonEmpty(issueForm.resourceUrn)
  if (resourceUrn) {
    request.resourceUrn = resourceUrn
  }
  const executionId = nonEmpty(issueForm.executionId)
  if (executionId) {
    request.executionId = executionId
  }
  const issued = await governanceStore.issueCredential(request)
  if (issued) {
    lastIssuedParamsText.value = issueForm.paramsText
  }
}

/** 把最近签发的凭据明文填入核销表单，便于演示"正常核销→重复核销/篡改参数核销"。 */
function fillConsumeFromIssued(): void {
  const issued = issuedCredential.value
  if (!issued) {
    return
  }
  consumeForm.token = issued.token
  consumeForm.toolId = issued.toolId
  consumeForm.paramsText = lastIssuedParamsText.value
  consumeForm.executionId = issued.executionId ?? ''
  consumeForm.traceId = issued.traceId ?? ''
  consumeFormError.value = ''
}

async function handleConsumeCredential(): Promise<void> {
  consumeFormError.value = ''
  const token = consumeForm.token.trim()
  if (!token) {
    consumeFormError.value = '请填写凭据 token（签发/判定后点击"填入核销表单"可自动填充）'
    return
  }
  const toolId = consumeForm.toolId.trim()
  if (!toolId) {
    consumeFormError.value = '请填写工具标识 toolId（核销必填）'
    return
  }
  const parsedParams = parseJsonObject(consumeForm.paramsText, '参数 params')
  if (parsedParams.error) {
    consumeFormError.value = parsedParams.error
    return
  }
  const traceId = consumeForm.traceId.trim() || `console-trace-${Date.now()}`
  const request: GovernanceCredentialConsumeRequest = {
    token,
    toolId,
    traceId,
    params: parsedParams.value ?? {},
  }
  const executionId = nonEmpty(consumeForm.executionId)
  if (executionId) {
    request.executionId = executionId
  }
  await governanceStore.consumeCredential(request)
}

// ---------------------------------------------------------------------------
// 人工审批
// ---------------------------------------------------------------------------

const approvalForm = reactive({
  toolId: '',
  paramsText: '{}',
  reason: '',
  executionId: '',
  agentId: '',
  ttlSeconds: '',
})
const approvalFormError = ref('')

const selectedApproval = computed(() => governanceStore.selectedApproval)
const approvals = computed(() => governanceStore.approvals)

const canApprove = computed(() => selectedApproval.value?.status === 'PENDING')
const canReject = computed(() => selectedApproval.value?.status === 'PENDING')
const canConsumeApproval = computed(() => selectedApproval.value?.status === 'APPROVED')

const selectedApprovalItems = computed<KeyValueItem[]>(() => {
  const approval = selectedApproval.value
  if (!approval) {
    return []
  }
  return [
    { label: 'taskId', value: approval.taskId, mono: true },
    { label: '状态 status', value: approval.status },
    { label: '工具 toolId', value: approval.toolId, mono: true },
    { label: '执行 executionId', value: approval.executionId, mono: true },
    { label: 'Agent agentId', value: approval.agentId, mono: true },
    { label: '租户 tenantId', value: approval.tenantId, mono: true },
    { label: '原因 reason', value: approval.reason },
    { label: '审批人 approver', value: approval.approver, mono: true },
    { label: '创建时间 createdAt', value: formatTimestamp(approval.createdAt) },
    { label: '过期时间 expiresAt', value: formatTimestamp(approval.expiresAt) },
    { label: '处理时间 resolvedAt', value: formatTimestamp(approval.resolvedAt) },
  ]
})

async function handleSelectApproval(taskId: string): Promise<void> {
  await governanceStore.loadApproval(taskId)
}

async function handleCreateApproval(): Promise<void> {
  approvalFormError.value = ''
  const toolId = approvalForm.toolId.trim()
  if (!toolId) {
    approvalFormError.value = '请选择或填写工具标识 toolId'
    return
  }
  const parsedParams = parseJsonObject(approvalForm.paramsText, '参数 params')
  if (parsedParams.error) {
    approvalFormError.value = parsedParams.error
    return
  }
  const ttl = parseInteger(approvalForm.ttlSeconds, '有效期 ttlSeconds', false)
  if (ttl.error) {
    approvalFormError.value = ttl.error
    return
  }
  const request: GovernanceApprovalCreateRequest = {
    toolId,
    params: parsedParams.value ?? {},
  }
  const reason = nonEmpty(approvalForm.reason)
  if (reason) {
    request.reason = reason
  }
  const executionId = nonEmpty(approvalForm.executionId)
  if (executionId) {
    request.executionId = executionId
  }
  const agentId = nonEmpty(approvalForm.agentId)
  if (agentId) {
    request.agentId = agentId
  }
  if (ttl.value !== undefined) {
    request.ttlSeconds = ttl.value
  }
  const created = await governanceStore.createApproval(request)
  if (created) {
    await governanceStore.loadApproval(created.taskId)
  }
}

async function handleApprove(): Promise<void> {
  const approval = selectedApproval.value
  if (!approval || approval.status !== 'PENDING') {
    return
  }
  await governanceStore.approveApproval(approval.taskId, { approver: contextStore.userId })
}

async function handleReject(): Promise<void> {
  const approval = selectedApproval.value
  if (!approval || approval.status !== 'PENDING') {
    return
  }
  await governanceStore.rejectApproval(approval.taskId, { approver: contextStore.userId })
}

async function handleConsumeApproval(): Promise<void> {
  const approval = selectedApproval.value
  if (!approval || approval.status !== 'APPROVED') {
    return
  }
  await governanceStore.consumeApproval(approval.taskId)
}

// ---------------------------------------------------------------------------
// 历史判定与全局加载
// ---------------------------------------------------------------------------

const decisions = computed<GovernanceDecisionDto[]>(() => governanceStore.decisions)
const selectedDecision = computed(() => governanceStore.selectedDecision)

async function handleSelectDecision(decisionId: string): Promise<void> {
  await governanceStore.loadDecision(decisionId)
}

function ensureDefaultTools(): void {
  const first = governanceStore.tools.find((tool) => tool.enabled) ?? governanceStore.tools[0]
  if (!first) {
    return
  }
  if (!decideForm.toolId) {
    decideForm.toolId = first.toolId
  }
  if (!issueForm.toolId) {
    issueForm.toolId = first.toolId
  }
  if (!approvalForm.toolId) {
    approvalForm.toolId = first.toolId
  }
}

async function loadAll(): Promise<void> {
  await Promise.all([
    governanceStore.loadOverview(),
    governanceStore.loadTools(),
    governanceStore.loadPolicy(),
    governanceStore.loadDecisions(),
    governanceStore.loadCredentials(),
    governanceStore.loadApprovals(),
  ])
  ensureDefaultTools()
}

onMounted(() => {
  void loadAll()
})

watch(
  () => contextStore.version,
  () => {
    void loadAll()
  },
)
</script>

<template>
  <section class="console-panel governance-panel">
    <header class="view-header">
      <div>
        <h2>工具治理与权限判定</h2>
        <p>
          模拟八环短路判定并观察命中环与错误码，浏览工具注册表（L3 高危工具仅计划输出）与策略包版本；签发/核销一次性执行凭据，
          管理人工审批任务的创建、批准、拒绝与核销。
        </p>
      </div>
      <div class="view-actions">
        <button
          type="button"
          class="btn"
          :disabled="governanceStore.loading"
          @click="loadAll"
        >
          {{ governanceStore.loading ? '刷新中…' : '刷新治理数据' }}
        </button>
      </div>
    </header>

    <!-- 概览 -->
    <section class="panel">
      <header class="panel-header">
        <div class="panel-title-row">
          <h3>治理概览</h3>
          <span v-if="governanceStore.overview" class="panel-hint">
            策略版本 v{{ governanceStore.overview.policyVersion }}，八环：
            {{ governanceStore.overview.rings.join(' → ') }}
          </span>
        </div>
      </header>
      <StatePanel
        :loading="governanceStore.overviewLoading"
        :error="governanceStore.overviewError"
        :empty="!governanceStore.overview"
        loading-text="正在加载治理概览…"
        empty-text="暂无治理概览数据"
        @retry="governanceStore.loadOverview()"
      >
        <div v-if="governanceStore.overview" class="metric-grid">
          <div class="metric-card">
            <span class="metric-label">策略版本</span>
            <span class="metric-value">v{{ governanceStore.overview.policyVersion }}</span>
            <span class="metric-sub">告警 {{ governanceStore.overview.policyAlertCount }} 条</span>
          </div>
          <div class="metric-card">
            <span class="metric-label">工具总数</span>
            <span class="metric-value">{{ governanceStore.overview.toolCount }}</span>
            <span class="metric-sub">
              可执行 {{ governanceStore.overview.executableToolCount }} · 仅计划输出
              {{ governanceStore.overview.planOnlyToolCount }}
            </span>
          </div>
          <div class="metric-card">
            <span class="metric-label">累计判定</span>
            <span class="metric-value">{{ governanceStore.overview.decisionCount }}</span>
            <span class="metric-sub">当前租户判定记录</span>
          </div>
          <div class="metric-card">
            <span class="metric-label">一次性凭据</span>
            <span class="metric-value">{{ governanceStore.overview.credentialCount }}</span>
            <span class="metric-sub">仅保存掩码与摘要</span>
          </div>
          <div class="metric-card">
            <span class="metric-label">人工审批</span>
            <span class="metric-value">{{ governanceStore.overview.pendingApprovalCount }}</span>
            <span class="metric-sub">待处理 / 共 {{ governanceStore.overview.approvalCount }} 条</span>
          </div>
        </div>
      </StatePanel>
    </section>

    <div class="panel-grid">
      <div class="panel-column">
        <!-- 判定模拟表单 -->
        <section class="panel">
          <header class="panel-header">
            <h3>判定模拟</h3>
            <span class="panel-hint">POST /api/console/governance/decide</span>
          </header>
          <form class="decide-form" @submit.prevent="handleDecide">
            <label class="field">
              <span class="field-label">工具 toolId</span>
              <select v-model="decideForm.toolId" class="input" data-testid="decide-tool-select">
                <option value="" disabled>请选择工具</option>
                <option v-for="tool in toolOptions" :key="tool.toolId" :value="tool.toolId">
                  {{ tool.name }}（{{ tool.toolId }}）· {{ tool.riskLevel
                  }}{{ tool.planOnly ? ' · 仅计划输出' : '' }}
                </option>
              </select>
            </label>
            <div v-if="selectedDecideTool" class="chip-row">
              <span class="chip">{{ selectedDecideTool.riskLevel }}</span>
              <span v-if="selectedDecideTool.planOnly" class="chip chip--warning">仅计划输出（L3）</span>
              <span v-if="selectedDecideTool.derivedAction" class="chip">
                派生动作 {{ selectedDecideTool.derivedAction }}
              </span>
              <span v-if="selectedDecideTool.requiresTicket" class="chip chip--warning">需工单</span>
              <span v-if="selectedDecideTool.approvalModeRequired" class="chip chip--warning">
                需人工审批
              </span>
              <span v-if="selectedDecideTool.networkAccess" class="chip">网络访问</span>
              <span v-if="selectedDecideTool.sink" class="chip">数据汇点</span>
              <span v-if="!selectedDecideTool.enabled" class="chip chip--danger">已停用</span>
            </div>
            <label class="field">
              <span class="field-label">参数 params（JSON 对象）</span>
              <textarea
                v-model="decideForm.paramsText"
                class="input textarea"
                rows="3"
                spellcheck="false"
                placeholder='例如：{"orderId":"ORD-2026-DEMO-001","amount":128}'
              ></textarea>
            </label>
            <div class="field-grid">
              <label class="field">
                <span class="field-label">资源 resourceUrn（可选）</span>
                <input v-model="decideForm.resourceUrn" class="input" placeholder="urn:order:..." />
              </label>
              <label class="field">
                <span class="field-label">执行 executionId（可选）</span>
                <input v-model="decideForm.executionId" class="input" placeholder="留空自动生成" />
              </label>
            </div>
            <fieldset class="context-fieldset">
              <legend class="field-label">判定上下文 context（开关）</legend>
              <div class="checkbox-row">
                <label class="checkbox-field">
                  <input v-model="decideForm.tainted" type="checkbox" />
                  <span>污点 tainted</span>
                </label>
                <label class="checkbox-field">
                  <input v-model="decideForm.changeWindowFrozen" type="checkbox" />
                  <span>变更冻结窗口 changeWindowFrozen</span>
                </label>
              </div>
              <div class="field-grid">
                <label class="field">
                  <span class="field-label">剩余配额 quotaRemaining</span>
                  <input
                    v-model="decideForm.quotaRemaining"
                    type="number"
                    min="0"
                    step="1"
                    class="input"
                    placeholder="留空使用默认"
                  />
                </label>
                <label class="field">
                  <span class="field-label">工单 ticketId（可选）</span>
                  <input v-model="decideForm.ticketId" class="input" placeholder="TICKET-..." />
                </label>
                <label class="field">
                  <span class="field-label">声明动作 declaredAction（可选）</span>
                  <input v-model="decideForm.declaredAction" class="input" placeholder="QUERY / WRITE ..." />
                </label>
              </div>
            </fieldset>
            <div v-if="decideFormError" class="inline-warning" role="alert">{{ decideFormError }}</div>
            <div class="form-actions">
              <button
                type="submit"
                class="btn btn--primary"
                :disabled="governanceStore.decideLoading"
              >
                {{ governanceStore.decideLoading ? '判定中…' : '提交判定模拟' }}
              </button>
              <button
                type="button"
                class="btn btn--ghost"
                :disabled="governanceStore.decideLoading"
                @click="resetDecideContext"
              >
                重置上下文开关
              </button>
            </div>
          </form>
        </section>

        <!-- 最近一次判定结果 -->
        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>最近一次判定结果</h3>
              <StatusTag
                v-if="lastDecision"
                :status="lastDecision.effect"
                :tone="lastDecision.effect === 'ALLOW' ? 'success' : lastDecision.effect === 'REQUIRE_APPROVAL' ? 'warning' : 'danger'"
                size="sm"
              />
              <span v-if="lastDecision?.errorCode" class="chip chip--danger">
                {{ lastDecision.errorCode }}
              </span>
              <span v-if="lastDecision?.hitRing" class="chip chip--danger">
                命中环 {{ ringLabelOf(lastDecision.hitRing) }}
              </span>
            </div>
          </header>
          <StatePanel
            v-if="governanceStore.decideError"
            :error="governanceStore.decideError"
            error-title="判定模拟失败"
            :show-retry="false"
            compact
          />
          <p v-if="!lastDecision && !governanceStore.decideError" class="empty-hint">
            尚未发起判定模拟：选择工具并提交后，将在此展示八环短路流程、命中环与错误码。
          </p>
          <template v-if="lastDecision">
            <RingFlow
              :steps="lastDecision.ringTrace"
              :hit-ring="lastDecision.hitRing"
              :error-code="lastDecision.errorCode"
              title="八环判定流程"
            />
            <KeyValueList :items="lastDecisionItems" :columns="2" />
            <div v-if="lastDecision.credential" class="secret-box">
              <div class="chip-row">
                <strong>判定返回一次性凭据（明文仅展示一次，请立即保存）</strong>
              </div>
              <div class="secret-value">{{ lastDecision.credential.token }}</div>
              <div class="chip-row">
                <span class="chip chip--mono">credentialId {{ lastDecision.credential.credentialId }}</span>
                <span class="chip chip--mono">masked {{ lastDecision.credential.maskedToken }}</span>
                <span v-if="lastDecision.credential.expiresAt" class="chip">
                  过期 {{ formatTimestamp(lastDecision.credential.expiresAt) }}
                </span>
              </div>
              <div class="form-actions">
                <button type="button" class="btn btn--sm" @click="fillConsumeFromIssued">
                  填入核销表单
                </button>
                <button type="button" class="btn btn--ghost btn--sm" @click="governanceStore.clearIssuedCredential()">
                  清除明文
                </button>
              </div>
            </div>
            <JsonViewer :value="lastDecision" title="原始判定响应 JSON" :max-height="240" />
          </template>
        </section>

        <!-- 工具注册表 -->
        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>工具注册表</h3>
              <span class="panel-hint">共 {{ toolOptions.length }} 个工具；L3 高危工具标注"仅计划输出"</span>
            </div>
          </header>
          <StatePanel
            :loading="governanceStore.toolsLoading"
            :error="governanceStore.toolsError"
            :empty="toolOptions.length === 0"
            loading-text="正在加载工具注册表…"
            empty-text="暂无工具，请先初始化演示数据"
            @retry="governanceStore.loadTools()"
          >
            <div class="table-wrap">
              <table class="data-table">
                <thead>
                  <tr>
                    <th>工具</th>
                    <th>风险 / 动作</th>
                    <th>能力标记</th>
                    <th>护栏 guardrails</th>
                    <th>状态</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="tool in toolOptions" :key="tool.toolId">
                    <td>
                      <div class="mono">{{ tool.toolId }}</div>
                      <div class="panel-hint">{{ tool.name }}</div>
                    </td>
                    <td>
                      <div class="chip-row">
                        <StatusTag :status="tool.riskLevel" :tone="tool.riskLevel === 'L3' ? 'danger' : undefined" size="sm" />
                        <span class="chip">{{ tool.derivedAction || '—' }}</span>
                      </div>
                    </td>
                    <td>
                      <div class="chip-row">
                        <span v-if="tool.planOnly" class="chip chip--warning">仅计划输出</span>
                        <span v-if="tool.requiresTicket" class="chip">需工单</span>
                        <span v-if="tool.approvalModeRequired" class="chip">需审批</span>
                        <span v-if="tool.networkAccess" class="chip">网络</span>
                        <span v-if="tool.sink" class="chip">汇点</span>
                        <span v-if="tool.resourceScope" class="chip chip--mono">{{ tool.resourceScope }}</span>
                      </div>
                    </td>
                    <td>
                      <div v-if="Object.keys(tool.guardrails ?? {}).length > 0" class="chip-row">
                        <span
                          v-for="(value, key) in tool.guardrails"
                          :key="key"
                          class="chip chip--mono"
                        >
                          {{ key }}={{ value }}
                        </span>
                      </div>
                      <span v-else>—</span>
                    </td>
                    <td>
                      <StatusTag :status="tool.enabled ? 'ENABLED' : 'DISABLED'" size="sm" />
                    </td>
                    <td>
                      <button type="button" class="btn btn--sm" @click="applyToolToForms(tool.toolId)">
                        选用
                      </button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </StatePanel>
        </section>

        <!-- 策略包 -->
        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>策略版本信息</h3>
              <span v-if="policy" class="chip">v{{ policy.version }}</span>
            </div>
            <span class="panel-hint">GET /api/console/governance/policies</span>
          </header>
          <StatePanel
            :loading="governanceStore.policyLoading"
            :error="governanceStore.policyError"
            :empty="!policy"
            loading-text="正在加载策略包…"
            empty-text="暂无策略数据"
            @retry="governanceStore.loadPolicy()"
          >
            <KeyValueList :items="policyItems" :columns="2" />
            <template v-if="policy && policy.rules.length > 0">
              <p class="sub-title">角色-风险规则（{{ policy.rules.length }} 条，拒绝优先、默认拒绝）</p>
              <div class="table-wrap">
                <table class="data-table">
                  <thead>
                    <tr>
                      <th>规则 ID</th>
                      <th>效果 effect</th>
                      <th>角色 roles</th>
                      <th>风险等级 riskLevels</th>
                      <th>工具 tools</th>
                      <th>链深范围</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="rule in policy.rules" :key="rule.id">
                      <td class="mono">{{ rule.id }}</td>
                      <td><StatusTag :status="rule.effect" size="sm" /></td>
                      <td>{{ rule.roles?.length ? rule.roles.join(', ') : '—' }}</td>
                      <td>{{ rule.riskLevels?.length ? rule.riskLevels.join(', ') : '—' }}</td>
                      <td class="mono">{{ rule.tools?.length ? rule.tools.join(', ') : '—' }}</td>
                      <td>{{ rule.minDepth ?? 0 }} ~ {{ rule.maxDepth ?? '∞' }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </template>
          </StatePanel>
        </section>
      </div>

      <!-- 右侧：判定历史 -->
      <div class="panel-column">
        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>判定历史</h3>
              <span class="panel-hint">共 {{ decisions.length }} 条</span>
            </div>
            <div class="panel-actions">
              <button
                type="button"
                class="btn btn--ghost btn--sm"
                :disabled="governanceStore.decisionsLoading"
                @click="governanceStore.loadDecisions()"
              >
                {{ governanceStore.decisionsLoading ? '刷新中…' : '刷新历史' }}
              </button>
            </div>
          </header>
          <StatePanel
            :loading="governanceStore.decisionsLoading"
            :error="governanceStore.decisionsError"
            :empty="decisions.length === 0"
            loading-text="正在加载判定历史…"
            empty-text="暂无判定记录，提交一次判定模拟后可见"
            @retry="governanceStore.loadDecisions()"
          >
            <div class="list-stack">
              <button
                v-for="decision in decisions"
                :key="decision.decisionId"
                type="button"
                class="list-item"
                :class="{ 'is-active': selectedDecision?.decisionId === decision.decisionId }"
                @click="handleSelectDecision(decision.decisionId)"
              >
                <div class="list-item-head">
                  <StatusTag :status="decision.effect" size="sm" />
                  <span class="mono">{{ decision.toolId }}</span>
                  <span v-if="decision.errorCode" class="chip chip--danger">{{ decision.errorCode }}</span>
                </div>
                <div class="list-item-sub">
                  命中环 {{ decision.hitRing ? ringLabelOf(decision.hitRing) : '—' }} ·
                  {{ formatTimestamp(decision.createdAt) }}
                </div>
                <div class="list-item-sub mono">{{ decision.decisionId }}</div>
              </button>
            </div>
          </StatePanel>
        </section>

        <section v-if="selectedDecision" class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>历史判定详情</h3>
              <span class="chip chip--mono">{{ selectedDecision.decisionId }}</span>
            </div>
            <button
              type="button"
              class="btn btn--ghost btn--sm"
              :disabled="governanceStore.decisionLoading"
              @click="handleSelectDecision(selectedDecision.decisionId)"
            >
              重新加载
            </button>
          </header>
          <StatePanel
            v-if="governanceStore.decisionError"
            :error="governanceStore.decisionError"
            error-title="判定详情加载失败"
            :show-retry="false"
            compact
          />
          <RingFlow
            :steps="selectedDecision.ringTrace"
            :hit-ring="selectedDecision.hitRing"
            :error-code="selectedDecision.errorCode"
            title="历史判定八环流程"
          />
          <KeyValueList
            :items="[
              { label: '工具 toolId', value: selectedDecision.toolId, mono: true },
              { label: '效果 effect', value: selectedDecision.effect },
              { label: '结论 conclusion', value: selectedDecision.conclusion },
              { label: '派生动作 derivedAction', value: selectedDecision.derivedAction },
              { label: '风险等级 riskLevel', value: selectedDecision.riskLevel },
              { label: '原因 reason', value: selectedDecision.reason },
              { label: '命中规则 hitRuleId', value: selectedDecision.hitRuleId, mono: true },
              { label: '凭据 ID credentialId', value: selectedDecision.credentialId, mono: true },
              { label: '审批任务 approvalTaskId', value: selectedDecision.approvalTaskId, mono: true },
              { label: 'traceId', value: selectedDecision.traceId, mono: true },
              { label: 'executionId', value: selectedDecision.executionId, mono: true },
              { label: 'createdAt', value: formatTimestamp(selectedDecision.createdAt) },
            ]"
            :columns="2"
          />
          <JsonViewer :value="selectedDecision" title="历史判定 JSON" :max-height="220" />
        </section>
      </div>
    </div>

    <!-- 凭据区块 -->
    <div class="panel-grid panel-grid--even">
      <div class="panel-column">
        <section class="panel">
          <header class="panel-header">
            <h3>一次性执行凭据签发</h3>
            <span class="panel-hint">明文 token 仅返回一次，元数据列表只保留掩码</span>
          </header>
          <form class="decide-form" @submit.prevent="handleIssueCredential">
            <div class="field-grid">
              <label class="field">
                <span class="field-label">工具 toolId</span>
                <select v-model="issueForm.toolId" class="input">
                  <option value="" disabled>请选择工具</option>
                  <option v-for="tool in toolOptions" :key="tool.toolId" :value="tool.toolId">
                    {{ toolLabel(tool) }} · {{ tool.riskLevel }}
                  </option>
                </select>
              </label>
              <label class="field">
                <span class="field-label">有效期 ttlSeconds（可选）</span>
                <input v-model="issueForm.ttlSeconds" type="number" min="1" step="1" class="input" placeholder="留空默认" />
              </label>
            </div>
            <label class="field">
              <span class="field-label">参数 params（JSON 对象，签发时写入摘要）</span>
              <textarea v-model="issueForm.paramsText" class="input textarea" rows="2" spellcheck="false"></textarea>
            </label>
            <div class="field-grid">
              <label class="field">
                <span class="field-label">资源 resourceUrn（可选）</span>
                <input v-model="issueForm.resourceUrn" class="input" />
              </label>
              <label class="field">
                <span class="field-label">执行 executionId（可选）</span>
                <input v-model="issueForm.executionId" class="input" />
              </label>
            </div>
            <div v-if="issueFormError" class="inline-warning" role="alert">{{ issueFormError }}</div>
            <StatePanel
              v-if="governanceStore.issueCredentialError"
              :error="governanceStore.issueCredentialError"
              error-title="凭据签发失败"
              :show-retry="false"
              compact
            />
            <div class="form-actions">
              <button
                type="submit"
                class="btn btn--primary"
                :disabled="governanceStore.issueCredentialLoading"
              >
                {{ governanceStore.issueCredentialLoading ? '签发中…' : '签发一次性凭据' }}
              </button>
            </div>
          </form>

          <div v-if="issuedCredential" class="secret-box">
            <strong>凭据明文仅展示一次，请立即保存</strong>
            <div class="secret-value">{{ issuedCredential.token }}</div>
            <div class="chip-row">
              <span class="chip chip--mono">credentialId {{ issuedCredential.credentialId }}</span>
              <span class="chip chip--mono">masked {{ issuedCredential.maskedToken }}</span>
              <span class="chip">工具 {{ issuedCredential.toolId }}</span>
              <span v-if="issuedCredential.expiresAt" class="chip">
                过期 {{ formatTimestamp(issuedCredential.expiresAt) }}
              </span>
            </div>
            <p class="field-hint">关闭或点击"清除明文"后无法再次查看该凭据，仅能在元数据列表中看到掩码。</p>
            <div class="form-actions">
              <button type="button" class="btn btn--sm" @click="fillConsumeFromIssued">填入核销表单</button>
              <button type="button" class="btn btn--ghost btn--sm" @click="governanceStore.clearIssuedCredential()">
                清除明文
              </button>
            </div>
          </div>
        </section>

        <section class="panel">
          <header class="panel-header">
            <h3>凭据核销</h3>
            <span class="panel-hint">正常核销成功；重复核销返回 CREDENTIAL_REPLAYED，篡改参数返回 CREDENTIAL_MISMATCH</span>
          </header>
          <form class="decide-form" @submit.prevent="handleConsumeCredential">
            <label class="field">
              <span class="field-label">凭据 token（明文）</span>
              <textarea
                v-model="consumeForm.token"
                class="input textarea"
                rows="2"
                spellcheck="false"
                placeholder="粘贴签发返回的 token，或点击上方「填入核销表单」"
              ></textarea>
            </label>
            <div class="field-grid">
              <label class="field">
                <span class="field-label">工具 toolId</span>
                <input v-model="consumeForm.toolId" class="input" placeholder="核销必填" />
              </label>
              <label class="field">
                <span class="field-label">traceId（可选，留空自动生成）</span>
                <input v-model="consumeForm.traceId" class="input" />
              </label>
              <label class="field">
                <span class="field-label">executionId（可选）</span>
                <input v-model="consumeForm.executionId" class="input" />
              </label>
            </div>
            <label class="field">
              <span class="field-label">参数 params（JSON 对象，需与签发时摘要一致）</span>
              <textarea v-model="consumeForm.paramsText" class="input textarea" rows="2" spellcheck="false"></textarea>
            </label>
            <div v-if="consumeFormError" class="inline-warning" role="alert">{{ consumeFormError }}</div>
            <div class="form-actions">
              <button
                type="submit"
                class="btn btn--primary"
                :disabled="governanceStore.consumeCredentialLoading"
              >
                {{ governanceStore.consumeCredentialLoading ? '核销中…' : '核销凭据' }}
              </button>
              <button
                type="button"
                class="btn btn--ghost"
                :disabled="!consumedCredential && !consumeError"
                @click="governanceStore.clearConsumedCredential()"
              >
                清除核销结果
              </button>
            </div>
          </form>

          <StatePanel
            v-if="consumeError"
            :error="consumeError"
            error-title="凭据核销被拒绝"
            :show-retry="false"
            compact
          />
          <template v-if="consumedCredential && !consumeError">
            <div class="chip-row">
              <span class="chip chip--success">核销成功</span>
              <StatusTag :status="consumedCredential.status" size="sm" />
            </div>
            <KeyValueList :items="consumedItems" :columns="2" />
          </template>
        </section>
      </div>

      <div class="panel-column">
        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>凭据元数据（掩码）</h3>
              <span class="panel-hint">共 {{ governanceStore.credentials.length }} 条</span>
            </div>
            <div class="panel-actions">
              <button
                type="button"
                class="btn btn--ghost btn--sm"
                :disabled="governanceStore.credentialsLoading"
                @click="governanceStore.loadCredentials()"
              >
                {{ governanceStore.credentialsLoading ? '刷新中…' : '刷新列表' }}
              </button>
            </div>
          </header>
          <StatePanel
            :loading="governanceStore.credentialsLoading"
            :error="governanceStore.credentialsError"
            :empty="governanceStore.credentials.length === 0"
            loading-text="正在加载凭据元数据…"
            empty-text="暂无凭据记录，签发一次性凭据后可见"
            @retry="governanceStore.loadCredentials()"
          >
            <div class="table-wrap">
              <table class="data-table">
                <thead>
                  <tr>
                    <th>credentialId</th>
                    <th>工具</th>
                    <th>掩码 token</th>
                    <th>状态</th>
                    <th>签发 / 过期</th>
                    <th>核销时间</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="credential in governanceStore.credentials" :key="credential.credentialId">
                    <td class="mono">{{ credential.credentialId }}</td>
                    <td class="mono">{{ credential.toolId }}</td>
                    <td class="mono">{{ credential.maskedToken }}</td>
                    <td><StatusTag :status="credential.status" size="sm" /></td>
                    <td>
                      <div>{{ formatTimestamp(credential.issuedAt) || '—' }}</div>
                      <div class="panel-hint">{{ formatTimestamp(credential.expiresAt) || '—' }}</div>
                    </td>
                    <td>{{ formatTimestamp(credential.consumedAt) || '—' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </StatePanel>
        </section>
      </div>
    </div>

    <!-- 审批区块 -->
    <div class="panel-grid panel-grid--even">
      <div class="panel-column">
        <section class="panel">
          <header class="panel-header">
            <h3>创建审批任务</h3>
            <span class="panel-hint">POST /api/console/governance/approvals</span>
          </header>
          <form class="decide-form" @submit.prevent="handleCreateApproval">
            <div class="field-grid">
              <label class="field">
                <span class="field-label">工具 toolId</span>
                <select v-model="approvalForm.toolId" class="input">
                  <option value="" disabled>请选择工具</option>
                  <option v-for="tool in toolOptions" :key="tool.toolId" :value="tool.toolId">
                    {{ toolLabel(tool) }} · {{ tool.riskLevel }}
                  </option>
                </select>
              </label>
              <label class="field">
                <span class="field-label">Agent agentId（可选）</span>
                <input v-model="approvalForm.agentId" class="input" placeholder="默认 console-agent" />
              </label>
            </div>
            <label class="field">
              <span class="field-label">参数 params（JSON 对象）</span>
              <textarea v-model="approvalForm.paramsText" class="input textarea" rows="2" spellcheck="false"></textarea>
            </label>
            <div class="field-grid">
              <label class="field">
                <span class="field-label">原因 reason（可选）</span>
                <input v-model="approvalForm.reason" class="input" />
              </label>
              <label class="field">
                <span class="field-label">执行 executionId（可选）</span>
                <input v-model="approvalForm.executionId" class="input" />
              </label>
              <label class="field">
                <span class="field-label">有效期 ttlSeconds（可选）</span>
                <input v-model="approvalForm.ttlSeconds" type="number" min="1" step="1" class="input" />
              </label>
            </div>
            <div v-if="approvalFormError" class="inline-warning" role="alert">{{ approvalFormError }}</div>
            <StatePanel
              v-if="governanceStore.approvalMutationError"
              :error="governanceStore.approvalMutationError"
              error-title="审批操作失败"
              :show-retry="false"
              compact
            />
            <div class="form-actions">
              <button
                type="submit"
                class="btn btn--primary"
                :disabled="governanceStore.approvalMutationLoading"
              >
                {{ governanceStore.approvalMutationLoading ? '提交中…' : '创建审批任务' }}
              </button>
            </div>
          </form>
        </section>

        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>审批列表</h3>
              <span class="panel-hint">共 {{ approvals.length }} 条</span>
            </div>
            <div class="panel-actions">
              <button
                type="button"
                class="btn btn--ghost btn--sm"
                :disabled="governanceStore.approvalsLoading"
                @click="governanceStore.loadApprovals()"
              >
                {{ governanceStore.approvalsLoading ? '刷新中…' : '刷新列表' }}
              </button>
            </div>
          </header>
          <StatePanel
            :loading="governanceStore.approvalsLoading"
            :error="governanceStore.approvalsError"
            :empty="approvals.length === 0"
            loading-text="正在加载审批列表…"
            empty-text="暂无审批任务，创建一条或触发审批类演示后可见"
            @retry="governanceStore.loadApprovals()"
          >
            <div class="list-stack">
              <button
                v-for="approval in approvals"
                :key="approval.taskId"
                type="button"
                class="list-item"
                :class="{ 'is-active': selectedApproval?.taskId === approval.taskId }"
                @click="handleSelectApproval(approval.taskId)"
              >
                <div class="list-item-head">
                  <StatusTag :status="approval.status" size="sm" />
                  <span class="mono">{{ approval.toolId }}</span>
                  <span class="mono">{{ approval.taskId }}</span>
                </div>
                <div class="list-item-sub">
                  {{ approval.reason || '—' }} · 创建 {{ formatTimestamp(approval.createdAt) || '—' }}
                </div>
              </button>
            </div>
          </StatePanel>
        </section>
      </div>

      <div class="panel-column">
        <section class="panel">
          <header class="panel-header">
            <div class="panel-title-row">
              <h3>审批详情</h3>
              <StatusTag v-if="selectedApproval" :status="selectedApproval.status" size="sm" />
            </div>
            <span class="panel-hint">仅 PENDING 可批准/拒绝，仅 APPROVED 可核销</span>
          </header>
          <p v-if="!selectedApproval" class="empty-hint">从左侧审批列表选择一条任务查看详情并执行审批操作。</p>
          <template v-else>
            <StatePanel
              v-if="governanceStore.approvalError"
              :error="governanceStore.approvalError"
              error-title="审批详情加载失败"
              :show-retry="false"
              compact
            />
            <KeyValueList :items="selectedApprovalItems" :columns="2" />
            <div class="field">
              <span class="field-label">审批参数 params</span>
              <JsonViewer :value="selectedApproval.params" :max-height="180" />
            </div>
            <StatePanel
              v-if="governanceStore.approvalMutationError"
              :error="governanceStore.approvalMutationError"
              error-title="审批操作被拒绝"
              :show-retry="false"
              compact
            />
            <div class="form-actions">
              <button
                type="button"
                class="btn btn--primary"
                :disabled="!canApprove || governanceStore.approvalMutationLoading"
                :title="canApprove ? '批准该审批任务' : '仅 PENDING 状态可批准'"
                @click="handleApprove"
              >
                批准
              </button>
              <button
                type="button"
                class="btn btn--danger"
                :disabled="!canReject || governanceStore.approvalMutationLoading"
                :title="canReject ? '拒绝该审批任务' : '仅 PENDING 状态可拒绝'"
                @click="handleReject"
              >
                拒绝
              </button>
              <button
                type="button"
                class="btn"
                :disabled="!canConsumeApproval || governanceStore.approvalMutationLoading"
                :title="canConsumeApproval ? '核销已批准的审批任务' : '仅 APPROVED 状态可核销'"
                @click="handleConsumeApproval"
              >
                核销
              </button>
              <button
                type="button"
                class="btn btn--ghost"
                :disabled="governanceStore.approvalLoading"
                @click="handleSelectApproval(selectedApproval.taskId)"
              >
                刷新详情
              </button>
            </div>
            <p v-if="selectedApproval.status !== 'PENDING' && selectedApproval.status !== 'APPROVED'" class="field-hint">
              当前状态为 {{ selectedApproval.status }}，批准、拒绝与核销按钮均已禁用。
            </p>
          </template>
        </section>
      </div>
    </div>
  </section>
</template>

<style scoped>
.governance-panel {
  min-width: 0;
}

.decide-form {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.context-fieldset {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin: 0;
  padding: 10px 12px;
  border: 1px solid var(--harness-border);
  border-radius: 6px;
  min-width: 0;
}

.context-fieldset legend {
  padding: 0 4px;
}
</style>
