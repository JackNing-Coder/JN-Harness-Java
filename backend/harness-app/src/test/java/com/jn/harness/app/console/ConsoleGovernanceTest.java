package com.jn.harness.app.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.app.console.journal.ConsoleDecisionJournal;
import com.jn.harness.app.console.journal.ConsoleDecisionJournal.ContextSnapshot;
import com.jn.harness.app.console.journal.ConsoleDecisionJournal.DecisionRecord;
import com.jn.harness.app.console.journal.ConsoleDecisionJournal.RingStep;
import com.jn.harness.app.console.journal.ConsoleCredentialJournal;
import com.jn.harness.app.console.journal.SubjectSnapshot;
import com.jn.harness.app.web.TraceFilter;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具治理控制台集成测试：覆盖判定日志容量与租户隔离、概览/工具/策略视图、
 * 八环短路与归一化状态、一次性凭据签发/核销/重放/篡改与人工审批生命周期。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ConsoleGovernanceTest {

    private static final String BASE = "/api/console/governance";
    private static final String L3_TOOL = "console_l3_wipe_tool";
    private static final String[] RINGS = {
            "1:blacklist", "2:registration", "3:role-risk", "4:tenant-ownership",
            "5:params-constraints", "6:quota", "7:taint-sink", "8:approval"
    };

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private GovernanceFacade governanceFacade;

    @Autowired
    private AuditService auditService;

    @Autowired
    private ConsoleDecisionJournal decisionJournal;

    @Autowired
    private ConsoleCredentialJournal credentialJournal;

    @BeforeEach
    void ensureL3ToolRegistered() {
        if (!governanceFacade.registry().isPlanOnly(L3_TOOL)) {
            governanceFacade.registry().register(new ToolDefinition(
                    L3_TOOL,
                    "高危清库工具",
                    "演示用 L3 高危工具，仅计划输出",
                    Map.of(
                            "type", "object",
                            "properties", Map.of("target", Map.of("type", "string")),
                            "required", List.of("target")),
                    RiskLevel.L3,
                    ToolRegistry.requiredGuardrails("destructive", "irreversible", "cluster", "CONFIDENTIAL", false),
                    "tenant",
                    true));
        }
    }

    @Test
    void decisionJournalRetainsLatestHundredAndCrossTenantDetailReturnsNotFound() throws Exception {
        String tenant = uniqueTenant("gov-journal");
        String otherTenant = uniqueTenant("gov-journal-other");
        for (int i = 0; i < 105; i++) {
            decisionJournal.append(minimalRecord(tenant, "journal-decision-" + i));
        }
        assertEquals(ConsoleDecisionJournal.MAX_RECORDS_PER_TENANT, decisionJournal.countForTenant(tenant));
        List<DecisionRecord> records = decisionJournal.listForTenant(tenant);
        assertEquals(100, records.size());
        assertEquals("journal-decision-104", records.get(0).decisionId(), "列表最新在前");
        assertEquals("journal-decision-5", records.get(99).decisionId(), "超出上限时淘汰最旧记录");
        assertTrue(decisionJournal.find(tenant, "journal-decision-0").isEmpty());
        assertTrue(decisionJournal.find(otherTenant, "journal-decision-104").isEmpty(), "跨租户日志不可见");

        MvcResult listResult = getCall("/decisions", tenant);
        assertEquals(200, listResult.getResponse().getStatus());
        JsonNode listBody = json(listResult);
        assertEquals(100, listBody.path("total").asInt());
        assertEquals(100, listBody.path("items").size());
        assertEquals("journal-decision-104", listBody.path("items").get(0).path("decisionId").asText());

        MvcResult crossResult = getCall("/decisions/journal-decision-104", otherTenant);
        assertEquals(404, crossResult.getResponse().getStatus());
        assertError(crossResult, 40400, "NOT_FOUND");

        MvcResult ownerResult = getCall("/decisions/journal-decision-104", tenant);
        assertEquals(200, ownerResult.getResponse().getStatus());
        assertEquals("journal-decision-104", json(ownerResult).path("decisionId").asText());
    }

    @Test
    void overviewToolsAndPoliciesExposeRegistryAndPolicyState() throws Exception {
        String tenant = uniqueTenant("gov-overview");

        MvcResult overviewResult = getCall("/overview", tenant);
        assertEquals(200, overviewResult.getResponse().getStatus());
        JsonNode overview = json(overviewResult);
        assertTrue(overview.path("policyVersion").asLong() >= 1L);
        assertTrue(overview.path("executableToolCount").asInt() >= 5, "平台工具应至少注册 5 个可执行工具");
        assertTrue(overview.path("planOnlyToolCount").asInt() >= 1, "L3 工具应为仅计划输出");
        assertEquals(overview.path("executableToolCount").asInt() + overview.path("planOnlyToolCount").asInt(),
                overview.path("toolCount").asInt());
        assertEquals(0, overview.path("decisionCount").asInt());
        assertEquals(0, overview.path("credentialCount").asInt());
        assertEquals(0, overview.path("pendingApprovalCount").asInt());
        assertEquals(8, overview.path("rings").size());
        assertEquals("1:blacklist", overview.path("rings").get(0).asText());
        assertEquals("8:approval", overview.path("rings").get(7).asText());

        MvcResult toolsResult = getCall("/tools", tenant);
        assertEquals(200, toolsResult.getResponse().getStatus());
        JsonNode toolsBody = json(toolsResult);
        assertEquals(toolsBody.path("items").size(), toolsBody.path("total").asInt());
        JsonNode items = toolsBody.path("items");

        JsonNode reportTool = findTool(items, "report_generate");
        assertNotNull(reportTool, "工具注册表应包含 report_generate");
        assertFalse(reportTool.path("planOnly").asBoolean());
        assertEquals("L1", reportTool.path("riskLevel").asText());
        assertEquals("REVERSIBLE_WRITE", reportTool.path("derivedAction").asText());
        assertTrue(reportTool.path("sink").asBoolean(), "L1 非只读工具应视为敏感汇点");
        assertFalse(reportTool.path("guardrails").path("side_effect").asText().isBlank());

        JsonNode l3Tool = findTool(items, L3_TOOL);
        assertNotNull(l3Tool, "工具注册表应包含演示 L3 工具");
        assertTrue(l3Tool.path("planOnly").asBoolean());
        assertEquals("L3", l3Tool.path("riskLevel").asText());
        assertEquals("PLAN_ONLY", l3Tool.path("derivedAction").asText());

        MvcResult policiesResult = getCall("/policies", tenant);
        assertEquals(200, policiesResult.getResponse().getStatus());
        JsonNode policies = json(policiesResult);
        assertTrue(policies.path("version").asLong() >= 1L);
        assertTrue(policies.path("rules").size() >= 5, "默认策略包应包含 6 条访问规则");
        assertTrue(policies.path("alerts").isArray());
        assertTrue(containsText(policies.path("blacklist"), "shell_exec"));
    }

    @Test
    void l3ToolShortCircuitsAtRingTwoAndRecordsDecision() throws Exception {
        String tenant = uniqueTenant("gov-l3");
        String otherTenant = uniqueTenant("gov-l3-other");
        String executionId = "exec-l3-" + uniqueSuffix();
        Map<String, Object> body = Map.of(
                "toolId", L3_TOOL,
                "params", Map.of("target", "prod-db"),
                "executionId", executionId);

        MvcResult result = postJson("/decide", tenant, null, body);
        assertEquals(200, result.getResponse().getStatus());
        JsonNode decision = json(result);
        String decisionId = decision.path("decisionId").asText();
        assertFalse(decisionId.isBlank());
        assertEquals("DENY", decision.path("effect").asText());
        assertEquals("PLAN_ONLY", decision.path("conclusion").asText());
        assertEquals("TOOL_L3_FORBIDDEN", decision.path("errorCode").asText());
        assertEquals(40303, decision.path("code").asInt());
        assertEquals("2:registration", decision.path("hitRing").asText());
        assertEquals("L3", decision.path("riskLevel").asText());
        assertEquals("PLAN_ONLY", decision.path("derivedAction").asText());
        assertEquals(tenant, decision.path("tenantId").asText());
        assertEquals(executionId, decision.path("executionId").asText());
        assertTrue(decision.path("credential").isMissingNode(), "拒绝判定不得返回凭据");

        JsonNode ringTrace = decision.path("ringTrace");
        assertEquals(8, ringTrace.size());
        assertRing(ringTrace, 0, RINGS[0], "PASSED");
        assertRing(ringTrace, 1, RINGS[1], "SHORT_CIRCUITED");
        for (int i = 2; i < 8; i++) {
            assertRing(ringTrace, i, RINGS[i], "NOT_EXECUTED");
        }

        MvcResult crossResult = getCall("/decisions/" + decisionId, otherTenant);
        assertEquals(404, crossResult.getResponse().getStatus());
        assertError(crossResult, 40400, "NOT_FOUND");

        MvcResult ownerResult = getCall("/decisions/" + decisionId, tenant);
        assertEquals(200, ownerResult.getResponse().getStatus());
        JsonNode saved = json(ownerResult);
        assertEquals("DENY", saved.path("effect").asText());
        assertEquals("TOOL_L3_FORBIDDEN", saved.path("errorCode").asText());

        boolean audited = auditService.findAll().stream()
                .anyMatch(record -> tenant.equals(record.tenantId())
                        && AuditService.CATEGORY_TOOL_DECISION.equals(record.category())
                        && decisionId.equals(String.valueOf(record.detail().get("decisionId")))
                        && "governance.decide".equals(String.valueOf(record.detail().get("action"))));
        assertTrue(audited, "判定模拟应写入 TOOL_DECISION 审计记录");
    }

    @Test
    void taintedParamsToSinkAreDeniedAtRingSeven() throws Exception {
        String tenant = uniqueTenant("gov-taint");
        Map<String, Object> body = Map.of(
                "toolId", "report_generate",
                "params", Map.of("title", "污点报告", "content", "外部抓取内容"),
                "subject", Map.of("agentId", "console-taint-agent"),
                "context", Map.of("tainted", true));

        MvcResult result = postJson("/decide", tenant, null, body);
        assertEquals(200, result.getResponse().getStatus());
        JsonNode decision = json(result);
        assertEquals("DENY", decision.path("effect").asText());
        assertEquals("DENY", decision.path("conclusion").asText());
        assertEquals("FORBIDDEN", decision.path("errorCode").asText());
        assertEquals(40301, decision.path("code").asInt());
        assertEquals("7:taint-sink", decision.path("hitRing").asText());
        assertEquals("taint-sink", decision.path("hitRuleId").asText());
        assertTrue(decision.path("credential").isMissingNode());

        JsonNode ringTrace = decision.path("ringTrace");
        assertEquals(8, ringTrace.size());
        for (int i = 0; i < 6; i++) {
            assertRing(ringTrace, i, RINGS[i], "PASSED");
        }
        assertRing(ringTrace, 6, RINGS[6], "SHORT_CIRCUITED");
        assertRing(ringTrace, 7, RINGS[7], "NOT_EXECUTED");
    }

    @Test
    void normalL1DecisionPassesAllRingsAndExposesCredentialOnce() throws Exception {
        String tenant = uniqueTenant("gov-l1");
        String traceId = "trace-l1-" + uniqueSuffix();
        String executionId = "exec-l1-" + uniqueSuffix();
        Map<String, Object> body = Map.of(
                "toolId", "report_generate",
                "params", Map.of("title", "季度经营报告", "content", "本季度经营概览"),
                "executionId", executionId,
                "subject", Map.of("agentId", "console-report-agent"));

        MvcResult result = postJson("/decide", tenant, traceId, body);
        assertEquals(200, result.getResponse().getStatus());
        JsonNode decision = json(result);
        String decisionId = decision.path("decisionId").asText();
        assertEquals("ALLOW", decision.path("effect").asText());
        assertEquals("ALLOW", decision.path("conclusion").asText());
        assertTrue(decision.path("errorCode").isMissingNode());
        assertTrue(decision.path("hitRing").isMissingNode());
        assertTrue(decision.path("approvalTaskId").isMissingNode());
        assertEquals(traceId, decision.path("traceId").asText());
        assertEquals(executionId, decision.path("executionId").asText());

        JsonNode ringTrace = decision.path("ringTrace");
        assertEquals(8, ringTrace.size());
        for (int i = 0; i < 8; i++) {
            assertRing(ringTrace, i, RINGS[i], "PASSED");
        }

        JsonNode credential = decision.path("credential");
        assertFalse(credential.isMissingNode(), "ALLOW 判定应返回一次性凭据明文");
        String token = credential.path("token").asText();
        String credentialId = decision.path("credentialId").asText();
        assertTrue(token.startsWith("cred.v1."));
        assertFalse(credentialId.isBlank());
        assertEquals(credentialId, credential.path("credentialId").asText());
        assertEquals(token.substring(0, 12) + "***", credential.path("maskedToken").asText());
        assertEquals(tenant + ":console-report-agent", credential.path("audience").asText());
        assertEquals(tenant, credential.path("tenantId").asText());
        assertEquals("report_generate", credential.path("toolId").asText());
        assertEquals(traceId, credential.path("traceId").asText());
        assertEquals(executionId, credential.path("executionId").asText());
        assertEquals("ISSUED", credential.path("status").asText());

        MvcResult detailResult = getCall("/decisions/" + decisionId, tenant);
        assertEquals(200, detailResult.getResponse().getStatus());
        String detailRaw = raw(detailResult);
        assertFalse(detailRaw.contains(token), "判定详情不得包含凭据明文");
        JsonNode detailBody = json(detailResult);
        assertFalse(detailBody.has("token"));
        assertFalse(detailBody.has("credential"));
        assertEquals(credentialId, detailBody.path("credentialId").asText());

        MvcResult credentialsResult = getCall("/credentials", tenant);
        assertEquals(200, credentialsResult.getResponse().getStatus());
        String credentialsRaw = raw(credentialsResult);
        assertFalse(credentialsRaw.contains(token), "凭据列表不得包含凭据明文");
        JsonNode credentialItems = json(credentialsResult).path("items");
        JsonNode item = findByField(credentialItems, "credentialId", credentialId);
        assertNotNull(item, "凭据日志应记录判定签发的凭据元数据");
        assertFalse(item.has("token"));
        assertFalse(item.has("tokenDigest"));
        assertEquals(token.substring(0, 12) + "***", item.path("maskedToken").asText());
        assertEquals("ISSUED", item.path("status").asText());

        List<AuditRecord> tenantAudits = auditService.findAll().stream()
                .filter(record -> tenant.equals(record.tenantId()))
                .toList();
        assertTrue(tenantAudits.stream().anyMatch(record ->
                AuditService.CATEGORY_TOOL_DECISION.equals(record.category())
                        && decisionId.equals(String.valueOf(record.detail().get("decisionId")))));
        for (AuditRecord record : tenantAudits) {
            assertFalse(record.summary().contains(token), "审计摘要不得包含凭据明文");
            for (Object value : record.detail().values()) {
                if (value != null) {
                    assertFalse(String.valueOf(value).contains(token), "审计明细不得包含凭据明文");
                }
            }
        }
    }

    @Test
    void credentialIssueConsumeReplayTamperAndSubjectOverrideFlow() throws Exception {
        String tenant = uniqueTenant("gov-cred");
        String executionId = "exec-cred-" + uniqueSuffix();
        String traceId = "trace-cred-" + uniqueSuffix();
        Map<String, Object> params = Map.of("title", "凭据演示", "content", "报告内容");

        MvcResult issueResult = postJson("/credentials", tenant, null, Map.of(
                "toolId", "report_generate",
                "params", params,
                "executionId", executionId,
                "traceId", traceId,
                "subject", Map.of("agentId", "console-cred-agent")));
        assertEquals(200, issueResult.getResponse().getStatus());
        JsonNode issued = json(issueResult);
        String token = issued.path("token").asText();
        String credentialId = issued.path("credentialId").asText();
        assertTrue(token.startsWith("cred.v1."));
        assertFalse(credentialId.isBlank());
        assertEquals("ISSUED", issued.path("status").asText());
        assertEquals(tenant + ":console-cred-agent", issued.path("audience").asText());
        assertEquals(executionId, issued.path("executionId").asText());
        assertEquals(traceId, issued.path("traceId").asText());

        MvcResult listResult = getCall("/credentials", tenant);
        assertEquals(200, listResult.getResponse().getStatus());
        assertFalse(raw(listResult).contains(token), "凭据列表不得包含明文 token");
        JsonNode listItems = json(listResult).path("items");
        JsonNode issuedItem = findByField(listItems, "credentialId", credentialId);
        assertNotNull(issuedItem);
        assertFalse(issuedItem.has("token"));
        assertEquals(token.substring(0, 12) + "***", issuedItem.path("maskedToken").asText());
        assertEquals("ISSUED", issuedItem.path("status").asText());
        for (JsonNode item : listItems) {
            assertFalse(item.has("token"), "凭据元数据列表任何条目都不得包含 token 字段");
        }

        MvcResult tamperResult = postJson("/credentials/consume", tenant, null, Map.of(
                "token", token,
                "toolId", "report_generate",
                "params", Map.of("title", "篡改标题", "content", "报告内容"),
                "traceId", traceId));
        assertEquals(401, tamperResult.getResponse().getStatus());
        assertError(tamperResult, 40104, "CREDENTIAL_MISMATCH");

        MvcResult overrideResult = postJson("/credentials/consume", tenant, null, Map.of(
                "token", token,
                "toolId", "report_generate",
                "params", params,
                "traceId", traceId,
                "subject", Map.of("agentId", "other-agent")));
        assertEquals(401, overrideResult.getResponse().getStatus());
        assertError(overrideResult, 40104, "CREDENTIAL_MISMATCH");

        MvcResult consumeResult = postJson("/credentials/consume", tenant, null, Map.of(
                "token", token,
                "toolId", "report_generate",
                "params", params,
                "traceId", traceId));
        assertEquals(200, consumeResult.getResponse().getStatus(), "篡改与主体覆盖失败不应消耗凭据");
        JsonNode consumed = json(consumeResult);
        assertEquals("CONSUMED", consumed.path("status").asText());
        assertEquals(credentialId, consumed.path("credentialId").asText());
        assertEquals(tenant, consumed.path("tenantId").asText());
        assertEquals("console-cred-agent", consumed.path("agentId").asText());
        assertFalse(consumed.path("consumedAt").isMissingNode());

        JsonNode consumedItem = findByField(json(getCall("/credentials", tenant)).path("items"),
                "credentialId", credentialId);
        assertNotNull(consumedItem);
        assertEquals("CONSUMED", consumedItem.path("status").asText());
        assertFalse(consumedItem.path("consumedAt").isMissingNode());

        MvcResult replayResult = postJson("/credentials/consume", tenant, null, Map.of(
                "token", token,
                "toolId", "report_generate",
                "params", params,
                "traceId", traceId));
        assertEquals(401, replayResult.getResponse().getStatus());
        assertError(replayResult, 40105, "CREDENTIAL_REPLAYED");

        String traceId2 = "trace-decide-" + uniqueSuffix();
        Map<String, Object> decidedParams = Map.of("title", "判定凭据", "content", "判定内容");
        MvcResult decideResult = postJson("/decide", tenant, traceId2, Map.of(
                "toolId", "report_generate",
                "params", decidedParams,
                "subject", Map.of("agentId", "console-cred-agent")));
        assertEquals(200, decideResult.getResponse().getStatus());
        JsonNode decided = json(decideResult);
        JsonNode decisionCredential = decided.path("credential");
        assertFalse(decisionCredential.isMissingNode());
        String token2 = decisionCredential.path("token").asText();
        String credentialId2 = decisionCredential.path("credentialId").asText();
        assertEquals(decided.path("credentialId").asText(), credentialId2);

        MvcResult consumeResult2 = postJson("/credentials/consume", tenant, null, Map.of(
                "token", token2,
                "toolId", "report_generate",
                "params", decidedParams,
                "traceId", traceId2));
        assertEquals(200, consumeResult2.getResponse().getStatus());
        JsonNode consumed2 = json(consumeResult2);
        assertEquals("CONSUMED", consumed2.path("status").asText());
        assertEquals(credentialId2, consumed2.path("credentialId").asText());
    }

    @Test
    void approvalLifecycleApproveConsumeRejectAndCrossTenantIsolation() throws Exception {
        String tenant = uniqueTenant("gov-approval");
        String otherTenant = uniqueTenant("gov-approval-other");
        String refundTool = "console_refund_tool";
        String executionId = "exec-approval-" + uniqueSuffix();

        MvcResult createResult = postJson("/approvals", tenant, null, Map.of(
                "executionId", executionId,
                "agentId", "console-approval-agent",
                "toolId", refundTool,
                "params", Map.of("orderId", "order-1", "amount", 100),
                "reason", "退款审批演示"));
        assertEquals(200, createResult.getResponse().getStatus());
        JsonNode created = json(createResult);
        String taskId = created.path("taskId").asText();
        assertFalse(taskId.isBlank());
        assertEquals("PENDING", created.path("status").asText());
        assertEquals(tenant, created.path("tenantId").asText());
        assertEquals(executionId, created.path("executionId").asText());
        assertEquals("console-approval-agent", created.path("agentId").asText());
        assertEquals(refundTool, created.path("toolId").asText());

        MvcResult listResult = getCall("/approvals", tenant);
        assertEquals(200, listResult.getResponse().getStatus());
        assertNotNull(findByField(json(listResult).path("items"), "taskId", taskId));

        MvcResult ownerDetail = getCall("/approvals/" + taskId, tenant);
        assertEquals(200, ownerDetail.getResponse().getStatus());
        assertEquals("PENDING", json(ownerDetail).path("status").asText());

        MvcResult crossDetail = getCall("/approvals/" + taskId, otherTenant);
        assertEquals(404, crossDetail.getResponse().getStatus());
        assertError(crossDetail, 40400, "NOT_FOUND");

        MvcResult crossApprove = postJson("/approvals/" + taskId + "/approve", otherTenant, null,
                Map.of("approver", "intruder"));
        assertEquals(404, crossApprove.getResponse().getStatus());
        assertError(crossApprove, 40400, "NOT_FOUND");

        MvcResult approveResult = postJson("/approvals/" + taskId + "/approve", tenant, null,
                Map.of("approver", "admin-user"));
        assertEquals(200, approveResult.getResponse().getStatus());
        JsonNode approved = json(approveResult);
        assertEquals("APPROVED", approved.path("status").asText());
        assertEquals("admin-user", approved.path("approver").asText());
        assertFalse(approved.path("resolvedAt").isMissingNode());

        MvcResult approveAgain = postJson("/approvals/" + taskId + "/approve", tenant, null,
                Map.of("approver", "admin-user"));
        assertEquals(409, approveAgain.getResponse().getStatus());
        assertError(approveAgain, 40904, "INVALID_STATE_TRANSITION");

        MvcResult consumeResult = postJson("/approvals/" + taskId + "/consume", tenant, null,
                Map.of("executionId", executionId, "toolId", refundTool));
        assertEquals(200, consumeResult.getResponse().getStatus());
        JsonNode consumed = json(consumeResult);
        assertEquals("CONSUMED", consumed.path("status").asText());
        assertEquals(taskId, consumed.path("taskId").asText());

        MvcResult consumeAgain = postJson("/approvals/" + taskId + "/consume", tenant, null,
                Map.of("executionId", executionId, "toolId", refundTool));
        assertEquals(403, consumeAgain.getResponse().getStatus());
        assertError(consumeAgain, 40305, "APPROVAL_REJECTED");

        MvcResult createSecond = postJson("/approvals", tenant, null, Map.of(
                "executionId", "exec-approval2-" + uniqueSuffix(),
                "agentId", "console-approval-agent",
                "toolId", refundTool,
                "params", Map.of("orderId", "order-2", "amount", 100),
                "reason", "退款审批演示"));
        assertEquals(200, createSecond.getResponse().getStatus());
        String taskId2 = json(createSecond).path("taskId").asText();
        assertFalse(taskId2.isBlank());

        MvcResult rejectResult = postJson("/approvals/" + taskId2 + "/reject", tenant, null,
                Map.of("approver", "reviewer"));
        assertEquals(200, rejectResult.getResponse().getStatus());
        JsonNode rejected = json(rejectResult);
        assertEquals("REJECTED", rejected.path("status").asText());
        assertEquals("reviewer", rejected.path("approver").asText());

        MvcResult rejectAgain = postJson("/approvals/" + taskId2 + "/reject", tenant, null, Map.of());
        assertEquals(409, rejectAgain.getResponse().getStatus());
        assertError(rejectAgain, 40904, "INVALID_STATE_TRANSITION");

        MvcResult consumeRejected = postJson("/approvals/" + taskId2 + "/consume", tenant, null,
                Map.of("executionId", "exec-approval2-ignored", "toolId", refundTool));
        assertEquals(403, consumeRejected.getResponse().getStatus());
        assertError(consumeRejected, 40305, "APPROVAL_REJECTED");

        List<AuditRecord> approvalAudits = auditService.findByCategory(AuditService.CATEGORY_APPROVAL).stream()
                .filter(record -> tenant.equals(record.tenantId()))
                .toList();
        assertTrue(hasApprovalAudit(approvalAudits, "governance.approval.create", taskId));
        assertTrue(hasApprovalAudit(approvalAudits, "governance.approval.approve", taskId));
        assertTrue(hasApprovalAudit(approvalAudits, "governance.approval.consume", taskId));
        assertTrue(hasApprovalAudit(approvalAudits, "governance.approval.reject", taskId2));
        assertTrue(hasApprovalAudit(approvalAudits, "governance.approval.consume", taskId2));
    }

    @Test
    void l2DecisionRequiresApprovalAndPassesAfterApproval() throws Exception {
        String tenant = uniqueTenant("gov-l2");
        Map<String, Object> body = Map.of(
                "toolId", "jmeter_stress_trigger",
                "params", Map.of("target", "https://example.test/api"),
                "subject", Map.of("role", "TENANT_ADMIN"));

        MvcResult firstResult = postJson("/decide", tenant, null, body);
        assertEquals(200, firstResult.getResponse().getStatus());
        JsonNode first = json(firstResult);
        String taskId = first.path("approvalTaskId").asText();
        assertFalse(taskId.isBlank(), "L2 判定应自动创建审批任务");
        assertEquals("REQUIRE_APPROVAL", first.path("effect").asText());
        assertEquals("REQUIRE_APPROVAL", first.path("conclusion").asText());
        assertEquals("APPROVAL_REQUIRED", first.path("errorCode").asText());
        assertEquals(40901, first.path("code").asInt());
        assertEquals("8:approval", first.path("hitRing").asText());
        assertTrue(first.path("credential").isMissingNode(), "待审批判定不得签发凭据");

        JsonNode firstRings = first.path("ringTrace");
        assertEquals(8, firstRings.size());
        for (int i = 0; i < 7; i++) {
            assertRing(firstRings, i, RINGS[i], "PASSED");
        }
        assertRing(firstRings, 7, RINGS[7], "SHORT_CIRCUITED");

        MvcResult approveResult = postJson("/approvals/" + taskId + "/approve", tenant, null,
                Map.of("approver", "admin-user"));
        assertEquals(200, approveResult.getResponse().getStatus());
        assertEquals("APPROVED", json(approveResult).path("status").asText());

        Map<String, Object> approvedBody = Map.of(
                "toolId", "jmeter_stress_trigger",
                "params", Map.of("target", "https://example.test/api"),
                "subject", Map.of("role", "TENANT_ADMIN"),
                "context", Map.of("approvalTaskId", taskId));
        MvcResult secondResult = postJson("/decide", tenant, null, approvedBody);
        assertEquals(200, secondResult.getResponse().getStatus());
        JsonNode second = json(secondResult);
        assertEquals("ALLOW", second.path("effect").asText());
        assertEquals("ALLOW", second.path("conclusion").asText());
        assertEquals(taskId, second.path("approvalTaskId").asText());
        assertEquals("8:approval", second.path("hitRing").asText());
        assertTrue(second.path("credential").path("token").asText().startsWith("cred.v1."),
                "审批通过后应签发一次性凭据");

        JsonNode secondRings = second.path("ringTrace");
        assertEquals(8, secondRings.size());
        for (int i = 0; i < 8; i++) {
            assertRing(secondRings, i, RINGS[i], "PASSED");
        }
    }

    // ------------------------------------------------------------------ 辅助方法

    private DecisionRecord minimalRecord(String tenantId, String decisionId) {
        SubjectSnapshot subject = new SubjectSnapshot("user-1", "console-agent", tenantId,
                ActorRole.TENANT_USER, "chain-console-agent", 0, Set.of("*"), Set.of("*"), 1000L);
        ContextSnapshot context = new ContextSnapshot(false, false, null, 100_000L, null, null, null);
        return new DecisionRecord(
                decisionId,
                tenantId,
                "report_generate",
                "digest-" + decisionId,
                subject,
                context,
                "DENY",
                "DENY",
                "READ",
                "L1",
                "测试判定",
                null,
                null,
                null,
                null,
                List.of(new RingStep("1:blacklist", "PASSED")),
                null,
                null,
                "trace-" + decisionId,
                "exec-" + decisionId,
                Instant.now());
    }

    private MvcResult getCall(String path, String tenantId) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.get(BASE + path)
                        .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                        .header(TraceFilter.HEADER_USER_ID, "console-user"))
                .andReturn();
    }

    private MvcResult postJson(String path, String tenantId, String traceId, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.post(BASE + path)
                .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                .header(TraceFilter.HEADER_USER_ID, "console-user")
                .contentType(MediaType.APPLICATION_JSON);
        if (traceId != null) {
            builder.header(TraceFilter.HEADER_TRACE_ID, traceId);
        }
        if (body != null) {
            builder.content(objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(builder).andReturn();
    }

    private String raw(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(raw(result));
    }

    private void assertError(MvcResult result, int code, String errorCode) throws Exception {
        JsonNode error = json(result).path("error");
        assertEquals(code, error.path("code").asInt());
        assertEquals(errorCode, error.path("errorCode").asText());
    }

    private static void assertRing(JsonNode ringTrace, int index, String expectedRing, String expectedStatus) {
        JsonNode step = ringTrace.get(index);
        assertNotNull(step, "缺少第 " + index + " 环");
        assertEquals(expectedRing, step.path("ring").asText());
        assertEquals(expectedStatus, step.path("status").asText());
    }

    private static JsonNode findTool(JsonNode items, String toolId) {
        if (items == null || !items.isArray()) {
            return null;
        }
        for (JsonNode item : items) {
            if (toolId.equals(item.path("toolId").asText())) {
                return item;
            }
        }
        return null;
    }

    private static JsonNode findByField(JsonNode items, String field, String value) {
        if (items == null || !items.isArray()) {
            return null;
        }
        for (JsonNode item : items) {
            if (value.equals(item.path(field).asText())) {
                return item;
            }
        }
        return null;
    }

    private static boolean containsText(JsonNode arrayNode, String text) {
        if (arrayNode == null || !arrayNode.isArray()) {
            return false;
        }
        for (JsonNode element : arrayNode) {
            if (text.equals(element.asText())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasApprovalAudit(List<AuditRecord> records, String action, String taskId) {
        return records.stream().anyMatch(record ->
                action.equals(String.valueOf(record.detail().get("action")))
                        && taskId.equals(String.valueOf(record.detail().get("taskId"))));
    }

    private static String uniqueTenant(String prefix) {
        return prefix + "-" + uniqueSuffix();
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
