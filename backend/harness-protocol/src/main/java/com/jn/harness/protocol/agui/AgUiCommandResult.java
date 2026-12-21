package com.jn.harness.protocol.agui;

/** AG-UI 命令处理结果：是否被接受、命令标识、执行标识、审批任务与处理状态。 */
public record AgUiCommandResult(
        boolean accepted,
        String commandId,
        String type,
        String executionId,
        String approvalTaskId,
        String status,
        String message) {

    public static AgUiCommandResult accepted(String commandId, AgUiCommandType type, String executionId,
                                             String approvalTaskId, String status, String message) {
        return new AgUiCommandResult(true, commandId, type.name(), executionId, approvalTaskId, status, message);
    }

    public static AgUiCommandResult rejected(String commandId, AgUiCommandType type, String executionId,
                                             String approvalTaskId, String status, String message) {
        return new AgUiCommandResult(false, commandId, type.name(), executionId, approvalTaskId, status, message);
    }
}
