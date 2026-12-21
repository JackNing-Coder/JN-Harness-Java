package com.jn.harness.agent.tools;

import com.jn.harness.governance.gateway.DownstreamContext;

import java.util.Map;

/**
 * Agent 可插拔工具处理端口：只接收经注册表与治理网关判定后的参数与下游上下文，
 * 业务实现不感知治理细节。
 */
@FunctionalInterface
public interface AgentTool {

    Object execute(Map<String, Object> arguments, DownstreamContext context);
}
