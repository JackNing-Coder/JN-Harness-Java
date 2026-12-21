package com.jn.harness.governance.gateway;

import java.util.LinkedHashMap;
import java.util.Map;

/** 下游连接器收到的执行上下文：同时透传原始 user_id 与 agent_id 双标识。 */
public record DownstreamContext(
        String userId,
        String agentId,
        String tenantId,
        String traceId,
        String chainId,
        int depth,
        String executionId) {

    public Map<String, Object> asMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("user_id", userId);
        map.put("agent_id", agentId);
        map.put("tenant_id", tenantId);
        map.put("trace_id", traceId);
        map.put("chain_id", chainId);
        map.put("depth", depth);
        map.put("execution_id", executionId);
        return map;
    }
}
