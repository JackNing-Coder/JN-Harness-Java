package com.jn.harness.protocol.agui;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;

import java.util.Map;

/** AG-UI 上行命令解析器：把工作台发送的消息解析为命令对象，非法消息统一抛出协议错误。 */
public class AgUiCommandParser {

    public AgUiCommand parseJson(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR, "AG-UI 命令消息不能为空");
        }
        Map<String, Object> raw;
        try {
            raw = JsonUtils.toMap(rawJson);
        } catch (RuntimeException ex) {
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR,
                    "AG-UI 命令消息不是合法 JSON: " + (ex.getMessage() == null
                            ? ex.getClass().getSimpleName() : ex.getMessage()));
        }
        if (raw == null) {
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR, "AG-UI 命令消息必须为 JSON 对象");
        }
        return parse(raw);
    }

    public AgUiCommand parse(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR, "AG-UI 命令消息不能为空");
        }
        Object typeObj = raw.containsKey("type") ? raw.get("type") : raw.get("action");
        AgUiCommandType type = AgUiCommandType.parse(typeObj == null ? null : String.valueOf(typeObj));
        return new AgUiCommand(
                text(raw.get("commandId")),
                type,
                text(raw.get("executionId")),
                text(raw.get("approvalTaskId")),
                text(raw.get("approver")),
                text(raw.get("reason")));
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? null : text.trim();
    }
}
