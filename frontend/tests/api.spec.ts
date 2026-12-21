import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import * as consoleApi from '../src/api/console'
import * as protocolApi from '../src/api/protocol'

type GlobalWithEnv = typeof globalThis & { __HARNESS_ENV__?: Record<string, unknown> }

const LF = String.fromCharCode(10)

function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  })
}

function textResponse(body: string, contentType = 'text/event-stream'): Response {
  return new Response(body, { status: 200, headers: { 'Content-Type': contentType } })
}

describe('console API 封装', () => {
  const fetchMock = vi.fn()

  function lastCall(): { url: string; init: RequestInit; headers: Record<string, string> } {
    const call = fetchMock.mock.calls.at(-1)
    expect(call).toBeDefined()
    return {
      url: String(call![0]),
      init: call![1] as RequestInit,
      headers: (call![1] as RequestInit).headers as Record<string, string>,
    }
  }

  beforeEach(() => {
    localStorage.clear()
    ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {}
    fetchMock.mockReset()
    fetchMock.mockImplementation(() => Promise.resolve(jsonResponse({})))
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
    localStorage.clear()
  })

  it('概览/演示与 Agent 域端点的路径、方法、查询参数与请求体正确', async () => {
    const base = 'http://localhost:8080/api/console'
    await consoleApi.getConsoleOverview()
    expect(lastCall().url).toBe(`${base}/overview`)
    expect(lastCall().init.method).toBe('GET')

    await consoleApi.seedConsoleDemo()
    expect(lastCall().url).toBe(`${base}/demo/seed`)
    expect(lastCall().init.method).toBe('POST')

    await consoleApi.runConsoleScenario('l3-block')
    expect(lastCall().url).toBe(`${base}/demo/scenarios/l3-block`)
    expect(lastCall().init.method).toBe('POST')

    await consoleApi.listAgents()
    expect(lastCall().url).toBe(`${base}/agents`)
    await consoleApi.listAgentExecutions()
    expect(lastCall().url).toBe(`${base}/agents/executions`)

    await consoleApi.submitAgentExecution({ agentId: 'report-gen', input: '生成季度经营报告' })
    expect(lastCall().url).toBe(`${base}/agents/executions`)
    expect(lastCall().init.method).toBe('POST')
    expect(lastCall().init.body).toBe(JSON.stringify({ agentId: 'report-gen', input: '生成季度经营报告' }))

    await consoleApi.getAgentExecution('exec 1')
    expect(lastCall().url).toBe(`${base}/agents/executions/exec%201`)
    await consoleApi.getAgentExecutionEvents('exec-1', { afterSeq: 3 })
    expect(lastCall().url).toBe(`${base}/agents/executions/exec-1/events?afterSeq=3`)
    expect(lastCall().init.method).toBe('GET')
  })

  it('治理域全部端点与路径参数匹配', async () => {
    const base = 'http://localhost:8080/api/console/governance'
    const checks: Array<[() => Promise<unknown>, string, string]> = [
      [() => consoleApi.getGovernanceOverview(), `${base}/overview`, 'GET'],
      [() => consoleApi.listGovernanceTools(), `${base}/tools`, 'GET'],
      [() => consoleApi.getGovernancePolicy(), `${base}/policies`, 'GET'],
      [() => consoleApi.decideGovernance({ subject: { userId: 'u1' }, toolId: 'console_l3_wipe_tool' }), `${base}/decide`, 'POST'],
      [() => consoleApi.listGovernanceDecisions(), `${base}/decisions`, 'GET'],
      [() => consoleApi.getGovernanceDecision('dec-1'), `${base}/decisions/dec-1`, 'GET'],
      [() => consoleApi.listGovernanceCredentials(), `${base}/credentials`, 'GET'],
      [() => consoleApi.issueGovernanceCredential({ toolId: 'console_sink_write_tool' }), `${base}/credentials`, 'POST'],
      [() => consoleApi.consumeGovernanceCredential({ token: 'tok' }), `${base}/credentials/consume`, 'POST'],
      [() => consoleApi.listGovernanceApprovals(), `${base}/approvals`, 'GET'],
      [() => consoleApi.createGovernanceApproval({ toolId: 'console_refund_tool' }), `${base}/approvals`, 'POST'],
      [() => consoleApi.approveGovernanceApproval('task-1', { approver: 'admin' }), `${base}/approvals/task-1/approve`, 'POST'],
      [() => consoleApi.rejectGovernanceApproval('task-1'), `${base}/approvals/task-1/reject`, 'POST'],
      [() => consoleApi.consumeGovernanceApproval('task-1', { executionId: 'exec-1' }), `${base}/approvals/task-1/consume`, 'POST'],
      [() => consoleApi.getGovernanceApproval('task-1'), `${base}/approvals/task-1`, 'GET'],
    ]
    for (const [invoke, expectedUrl, expectedMethod] of checks) {
      await invoke()
      const call = lastCall()
      expect(call.url).toBe(expectedUrl)
      expect(call.init.method).toBe(expectedMethod)
    }
  })

  it('LLM 域端点与计量查询参数正确', async () => {
    const base = 'http://localhost:8080/api/console/llm'
    const checks: Array<[() => Promise<unknown>, string, string]> = [
      [() => consoleApi.getLlmOverview(), `${base}/overview`, 'GET'],
      [() => consoleApi.listLlmKeys(), `${base}/keys`, 'GET'],
      [() => consoleApi.issueLlmKey({ allowedLogicalModels: ['report-gen'] }), `${base}/keys`, 'POST'],
      [() => consoleApi.disableLlmKey('key-1'), `${base}/keys/key-1/disable`, 'POST'],
      [() => consoleApi.enableLlmKey('key-1'), `${base}/keys/key-1/enable`, 'POST'],
      [() => consoleApi.getLlmModels(), `${base}/models`, 'GET'],
      [() => consoleApi.explainLlmRoute({ logicalModel: 'report-gen', scene: 'report-draft' }), `${base}/route/explain`, 'POST'],
      [() => consoleApi.chatWithLlm({ logicalModel: 'report-gen', messages: [{ role: 'user', content: 'hi' }] }), `${base}/chat`, 'POST'],
      [() => consoleApi.getLlmCacheStats(), `${base}/cache/stats`, 'GET'],
      [() => consoleApi.getLlmQuota(), `${base}/quotas`, 'GET'],
    ]
    for (const [invoke, expectedUrl, expectedMethod] of checks) {
      await invoke()
      const call = lastCall()
      expect(call.url).toBe(expectedUrl)
      expect(call.init.method).toBe(expectedMethod)
    }

    await consoleApi.getLlmMetering({ from: '2026-01-01T00:00:00Z', to: '2026-01-02T00:00:00Z', model: 'm1', limit: 20 })
    expect(lastCall().url).toBe(
      `${base}/metering?from=2026-01-01T00%3A00%3A00Z&to=2026-01-02T00%3A00%3A00Z&model=m1&limit=20`,
    )
  })

  it('记忆与知识域端点、筛选参数与清理请求正确', async () => {
    const consoleBase = 'http://localhost:8080/api/console'
    await consoleApi.listMemories({ layer: 'L1', sessionId: 's-1', type: 'note', includeInactive: false })
    expect(lastCall().url).toBe(`${consoleBase}/memories?layer=L1&sessionId=s-1&type=note&includeInactive=false`)
    expect(lastCall().init.method).toBe('GET')

    await consoleApi.getMemoryDetail('mem-1')
    expect(lastCall().url).toBe(`${consoleBase}/memories/mem-1`)

    await consoleApi.cleanupMemories({ sessionId: 's-1' })
    expect(lastCall().url).toBe(`${consoleBase}/memories/cleanup`)
    expect(lastCall().init.method).toBe('POST')
    expect(lastCall().init.body).toBe('{"sessionId":"s-1"}')

    await consoleApi.listMemoryCleanupReports()
    expect(lastCall().url).toBe(`${consoleBase}/memories/cleanup/reports`)

    await consoleApi.getKnowledgeOverview()
    expect(lastCall().url).toBe(`${consoleBase}/knowledge/overview`)

    await consoleApi.getKnowledgeGraph({ topic: '季度', limit: 10, depth: 2 })
    expect(lastCall().url).toBe(`${consoleBase}/knowledge/graph?topic=%E5%AD%A3%E5%BA%A6&limit=10&depth=2`)

    await consoleApi.retrieveKnowledge({ query: '季度经营报告', topK: 3 })
    expect(lastCall().url).toBe(`${consoleBase}/knowledge/retrieve`)
    expect(lastCall().init.method).toBe('POST')
    expect(lastCall().init.body).toBe(JSON.stringify({ query: '季度经营报告', topK: 3 }))
  })

  it('会话调度域端点与请求体正确', async () => {
    const base = 'http://localhost:8080/api/console/sessions'
    const checks: Array<[() => Promise<unknown>, string, string]> = [
      [() => consoleApi.listSessions(), base, 'GET'],
      [() => consoleApi.createSession({ agentId: 'report-gen' }), base, 'POST'],
      [() => consoleApi.getSessionDetail('s-1'), `${base}/s-1`, 'GET'],
      [() => consoleApi.submitSessionCommand('s-1', { input: 'hello' }), `${base}/s-1/commands`, 'POST'],
      [() => consoleApi.sendSessionHeartbeat('s-1', { executionId: 'e-1' }), `${base}/s-1/heartbeat`, 'POST'],
      [() => consoleApi.simulateSessionHeartbeatLoss('s-1'), `${base}/s-1/simulate-heartbeat-loss`, 'POST'],
      [() => consoleApi.recoverSession('s-1'), `${base}/s-1/recover`, 'POST'],
      [() => consoleApi.forceEndSession('s-1', { reason: '手动结束' }), `${base}/s-1/force-end`, 'POST'],
    ]
    for (const [invoke, expectedUrl, expectedMethod] of checks) {
      await invoke()
      const call = lastCall()
      expect(call.url).toBe(expectedUrl)
      expect(call.init.method).toBe(expectedMethod)
    }
    await consoleApi.forceEndSession('s-1', { reason: '手动结束' })
    expect(lastCall().init.body).toBe('{"reason":"手动结束"}')
  })

  it('评测域端点、筛选参数与报告/回归路径正确', async () => {
    const base = 'http://localhost:8080/api/console/evaluation'
    const checks: Array<[() => Promise<unknown>, string, string]> = [
      [() => consoleApi.getEvaluationOverview(), `${base}/overview`, 'GET'],
      [() => consoleApi.listEvaluationDatasets(), `${base}/datasets`, 'GET'],
      [() => consoleApi.createEvaluationDataset({ name: 'ds', layer: 'RAG' }), `${base}/datasets`, 'POST'],
      [() => consoleApi.listEvaluationTasks({ layer: 'AGENT', datasetId: 'ds-1', agentId: 'report-gen' }), `${base}/tasks?layer=AGENT&datasetId=ds-1&agentId=report-gen`, 'GET'],
      [() => consoleApi.createEvaluationTask({ layer: 'AGENT', datasetId: 'ds-1' }), `${base}/tasks`, 'POST'],
      [() => consoleApi.getEvaluationTask('t-1'), `${base}/tasks/t-1`, 'GET'],
      [() => consoleApi.getEvaluationTaskReport('t-1'), `${base}/tasks/t-1/report`, 'GET'],
      [() => consoleApi.rerunEvaluationTask('t-1'), `${base}/tasks/t-1/rerun`, 'POST'],
      [() => consoleApi.getEvaluationBaseline({ layer: 'RAG', datasetId: 'ds-1', agentId: 'report-gen' }), `${base}/baselines?layer=RAG&datasetId=ds-1&agentId=report-gen`, 'GET'],
      [() => consoleApi.getEvaluationTrends({ layer: 'AGENT', agentId: 'report-gen', datasetId: 'ds-1' }), `${base}/history/trends?layer=AGENT&agentId=report-gen&datasetId=ds-1`, 'GET'],
      [() => consoleApi.listRegressionMappings(), `${base}/regression/mappings`, 'GET'],
      [() => consoleApi.createRegressionMapping({ changeType: 'PROMPT', layer: 'AGENT', datasetId: 'ds-1' }), `${base}/regression/mappings`, 'POST'],
      [() => consoleApi.triggerRegression({ changeType: 'PROMPT', agentId: 'report-gen' }), `${base}/regression/trigger`, 'POST'],
      [() => consoleApi.getEvaluationChange('change-1'), `${base}/changes/change-1`, 'GET'],
    ]
    for (const [invoke, expectedUrl, expectedMethod] of checks) {
      await invoke()
      const call = lastCall()
      expect(call.url).toBe(expectedUrl)
      expect(call.init.method).toBe(expectedMethod)
    }
  })

  it('可观测域端点、查询参数与告警评估正确', async () => {
    const base = 'http://localhost:8080/api/console/observability'
    await consoleApi.listObservabilityTraces({ limit: 5, spanLimit: 50 })
    expect(lastCall().url).toBe(`${base}/traces?limit=5&spanLimit=50`)
    await consoleApi.getObservabilityTrace('trace-1')
    expect(lastCall().url).toBe(`${base}/traces/trace-1`)
    await consoleApi.listObservabilityLogs({ traceId: 'trace-1', level: 'ERROR', component: 'agent', limit: 10 })
    expect(lastCall().url).toBe(`${base}/logs?traceId=trace-1&level=ERROR&component=agent&limit=10`)
    await consoleApi.getMetricsSnapshot({ from: 'a', to: 'b' })
    expect(lastCall().url).toBe(`${base}/metrics/snapshot?from=a&to=b`)
    await consoleApi.getMetricsTimeseries({ from: 'a', to: 'b', bucketMs: 30000 })
    expect(lastCall().url).toBe(`${base}/metrics/timeseries?from=a&to=b&bucketMs=30000`)
    await consoleApi.listAuditLogs({ category: 'TOOL_DECISION', traceId: 'tr', executionId: 'ex', limit: 10 })
    expect(lastCall().url).toBe(`${base}/audit?category=TOOL_DECISION&traceId=tr&executionId=ex&limit=10`)
    await consoleApi.getObservabilityAlerts()
    expect(lastCall().url).toBe(`${base}/alerts`)
    expect(lastCall().init.method).toBe('GET')
    await consoleApi.evaluateObservabilityAlerts({ from: 'a', to: 'b' })
    expect(lastCall().url).toBe(`${base}/alerts/evaluate?from=a&to=b`)
    expect(lastCall().init.method).toBe('POST')
    expect(lastCall().init.body).toBeUndefined()
  })

  it('协议控制台域端点与路径参数正确', async () => {
    const base = 'http://localhost:8080/api/console/protocol'
    const checks: Array<[() => Promise<unknown>, string, string]> = [
      [() => consoleApi.getProtocolOverview(), `${base}/overview`, 'GET'],
      [() => consoleApi.listProtocolA2ATasks(), `${base}/a2a/tasks`, 'GET'],
      [() => consoleApi.listProtocolA2AChains(), `${base}/a2a/chains`, 'GET'],
      [() => consoleApi.getProtocolA2AChain('chain-1'), `${base}/a2a/chains/chain-1`, 'GET'],
      [() => consoleApi.triggerProtocolDemoA2AChain({ input: '演示' }), `${base}/demo/a2a-chain`, 'POST'],
      [() => consoleApi.startProtocolDemoAgUiApproval({ input: '退款' }), `${base}/demo/agui-approval`, 'POST'],
      [() => consoleApi.listProtocolAgUiRuns(), `${base}/agui/runs`, 'GET'],
      [() => consoleApi.getProtocolSseConnections(), `${base}/sse/connections`, 'GET'],
    ]
    for (const [invoke, expectedUrl, expectedMethod] of checks) {
      await invoke()
      const call = lastCall()
      expect(call.url).toBe(expectedUrl)
      expect(call.init.method).toBe(expectedMethod)
    }
  })
})

