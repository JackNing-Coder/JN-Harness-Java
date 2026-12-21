package com.jn.harness.session.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Map;

/** 队列中的命令条目：携带队列序号用于稳定排序与按序删除。 */
public record QueuedCommand(long seq, SessionCommand command) {

    public QueuedCommand {
        if (seq <= 0) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "队列序号必须为正数",
                    Map.<String, Object>of("field", "seq"));
        }
        if (command == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "队列条目缺少命令",
                    Map.<String, Object>of("field", "command", "seq", seq));
        }
    }
}
