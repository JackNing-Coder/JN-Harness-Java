package com.jn.harness.agent.middleware;

import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.AgentState;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.skill.model.SkillAccessContext;
import com.jn.harness.skill.model.SkillInjectionContext;
import com.jn.harness.skill.service.SkillInjectionService;
import com.jn.harness.skill.snapshot.ExecutionSkillStateRegistry;
import com.jn.harness.skill.snapshot.SkillSnapshotManager;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 执行前技能注入中间件：
 * onAgentStateReady 阶段为当前执行钉住技能快照，保证进行中执行与动态刷新隔离；
 * onSystemPrompt 阶段按 Agent 业务域、主体权限与显式指定技能经三级拦截筛选后，
 * 将可用技能描述追加到系统提示词；onAgent 阶段释放执行快照绑定。
 * 技能注入异常不影响 Agent 主流程。
 */
public class SkillInjectionMiddleware implements AgentMiddleware {

    /** 执行上下文属性键：以逗号分隔的显式指定技能标识集合。 */
    public static final String EXPLICIT_SKILLS_ATTRIBUTE = "explicitSkills";

    private final SkillInjectionService injectionService;
    private final ExecutionSkillStateRegistry executionStates;
    private final SkillSnapshotManager snapshotManager;

    public SkillInjectionMiddleware(SkillInjectionService injectionService,
                                    ExecutionSkillStateRegistry executionStates,
                                    SkillSnapshotManager snapshotManager) {
        if (injectionService == null || executionStates == null || snapshotManager == null) {
            throw new IllegalArgumentException("技能注入中间件缺少注入服务、执行状态注册表或快照管理器");
        }
        this.injectionService = injectionService;
        this.executionStates = executionStates;
        this.snapshotManager = snapshotManager;
    }

    public SkillInjectionService injectionService() {
        return injectionService;
    }

    public ExecutionSkillStateRegistry executionStates() {
        return executionStates;
    }

    @Override
    public void onAgentStateReady(AgentState state) {
        if (state == null || state.executionContext() == null) {
            return;
        }
        String executionId = state.executionContext().executionId();
        if (executionId == null || executionId.isBlank()) {
            return;
        }
        try {
            executionStates.bind(executionId, snapshotManager.current());
        } catch (RuntimeException ignored) {
            // 技能快照绑定异常不影响 Agent 主流程
        }
    }

    @Override
    public void onSystemPrompt(SystemPromptContext context) {
        if (context == null || context.state() == null) {
            return;
        }
        AgentState state = context.state();
        ExecutionContext executionContext = state.executionContext();
        if (executionContext == null || executionContext.tenantId() == null
                || executionContext.tenantId().isBlank()) {
            return;
        }
        try {
            SkillAccessContext accessContext = SkillAccessContext.builder()
                    .tenantId(executionContext.tenantId())
                    .agentId(executionContext.agentId())
                    .allowedDomains(state.definition() == null ? Set.of() : state.definition().skillDomains())
                    .permissions(executionContext.permissions())
                    .explicitSkillIds(parseExplicitSkills(
                            executionContext.attributes().get(EXPLICIT_SKILLS_ATTRIBUTE)))
                    .build();
            SkillInjectionContext injection = injectionService.compose(
                    accessContext, executionContext.executionId());
            if (!injection.isEmpty()) {
                context.append(injection.fragment());
            }
        } catch (RuntimeException ignored) {
            // 技能注入异常不影响 Agent 主流程
        }
    }

    @Override
    public void onAgent(AgentResult result) {
        if (result == null || result.executionId() == null || result.executionId().isBlank()) {
            return;
        }
        try {
            executionStates.release(result.executionId());
        } catch (RuntimeException ignored) {
            // 技能快照释放异常不影响执行结果返回
        }
    }

    private static Set<String> parseExplicitSkills(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> set = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                set.add(trimmed);
            }
        }
        return set.isEmpty() ? Set.of() : java.util.Collections.unmodifiableSet(set);
    }
}
