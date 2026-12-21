package com.jn.harness.protocol.sse;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.LinkedHashMap;
import java.util.Map;

/** 外部协议事件：由内部 AgentEvent 统一映射而来，携带执行标识、序号与外部事件类型。 */
public record ProtocolEvent(
        String eventId,
        long seq,
        String executionId,
        String sessionId,
        String tenantId,
        String agentId,
        String traceId,
        String type,
        String internalType,
        long timestampMillis,
        Map<String, Object> data) {

    public ProtocolEvent {
        type = type == null ? "" : type;
        internalType = internalType == null ? "" : internalType;
        eventId = eventId == null ? executionId + ":" + seq : eventId;
        Map<String, Object> copy = new LinkedHashMap<>();
        if (data != null) {
            data.forEach((key, value) -> {
                if (key != null && value != null) {
                    copy.put(key, value);
                }
            });
        }
        data = Map.copyOf(copy);
    }

    public boolean isTerminal() {
        return "run.finished".equals(type) || "run.error".equals(type);
    }

    /** 解析 Last-Event-ID：支持 "executionId:seq" 或纯数字序号，非法格式抛出协议错误。 */
    public static long parseSeq(String lastEventId, String expectedExecutionId) {
        if (lastEventId == null || lastEventId.isBlank()) {
            return 0L;
        }
        String trimmed = lastEventId.trim();
        String seqPart = trimmed;
        int separator = trimmed.lastIndexOf(':');
        if (separator >= 0) {
            String prefix = trimmed.substring(0, separator);
            seqPart = trimmed.substring(separator + 1);
            if (expectedExecutionId != null && !expectedExecutionId.isBlank()
                    && !expectedExecutionId.equals(prefix)) {
                throw new HarnessException(ErrorCode.PROTOCOL_ERROR,
                        "Last-Event-ID 与当前执行标识不匹配: " + lastEventId,
                        Map.of("lastEventId", lastEventId, "executionId", expectedExecutionId));
            }
        }
        try {
            long seq = Long.parseLong(seqPart);
            if (seq < 0) {
                throw new NumberFormatException("negative");
            }
            return seq;
        } catch (NumberFormatException ex) {
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR,
                    "Last-Event-ID 不是合法的事件序号: " + lastEventId,
                    Map.of("lastEventId", lastEventId));
        }
    }
}
