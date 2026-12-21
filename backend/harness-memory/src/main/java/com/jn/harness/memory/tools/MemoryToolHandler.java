package com.jn.harness.memory.tools;

import java.util.Map;

/** 记忆工具处理端口：接收工具参数与调用上下文，返回可序列化结果。 */
@FunctionalInterface
public interface MemoryToolHandler {

    Object execute(Map<String, Object> arguments, MemoryToolCall call);
}
