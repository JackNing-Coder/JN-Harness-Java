package com.jn.harness.skill.tools;

import java.util.Map;

/** 技能工具处理实现：入参为工具参数与技能工具调用上下文，返回可序列化结果。 */
@FunctionalInterface
public interface SkillToolHandler {

    Object execute(Map<String, Object> arguments, SkillToolCall call);
}
