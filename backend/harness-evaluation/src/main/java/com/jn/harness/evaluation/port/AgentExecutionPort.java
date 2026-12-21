package com.jn.harness.evaluation.port;

import com.jn.harness.evaluation.model.AgentExecutionRequest;
import com.jn.harness.evaluation.model.AgentExecutionResult;

/** Agent 执行端口：评测执行器通过该端口端到端运行目标 Agent 并获取结论与工具调用轨迹。 */
public interface AgentExecutionPort {

    AgentExecutionResult execute(AgentExecutionRequest request);
}
