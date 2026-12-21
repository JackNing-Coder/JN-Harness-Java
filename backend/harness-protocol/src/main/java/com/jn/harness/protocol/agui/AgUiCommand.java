package com.jn.harness.protocol.agui;

/** AG-UI 上行命令：工作台发送的审核确认/拒绝/中断指令。 */
public record AgUiCommand(
        String commandId,
        AgUiCommandType type,
        String executionId,
        String approvalTaskId,
        String approver,
        String reason) {

    public AgUiCommand {
        commandId = blankToNull(commandId);
        executionId = blankToNull(executionId);
        approvalTaskId = blankToNull(approvalTaskId);
        approver = blankToNull(approver);
        reason = blankToNull(reason);
    }

    public static AgUiCommand of(AgUiCommandType type, String executionId) {
        return new AgUiCommand(null, type, executionId, null, null, null);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
