package com.jn.harness.session.service;

import com.jn.harness.session.model.PreparedSessionHistory;
import com.jn.harness.session.model.SessionCommand;

/** 会话命令处理端口：执行单条命令并返回回复文本，由应用装配层对接 Agent 运行时。 */
@FunctionalInterface
public interface SessionCommandHandler {

    String execute(SessionCommand command, PreparedSessionHistory history);
}
