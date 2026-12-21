package com.jn.harness.app.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.app.web.TraceFilter;
import com.jn.harness.session.model.ExecutionState;
import com.jn.harness.session.model.ExecutionStatus;
import com.jn.harness.session.model.RecoveryEvent;
import com.jn.harness.session.model.SessionCommand;
import com.jn.harness.session.queue.SessionCommandQueue;
import com.jn.harness.session.service.SessionRegistry;
import com.jn.harness.session.service.SessionScheduler;
import com.jn.harness.session.state.SessionStateStore;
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
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话调度控制台集成测试：覆盖演示会话创建与租户隔离、命令提交后的终态与流转历史合并、
 * 实时队列与租约视图、心跳/心跳丢失模拟/恢复/强制结束以及跨租户 404。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class ConsoleSessionTest {

    private static final String SESSIONS_BASE = "/api/console/sessions";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private AgentCatalog agentCatalog;

    @Autowired
    private SessionScheduler scheduler;

    @Autowired
    private SessionCommandQueue sessionCommandQueue;

    @Autowired
    private SessionRegistry sessionRegistry;

    @Autowired
    private SessionStateStore sessionStateStore;

    // ------------------------------------------------------------------ 6.1 创建会话与详情

    @Test
    void createSessionRecordsHistoryAndIsolatesTenants() throws Exception {
        String tenant = uniqueTenant("sess-create");
        String otherTenant = uniqueTenant("sess-other");

        MvcResult createResult = postJson(SESSIONS_BASE, tenant, null, Map.of("agentId", AgentCatalog.REPORT_GEN));
        assertEquals(200, createResult.getResponse().getStatus());
        JsonNode created = json(createResult);
        String sessionId = created.path("sessionId").asText();
        assertFalse(sessionId.isBlank(), "创建会话应返回 sessionId");
        assertEquals(tenant, created.path("tenantId").asText());
        assertEquals("console-user", created.path("userId").asText());
        assertEquals("ACTIVE", created.path("status").asText());
        assertFalse(created.path("createdAt").asText().isBlank());
        assertFalse(created.path("lastActiveAt").asText().isBlank());
        assertFalse(created.path("updatedAt").asText().isBlank());

        JsonNode history = created.path("history");
        assertTrue(history.isArray());
        JsonNode createEntry = findByFields(history, "kind", "SESSION", "trigger", "CONSOLE_CREATE");
        assertNotNull(createEntry, "创建会话应记录 NOT_EXISTS → ACTIVE 流转");
        assertEquals(sessionId, createEntry.path("sessionId").asText());
        assertEquals("NOT_EXISTS", createEntry.path("from").asText());
        assertEquals("ACTIVE", createEntry.path("to").asText());
        assertFalse(createEntry.path("at").asText().isBlank());
        assertTrue(created.path("queue").isArray() && created.path("queue").isEmpty());
        assertTrue(created.path("executions").isArray() && created.path("executions").isEmpty());
        assertTrue(created.path("commands").isArray() && created.path("commands").isEmpty());
        assertTrue(created.path("recoveryEvents").isArray() && created.path("recoveryEvents").isEmpty());
        assertTrue(created.path("leaseOwner").isMissingNode(), "新建会话不应持有租约");

        MvcResult detailResult = getCall(SESSIONS_BASE + "/" + sessionId, tenant);
        assertEquals(200, detailResult.getResponse().getStatus());
        JsonNode detail = json(detailResult);
        assertEquals(sessionId, detail.path("sessionId").asText());
        assertEquals("ACTIVE", detail.path("status").asText());
        assertNotNull(findByFields(detail.path("history"), "kind", "SESSION", "trigger", "CONSOLE_CREATE"));

        MvcResult listResult = getCall(SESSIONS_BASE, tenant);
        assertEquals(200, listResult.getResponse().getStatus());
        JsonNode list = json(listResult);
        JsonNode item = findByField(list.path("items"), "sessionId", sessionId);
        assertNotNull(item, "租户会话列表应包含新创建会话");
        assertEquals("ACTIVE", item.path("status").asText());
        assertEquals(0, item.path("queuedCommandCount").asInt());
        assertEquals(0, item.path("executionCount").asInt());
        assertTrue(list.path("total").asInt() >= 1);

        MvcResult otherListResult = getCall(SESSIONS_BASE, otherTenant);
        assertEquals(200, otherListResult.getResponse().getStatus());
        assertNull(findByField(json(otherListResult).path("items"), "sessionId", sessionId),
                "其他租户列表不应包含该会话");

        MvcResult crossTenant = getCall(SESSIONS_BASE + "/" + sessionId, otherTenant);
        assertEquals(404, crossTenant.getResponse().getStatus());
        assertError(crossTenant, 40400, "NOT_FOUND");

        MvcResult unknown = getCall(SESSIONS_BASE + "/missing-" + uniqueSuffix(), tenant);
        assertEquals(404, unknown.getResponse().getStatus());
        assertError(unknown, 40400, "NOT_FOUND");

        String explicitId = "sess-explicit-" + uniqueSuffix();
        MvcResult explicitResult = postJson(SESSIONS_BASE, tenant, null,
                Map.of("sessionId", explicitId, "userId", "custom-user"));
        assertEquals(200, explicitResult.getResponse().getStatus());
        JsonNode explicit = json(explicitResult);
        assertEquals(explicitId, explicit.path("sessionId").asText());
        assertEquals("custom-user", explicit.path("userId").asText());
        assertEquals("ACTIVE", explicit.path("status").asText());

        MvcResult missingTenant = mockMvc.perform(MockMvcRequestBuilders.post(SESSIONS_BASE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andReturn();
        assertEquals(400, missingTenant.getResponse().getStatus());
        assertError(missingTenant, 40001, "VALIDATION_ERROR");
    }

    // ------------------------------------------------------------------ 6.1 命令提交与完成状态

    @Test
    void submittedCommandCompletesAndDetailMergesJournalState() throws Exception {
        String tenant = uniqueTenant("sess-command");
        agentCatalog.enableForTenant(tenant, AgentCatalog.REPORT_GEN);

        MvcResult createResult = postJson(SESSIONS_BASE, tenant, null, Map.of("agentId", AgentCatalog.REPORT_GEN));
        assertEquals(200, createResult.getResponse().getStatus());
        String sessionId = json(createResult).path("sessionId").asText();

        String traceId = "trace-sess-" + uniqueSuffix();
        String input = "生成季度经营报告";
        MvcResult submitResult = postJson(SESSIONS_BASE + "/" + sessionId + "/commands", tenant, traceId,
                Map.of("input", input));
        assertEquals(200, submitResult.getResponse().getStatus());
        JsonNode submitted = json(submitResult);
        String commandId = submitted.path("commandId").asText();
        assertFalse(commandId.isBlank(), "提交命令应返回 commandId");
        assertEquals(commandId, submitted.path("executionId").asText(), "执行标识与命令标识一致");
        assertEquals(sessionId, submitted.path("sessionId").asText());
        assertFalse(submitted.path("status").asText().isBlank());
        assertEquals(traceId, submitted.path("traceId").asText());

        assertTrue(scheduler.awaitIdle(sessionId, Duration.ofSeconds(20)), "会话命令应在超时前执行完成");

        MvcResult detailResult = getCall(SESSIONS_BASE + "/" + sessionId, tenant);
        assertEquals(200, detailResult.getResponse().getStatus());
        JsonNode detail = json(detailResult);
        assertEquals("ACTIVE", detail.path("status").asText());
        assertTrue(detail.path("queue").isArray() && detail.path("queue").isEmpty(), "命令完成后队列应为空");

        JsonNode commands = detail.path("commands");
        assertEquals(1, commands.size(), "详情应返回该命令的日志记录");
        JsonNode record = commands.get(0);
        assertEquals(commandId, record.path("commandId").asText());
        assertEquals(commandId, record.path("executionId").asText());
        assertEquals(input, record.path("input").asText());
        assertEquals(AgentCatalog.REPORT_GEN, record.path("agentId").asText());
        String commandStatus = record.path("status").asText();
        assertTrue("COMPLETED".equals(commandStatus) || "FAILED".equals(commandStatus),
                "命令应进入终态: " + commandStatus);
        assertFalse(record.path("submittedAt").asText().isBlank());
        assertFalse(record.path("finishedAt").asText().isBlank());
        assertTrue(record.path("attempts").asInt() >= 1);
        if ("COMPLETED".equals(commandStatus)) {
            assertFalse(record.path("conclusion").asText().isBlank(), "成功命令应保留结论");
        } else {
            assertFalse(record.path("errorCode").asText().isBlank(), "失败命令应保留错误码");
        }

        JsonNode execution = findByField(detail.path("executions"), "executionId", commandId);
        assertNotNull(execution, "详情应包含关联执行");
        assertEquals("IDLE", execution.path("status").asText());
        assertEquals(AgentCatalog.REPORT_GEN, execution.path("agentId").asText());
        assertEquals(input, execution.path("input").asText());
        assertTrue(execution.path("attempts").asInt() >= 1);
        assertFalse(execution.path("startedAt").asText().isBlank());
        assertFalse(execution.path("finishedAt").asText().isBlank());
        assertFalse(execution.path("lastHeartbeatAt").asText().isBlank());

        JsonNode history = detail.path("history");
        assertNotNull(findByFields(history, "kind", "SESSION", "trigger", "CONSOLE_CREATE"));
        assertNotNull(findByFields(history, "kind", "COMMAND", "commandId", commandId, "to", "SUBMITTED"));
        assertNotNull(findByFields(history, "kind", "COMMAND", "commandId", commandId, "to", commandStatus),
                "流转历史应包含命令完成状态");
        assertNotNull(findByFields(history, "kind", "EXECUTION", "executionId", commandId),
                "流转历史应包含执行状态记录");

        JsonNode listItem = findByField(json(getCall(SESSIONS_BASE, tenant)).path("items"),
                "sessionId", sessionId);
        assertNotNull(listItem);
        assertEquals("ACTIVE", listItem.path("status").asText());
        assertEquals(0, listItem.path("queuedCommandCount").asInt());
        assertTrue(listItem.path("executionCount").asInt() >= 1);

        MvcResult invalid = postJson(SESSIONS_BASE + "/" + sessionId + "/commands", tenant, null,
                Map.of("commandId", "cmd-empty-" + uniqueSuffix()));
        assertEquals(400, invalid.getResponse().getStatus());
        assertError(invalid, 40001, "VALIDATION_ERROR");

        // 对不存在的会话提交命令：领域激活会话并记录 CONSOLE_COMMAND 流转
        String autoSessionId = "sess-auto-" + uniqueSuffix();
        MvcResult autoSubmit = postJson(SESSIONS_BASE + "/" + autoSessionId + "/commands", tenant, null,
                Map.of("input", "自动创建会话的命令"));
        assertEquals(200, autoSubmit.getResponse().getStatus());
        assertTrue(scheduler.awaitIdle(autoSessionId, Duration.ofSeconds(20)), "自动创建会话的命令应完成");
        JsonNode autoDetail = json(getCall(SESSIONS_BASE + "/" + autoSessionId, tenant));
        assertEquals("ACTIVE", autoDetail.path("status").asText());
        assertNotNull(findByFields(autoDetail.path("history"), "kind", "SESSION", "trigger", "CONSOLE_COMMAND"));
    }

    // ------------------------------------------------------------------ 6.1 队列与租约视图

    @Test
    void detailExposesLiveQueueAndLeaseOwner() throws Exception {
        String tenant = uniqueTenant("sess-queue");
        MvcResult createResult = postJson(SESSIONS_BASE, tenant, null, Map.of());
        assertEquals(200, createResult.getResponse().getStatus());
        String sessionId = json(createResult).path("sessionId").asText();

        String commandId = "queued-" + uniqueSuffix();
        String owner = "console-lease-" + uniqueSuffix();
        SessionCommand command = new SessionCommand(commandId, sessionId, tenant, "console-user",
                AgentCatalog.REPORT_GEN, "排队中的演示命令", "trace-queue-" + uniqueSuffix(), Instant.now(), 1);
        sessionCommandQueue.enqueue(command);
        assertTrue(sessionCommandQueue.acquireLease(sessionId, owner), "应能获取会话租约");
        try {
            MvcResult detailResult = getCall(SESSIONS_BASE + "/" + sessionId, tenant);
            assertEquals(200, detailResult.getResponse().getStatus());
            JsonNode detail = json(detailResult);
            JsonNode queue = detail.path("queue");
            assertEquals(1, queue.size(), "详情应返回实时队列条目");
            JsonNode entry = queue.get(0);
            assertTrue(entry.path("seq").asLong() >= 1);
            assertEquals(commandId, entry.path("commandId").asText());
            assertEquals(sessionId, entry.path("sessionId").asText());
            assertEquals(tenant, entry.path("tenantId").asText());
            assertEquals("排队中的演示命令", entry.path("input").asText());
            assertEquals(AgentCatalog.REPORT_GEN, entry.path("agentId").asText());
            assertFalse(entry.path("enqueuedAt").asText().isBlank());
            assertEquals(owner, detail.path("leaseOwner").asText(), "详情应返回当前租约持有者");

            JsonNode listItem = findByField(json(getCall(SESSIONS_BASE, tenant)).path("items"),
                    "sessionId", sessionId);
            assertNotNull(listItem);
            assertEquals(1, listItem.path("queuedCommandCount").asInt());
        } finally {
            sessionCommandQueue.releaseLease(sessionId, owner);
            sessionCommandQueue.clear(sessionId);
        }

        JsonNode afterDetail = json(getCall(SESSIONS_BASE + "/" + sessionId, tenant));
        assertTrue(afterDetail.path("queue").isArray() && afterDetail.path("queue").isEmpty());
        assertTrue(afterDetail.path("leaseOwner").isMissingNode(), "租约释放后不应返回持有者");
    }

    // ------------------------------------------------------------------ 6.2 心跳、恢复与强制结束

    @Test
    void heartbeatLossSimulationAndRecoveryProduceEvents() throws Exception {
        String tenant = uniqueTenant("sess-hb");
        String otherTenant = uniqueTenant("sess-hb-other");
        MvcResult createResult = postJson(SESSIONS_BASE, tenant, null, Map.of());
        assertEquals(200, createResult.getResponse().getStatus());
        String sessionId = json(createResult).path("sessionId").asText();

        // 会话内无 RUNNING 执行时模拟心跳丢失：合成 RUNNING 执行并回拨心跳
        MvcResult lossResult = postJson(SESSIONS_BASE + "/" + sessionId + "/simulate-heartbeat-loss",
                tenant, "trace-hb-loss", null);
        assertEquals(200, lossResult.getResponse().getStatus());
        JsonNode loss = json(lossResult);
        String lossExecutionId = loss.path("executionId").asText();
        assertFalse(lossExecutionId.isBlank(), "模拟心跳丢失应返回执行标识");
        assertEquals(sessionId, loss.path("sessionId").asText());
        assertEquals("RUNNING", loss.path("previousStatus").asText());
        assertEquals("IDLE", loss.path("currentStatus").asText());
        assertTrue(loss.path("synthesized").asBoolean(), "无 RUNNING 执行时应合成演示执行");
        JsonNode recoveryEvent = loss.path("recoveryEvent");
        assertEquals(RecoveryEvent.TYPE_HEARTBEAT_LOST_FORCE_END, recoveryEvent.path("type").asText());
        assertEquals(sessionId, recoveryEvent.path("sessionId").asText());
        assertEquals(lossExecutionId, recoveryEvent.path("executionId").asText());
        assertEquals("RUNNING", recoveryEvent.path("previousStatus").asText());
        assertEquals("IDLE", recoveryEvent.path("currentStatus").asText());
        assertFalse(recoveryEvent.path("reason").asText().isBlank());
        assertFalse(recoveryEvent.path("timestamp").asText().isBlank());
        assertTrue(recoveryEvent.path("requeuedCommandIds").isArray());
        JsonNode lossExecution = loss.path("execution");
        assertEquals(lossExecutionId, lossExecution.path("executionId").asText());
        assertEquals("IDLE", lossExecution.path("status").asText());
        assertFalse(lossExecution.path("finishedAt").asText().isBlank());

        JsonNode detailAfterLoss = json(getCall(SESSIONS_BASE + "/" + sessionId, tenant));
        assertEquals("ACTIVE", detailAfterLoss.path("status").asText());
        JsonNode lossExecSnapshot = findByField(detailAfterLoss.path("executions"), "executionId", lossExecutionId);
        assertNotNull(lossExecSnapshot, "详情应包含心跳丢失执行");
        assertEquals("IDLE", lossExecSnapshot.path("status").asText());
        assertNotNull(findByFields(detailAfterLoss.path("history"),
                "kind", "EXECUTION", "executionId", lossExecutionId, "to", "RUNNING"));
        assertNotNull(findByFields(detailAfterLoss.path("history"),
                "kind", "EXECUTION", "executionId", lossExecutionId, "to", "IDLE"));
        JsonNode detailEvent = findByField(detailAfterLoss.path("recoveryEvents"), "executionId", lossExecutionId);
        assertNotNull(detailEvent, "详情应包含心跳丢失恢复事件");
        assertEquals(RecoveryEvent.TYPE_HEARTBEAT_LOST_FORCE_END, detailEvent.path("type").asText());
        assertEquals("RUNNING", detailEvent.path("previousStatus").asText());
        assertEquals("IDLE", detailEvent.path("currentStatus").asText());

        // 会话内无 RUNNING 执行时上报心跳：领域非法迁移 409
        MvcResult noRunning = postJson(SESSIONS_BASE + "/" + sessionId + "/heartbeat", tenant, null, Map.of());
        assertEquals(409, noRunning.getResponse().getStatus());
        assertError(noRunning, 40904, "INVALID_STATE_TRANSITION");

        // 合成 RUNNING 执行后上报心跳：刷新心跳时间
        String runningId = synthesizeRunningExecution(sessionId, tenant, "运行中的演示命令");
        Instant beforeHeartbeat = sessionRegistry.findExecution(runningId).orElseThrow().lastHeartbeatAt();
        MvcResult heartbeatResult = postJson(SESSIONS_BASE + "/" + sessionId + "/heartbeat", tenant, null,
                Map.of("executionId", runningId));
        assertEquals(200, heartbeatResult.getResponse().getStatus());
        JsonNode heartbeat = json(heartbeatResult);
        assertEquals(runningId, heartbeat.path("executionId").asText());
        assertEquals("RUNNING", heartbeat.path("status").asText());
        assertFalse(heartbeat.path("lastHeartbeatAt").asText().isBlank());
        Instant afterHeartbeat = Instant.parse(heartbeat.path("lastHeartbeatAt").asText());
        assertFalse(afterHeartbeat.isBefore(beforeHeartbeat), "心跳时间应不早于原心跳时间");

        // 强制结束 RUNNING 执行：RUNNING → IDLE 并记录流转
        MvcResult forceResult = postJson(SESSIONS_BASE + "/" + sessionId + "/force-end", tenant, null,
                Map.of("executionId", runningId, "reason", "控制台强制结束运行中执行"));
        assertEquals(200, forceResult.getResponse().getStatus());
        JsonNode forced = json(forceResult);
        assertEquals(sessionId, forced.path("sessionId").asText());
        assertEquals("ACTIVE", forced.path("sessionStatus").asText());
        assertEquals("控制台强制结束运行中执行", forced.path("reason").asText());
        assertEquals(runningId, forced.path("execution").path("executionId").asText());
        assertEquals("IDLE", forced.path("execution").path("status").asText());
        JsonNode detailAfterForce = json(getCall(SESSIONS_BASE + "/" + sessionId, tenant));
        assertNotNull(findByFields(detailAfterForce.path("history"), "kind", "EXECUTION",
                "executionId", runningId, "to", "IDLE", "reason", "控制台强制结束运行中执行"));

        // 对 IDLE 执行强制结束：领域非法迁移 409
        MvcResult forceIdle = postJson(SESSIONS_BASE + "/" + sessionId + "/force-end", tenant, null,
                Map.of("executionId", runningId, "reason", "重复结束"));
        assertEquals(409, forceIdle.getResponse().getStatus());
        assertError(forceIdle, 40904, "INVALID_STATE_TRANSITION");

        // 人工回拨心跳后调用恢复：返回恢复事件并把执行 RUNNING → IDLE
        String staleId = synthesizeRunningExecution(sessionId, tenant, "待恢复的演示命令");
        ExecutionState stale = sessionRegistry.findExecution(staleId).orElseThrow();
        sessionStateStore.saveExecution(stale.withHeartbeat(Instant.now().minus(Duration.ofHours(1))));
        MvcResult recoverResult = postJson(SESSIONS_BASE + "/" + sessionId + "/recover", tenant, null, null);
        assertEquals(200, recoverResult.getResponse().getStatus());
        JsonNode recovered = json(recoverResult);
        assertEquals(sessionId, recovered.path("sessionId").asText());
        assertEquals("ACTIVE", recovered.path("sessionStatus").asText());
        assertTrue(recovered.path("eventCount").asInt() >= 1, "恢复接口应返回恢复事件");
        JsonNode recoveredEvent = findByField(recovered.path("events"), "executionId", staleId);
        assertNotNull(recoveredEvent, "恢复事件应包含心跳丢失执行");
        assertEquals(RecoveryEvent.TYPE_HEARTBEAT_LOST_FORCE_END, recoveredEvent.path("type").asText());
        assertEquals("RUNNING", recoveredEvent.path("previousStatus").asText());
        assertEquals("IDLE", recoveredEvent.path("currentStatus").asText());
        assertEquals(ExecutionStatus.IDLE, sessionRegistry.findExecution(staleId).orElseThrow().status());
        JsonNode detailAfterRecover = json(getCall(SESSIONS_BASE + "/" + sessionId, tenant));
        assertNotNull(findByField(detailAfterRecover.path("recoveryEvents"), "executionId", staleId));

        // 跨租户调用心跳、模拟心跳丢失、恢复与强制结束统一 404
        for (String suffix : new String[]{"heartbeat", "simulate-heartbeat-loss", "recover", "force-end"}) {
            MvcResult cross = postJson(SESSIONS_BASE + "/" + sessionId + "/" + suffix, otherTenant, null, Map.of());
            assertEquals(404, cross.getResponse().getStatus(), "跨租户调用 " + suffix + " 应返回 404");
            assertError(cross, 40400, "NOT_FOUND");
        }

        // 显式指定不存在的执行标识：404
        MvcResult unknownExecution = postJson(SESSIONS_BASE + "/" + sessionId + "/force-end", tenant, null,
                Map.of("executionId", "missing-exec-" + uniqueSuffix()));
        assertEquals(404, unknownExecution.getResponse().getStatus());
        assertError(unknownExecution, 40400, "NOT_FOUND");

        // 会话终态迁移（强制结束会话）与终态会话不再接受心跳丢失模拟
        MvcResult closeResult = postJson(SESSIONS_BASE + "/" + sessionId + "/force-end", tenant, null,
                Map.of("targetSessionStatus", "CLOSED", "reason", "控制台关闭会话"));
        assertEquals(200, closeResult.getResponse().getStatus());
        JsonNode closed = json(closeResult);
        assertEquals("CLOSED", closed.path("sessionStatus").asText());
        assertEquals("控制台关闭会话", closed.path("reason").asText());
        assertTrue(closed.path("execution").isMissingNode(), "会话终态迁移不应返回执行快照");
        MvcResult closedLoss = postJson(SESSIONS_BASE + "/" + sessionId + "/simulate-heartbeat-loss",
                tenant, null, null);
        assertEquals(409, closedLoss.getResponse().getStatus());
        assertError(closedLoss, 40902, "SESSION_FINISHED");
    }

    // ------------------------------------------------------------------ 辅助方法

    private String synthesizeRunningExecution(String sessionId, String tenant, String input) {
        String executionId = "cmd-run-" + uniqueSuffix();
        SessionCommand command = new SessionCommand(executionId, sessionId, tenant, "console-user",
                AgentCatalog.REPORT_GEN, input, "trace-run-" + uniqueSuffix(), Instant.now(), 1);
        sessionRegistry.activate(command);
        sessionRegistry.prepareExecution(command);
        sessionRegistry.transitionExecution(executionId, ExecutionStatus.RUNNING);
        return executionId;
    }

    private MvcResult getCall(String path, String tenantId) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.get(path)
                        .header(TraceFilter.HEADER_TENANT_ID, tenantId)
                        .header(TraceFilter.HEADER_USER_ID, "console-user"))
                .andReturn();
    }

    private MvcResult postJson(String path, String tenantId, String traceId, Object body) throws Exception {
        MockHttpServletRequestBuilder builder = MockMvcRequestBuilders.post(path)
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

    private static JsonNode findByFields(JsonNode items, String... fieldValuePairs) {
        if (items == null || !items.isArray() || fieldValuePairs.length % 2 != 0) {
            return null;
        }
        for (JsonNode item : items) {
            boolean matched = true;
            for (int i = 0; i < fieldValuePairs.length; i += 2) {
                if (!fieldValuePairs[i + 1].equals(item.path(fieldValuePairs[i]).asText())) {
                    matched = false;
                    break;
                }
            }
            if (matched) {
                return item;
            }
        }
        return null;
    }

    private static String uniqueTenant(String prefix) {
        return prefix + "-" + uniqueSuffix();
    }

    private static String uniqueSuffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