describe('protocol API 封装', () => {
  const fetchMock = vi.fn()

  function lastCall(): { url: string; init: RequestInit; headers: Record<string, string> } {
    const call = fetchMock.mock.calls.at(-1)
    expect(call).toBeDefined()
    return {
      url: String(call![0]),
      init: call![1] as RequestInit,
      headers: (call![1] as RequestInit).headers as Record<string, string>,
    }
  }

  beforeEach(() => {
    localStorage.clear()
    ;(globalThis as GlobalWithEnv).__HARNESS_ENV__ = {}
    fetchMock.mockReset()
    fetchMock.mockImplementation(() => Promise.resolve(jsonResponse({})))
    vi.stubGlobal('fetch', fetchMock)
  })

  afterEach(() => {
    vi.unstubAllGlobals()
    delete (globalThis as GlobalWithEnv).__HARNESS_ENV__
    localStorage.clear()
  })

  it('MCP JSON 与单帧 SSE 两种响应模式均可解析', async () => {
    const base = 'http://localhost:8080/api/protocol/mcp'
    fetchMock.mockResolvedValueOnce(jsonResponse({ jsonrpc: '2.0', id: 1, result: { tools: [] } }))
    const jsonResult = await protocolApi.invokeMcp(protocolApi.buildMcpToolsListRequest(1), {
      agentId: 'agent-1',
      executionId: 'exec-1',
    })
    const jsonCall = lastCall()
    expect(jsonCall.url).toBe(base)
    expect(jsonCall.init.method).toBe('POST')
    expect(jsonCall.headers.Accept).toBe('application/json')
    expect(jsonCall.headers['X-Agent-Id']).toBe('agent-1')
    expect(jsonCall.headers['X-Execution-Id']).toBe('exec-1')
    expect(jsonCall.init.body).toBe('{"jsonrpc":"2.0","id":1,"method":"tools/list"}')
    expect(jsonResult.sse).toBe(false)
    expect(jsonResult.response?.result).toEqual({ tools: [] })

    const sseText = ['event: message', 'data: {"jsonrpc":"2.0","id":2,"result":{"ok":true}}', '', ''].join(LF)
    fetchMock.mockResolvedValueOnce(textResponse(sseText))
    const sseResult = await protocolApi.invokeMcp(
      protocolApi.buildMcpToolsCallRequest('echo', { text: 'hi' }, 2),
      { sse: true },
    )
    const sseCall = lastCall()
    expect(sseCall.headers.Accept).toBe('text/event-stream')
    expect(sseCall.init.body).toBe(
      '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"echo","arguments":{"text":"hi"}}}',
    )
    expect(sseResult.sse).toBe(true)
    expect(sseResult.raw).toBe(sseText)
    expect(sseResult.frame?.event).toBe('message')
    expect(sseResult.response).toEqual({ jsonrpc: '2.0', id: 2, result: { ok: true } })
  })

  it('A2A 端点与查询参数正确', async () => {
    const base = 'http://localhost:8080/api/protocol/a2a'
    await protocolApi.listA2AAgents({ baseUrl: 'http://agent.local' })
    expect(lastCall().url).toBe(`${base}/agents?baseUrl=http%3A%2F%2Fagent.local`)
    expect(lastCall().init.method).toBe('GET')

    await protocolApi.getA2AAgentCard('report-gen')
    expect(lastCall().url).toBe(`${base}/agents/report-gen/card`)

    await protocolApi.sendA2ATask({ targetAgentId: 'report-gen', input: 'hi' })
    expect(lastCall().url).toBe(`${base}/tasks`)
    expect(lastCall().init.method).toBe('POST')
    expect(lastCall().init.body).toBe('{"targetAgentId":"report-gen","input":"hi"}')

    await protocolApi.getA2ATask('task-1')
    expect(lastCall().url).toBe(`${base}/tasks/task-1`)

    await protocolApi.runA2AChain({ input: '解析测评' })
    expect(lastCall().url).toBe(`${base}/chains`)
    expect(lastCall().init.method).toBe('POST')

    await protocolApi.getA2AChain('chain-1')
    expect(lastCall().url).toBe(`${base}/chains/chain-1`)
  })

  it('AG-UI 运行、事件查询与命令端点正确', async () => {
    const base = 'http://localhost:8080/api/protocol/agui'
    await protocolApi.startAgUiRun({ agentId: 'report-gen', input: 'hi' })
    expect(lastCall().url).toBe(`${base}/runs`)
    expect(lastCall().init.method).toBe('POST')
    expect(lastCall().init.body).toBe('{"agentId":"report-gen","input":"hi"}')

    await protocolApi.getAgUiEvents('exec-1')
    expect(lastCall().url).toBe(`${base}/runs/exec-1/events`)
    expect(lastCall().init.method).toBe('GET')

    await protocolApi.sendAgUiCommand('exec-1', { type: 'confirm-approval', approvalTaskId: 'task-1' })
    expect(lastCall().url).toBe(`${base}/runs/exec-1/commands`)
    expect(lastCall().init.method).toBe('POST')
    expect(lastCall().init.body).toBe('{"type":"confirm-approval","approvalTaskId":"task-1"}')
    expect(lastCall().headers['Content-Type']).toBe('application/json')

    await protocolApi.sendAgUiCommand('exec-1', '{"type":"interrupt"}')
    expect(lastCall().init.body).toBe('{"type":"interrupt"}')
  })

  it('SSE 端点构造与客户端工厂使用正确的 URL 与续传请求头', async () => {
    expect(protocolApi.protocolSseEndpoint('exec 1')).toBe('/api/protocol/sse/exec%201')
    expect(protocolApi.agUiEventsEndpoint('exec-1')).toBe('/api/protocol/agui/runs/exec-1/events')
    expect(protocolApi.agUiEventStreamEndpoint('exec-1')).toBe('/api/protocol/agui/runs/exec-1/events/stream')
    expect(protocolApi.agUiCommandsEndpoint('exec-1')).toBe('/api/protocol/agui/runs/exec-1/commands')

    const emptyStream = () =>
      new Response(
        new ReadableStream<Uint8Array>({
          start(controller) {
            controller.close()
          },
        }),
        { status: 200, headers: { 'Content-Type': 'text/event-stream' } },
      )

    fetchMock.mockImplementationOnce(() => Promise.resolve(emptyStream()))
    await new Promise<void>((resolve) => {
      protocolApi.createProtocolSseClient('exec-1', {
        lastEventId: 'exec-1:4',
        onClose: () => resolve(),
      })
    })
    const sseCall = lastCall()
    expect(sseCall.url).toBe('http://localhost:8080/api/protocol/sse/exec-1')
    expect(sseCall.headers.Accept).toBe('text/event-stream')
    expect(sseCall.headers['Last-Event-ID']).toBe('exec-1:4')

    fetchMock.mockImplementationOnce(() => Promise.resolve(emptyStream()))
    await new Promise<void>((resolve) => {
      protocolApi.createAgUiEventStream('exec-2', { onClose: () => resolve() })
    })
    const agUiCall = lastCall()
    expect(agUiCall.url).toBe('http://localhost:8080/api/protocol/agui/runs/exec-2/events/stream')
    expect(agUiCall.headers['Last-Event-ID']).toBeUndefined()
  })
})
