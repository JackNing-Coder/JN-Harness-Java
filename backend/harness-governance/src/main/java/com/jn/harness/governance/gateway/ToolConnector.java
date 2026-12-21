package com.jn.harness.governance.gateway;

import java.util.Map;

/** 下游工具连接器端口：只接受经执行网关核销凭据后的调用。 */
@FunctionalInterface
public interface ToolConnector {

    Object execute(String toolId, Map<String, Object> params, DownstreamContext context);
}
