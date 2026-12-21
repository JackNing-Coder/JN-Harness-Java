package com.jn.harness.agent.model;

/**
 * 模型调用端口：Agent Loop 只依赖该抽象与逻辑模型标识，
 * 由装配层接入 LLM 网关或测试桩，切换底层模型无需修改 Agent 代码。
 */
@FunctionalInterface
public interface AgentModel {

    ModelReply call(ModelRequest request);
}
