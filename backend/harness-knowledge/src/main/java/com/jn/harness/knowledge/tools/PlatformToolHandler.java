package com.jn.harness.knowledge.tools;

import java.util.Map;

/** 平台工具处理端口：业务实现只接收解析后的参数与平台调用上下文，不感知治理细节。 */
@FunctionalInterface
public interface PlatformToolHandler {

    Object execute(Map<String, Object> arguments, PlatformToolCall call);
}
