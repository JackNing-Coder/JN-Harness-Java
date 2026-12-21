package com.jn.harness.app.console.dto;

import com.jn.harness.protocol.agui.AgUiEvent;

import java.util.List;
import java.util.Map;

/** AG-UI 运行摘要：事件数、最新序号、终态、待审批状态与最近事件信息。 */
public record ProtocolAgUiRunDto(
        String executionId,
        String agentId,
        String sessionId,
        String traceId,
        String tenantId,
        int eventCount,
        long lastSeq,
        boolean active,
        boolean terminal,
        boolean pendingApproval,
        String status,
        String lastEventType,
        long lastEventTimestampMillis) {

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_WAITING_APPROVAL = "WAITING_APPROVAL";
    public static final String STATUS_FINISHED = "FINISHED";

    /** 由 AG-UI 事件历史与待审批标记汇总运行摘要：有终态事件为 FINISHED，待审批为 WAITING_APPROVAL，否则 RUNNING。 */
    public static ProtocolAgUiRunDto from(String executionId, List<AgUiEvent> events, boolean pendingApproval) {
        List<AgUiEvent> safe = events == null ? List.of() : events;
        AgUiEvent last = safe.isEmpty() ? null : safe.get(safe.size() - 1);
        Map<String, Object> data = last == null || last.data() == null ? Map.of() : last.data();
        boolean terminal = safe.stream().anyMatch(AgUiEvent::terminal);
        String status = terminal ? STATUS_FINISHED
                : (pendingApproval ? STATUS_WAITING_APPROVAL : STATUS_RUNNING);
        long lastSeq = safe.stream().mapToLong(AgUiEvent::seq).max().orElse(0L);
        return new ProtocolAgUiRunDto(
                executionId,
                text(data.get("agentId")),
                text(data.get("sessionId")),
                text(data.get("traceId")),
                text(data.get("tenantId")),
                safe.size(),
                lastSeq,
                !terminal,
                terminal,
                pendingApproval,
                status,
                last == null ? null : last.type(),
                last == null ? 0L : last.timestampMillis());
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
