package com.jn.harness.protocol.agui;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Locale;
import java.util.Map;

/** AG-UI 上行命令类型：审核确认、审核拒绝与执行中断。 */
public enum AgUiCommandType {

    CONFIRM_APPROVAL,
    REJECT_APPROVAL,
    INTERRUPT;

    /** 解析命令类型，支持多种别名；缺失或非法值抛出协议错误。 */
    public static AgUiCommandType parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR, "AG-UI 命令缺少类型");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        return switch (normalized) {
            case "CONFIRM_APPROVAL", "CONFIRM", "APPROVE", "APPROVED", "APPROVAL_CONFIRM" -> CONFIRM_APPROVAL;
            case "REJECT_APPROVAL", "REJECT", "REJECTED", "APPROVAL_REJECT" -> REJECT_APPROVAL;
            case "INTERRUPT", "CANCEL", "ABORT", "STOP" -> INTERRUPT;
            default -> throw new HarnessException(ErrorCode.PROTOCOL_ERROR,
                    "不支持的 AG-UI 命令类型: " + raw, Map.of("commandType", raw));
        };
    }
}
