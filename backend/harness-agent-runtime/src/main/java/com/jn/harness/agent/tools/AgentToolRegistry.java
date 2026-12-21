package com.jn.harness.agent.tools;

import com.jn.harness.agent.model.ToolDescriptor;
import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.model.Subject;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.registry.RegisteredTool;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Agent 侧可插拔工具注册表：以自描述 {@link ToolDefinition} 注册工具与处理实现，
 * 同步登记到治理注册表并把执行网关作为调用通道；支持全局工具与租户作用域工具，
 * 可见性裁剪与租户隔离均在此收口，未授权或跨租户工具不会暴露给模型。
 */
public class AgentToolRegistry {

    private final GovernanceFacade facade;
    private final ExecutionGateway gateway;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    public AgentToolRegistry(GovernanceFacade facade, ExecutionGateway gateway) {
        if (facade == null || gateway == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "Agent 工具注册表缺少治理门面或执行网关");
        }
        this.facade = facade;
        this.gateway = gateway;
    }

    public GovernanceFacade facade() {
        return facade;
    }

    public ExecutionGateway gateway() {
        return gateway;
    }

    /** 注册全局可用工具（所有租户可见，仍受治理可见性裁剪约束）。 */
    public ToolDefinition register(ToolDefinition definition, AgentTool handler) {
        return doRegister(null, definition, handler);
    }

    /** 注册租户作用域工具：仅指定租户的 Agent 可发现与调用。 */
    public ToolDefinition registerForTenant(String tenantId, ToolDefinition definition, AgentTool handler) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "租户作用域工具缺少租户标识");
        }
        return doRegister(tenantId, definition, handler);
    }

    private ToolDefinition doRegister(String tenantId, ToolDefinition definition, AgentTool handler) {
        if (definition == null || definition.toolId() == null || definition.toolId().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "工具定义不能为空");
        }
        if (handler == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "工具处理实现不能为空: " + definition.toolId());
        }
        RegisteredTool registered = facade.registry().register(definition);
        entries.put(definition.toolId(), new Entry(definition, handler, tenantId));
        if (definition.riskLevel() != null && definition.riskLevel().executable()) {
            gateway.registerConnector(definition.toolId(),
                    (toolId, params, context) -> handler.execute(params, context));
        }
        return registered.definition();
    }

    public boolean disable(String toolId) {
        return toolId != null && facade.registry().disable(toolId);
    }

    public boolean enable(String toolId) {
        return toolId != null && facade.registry().enable(toolId);
    }

    /** 查询注册条目（包含处理实现与租户归属），不存在时返回空。 */
    public Optional<Entry> find(String toolId) {
        if (toolId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(entries.get(toolId));
    }

    /** 查询治理注册表中的当前可执行定义（包含最新启停状态），不存在或仅计划输出时返回空。 */
    public Optional<ToolDefinition> currentDefinition(String toolId) {
        if (toolId == null) {
            return Optional.empty();
        }
        return facade.registry().lookupExecutable(toolId).map(RegisteredTool::definition);
    }

    public boolean isPlanOnly(String toolId) {
        return toolId != null && facade.registry().isPlanOnly(toolId);
    }

    public boolean isRegistered(String toolId) {
        return toolId != null && facade.registry().isRegistered(toolId);
    }

    /**
     * 计算对当前执行上下文可见且落在 Agent 配置工具集合内的工具描述：
     * 先经治理门面做可见性裁剪（排除 L3、停用、无权限、需工单等），再叠加租户归属、
     * 执行 allowedTools 与 Agent 配置工具集合约束。
     */
    public List<ToolDescriptor> visibleDescriptors(ExecutionContext context, Set<String> configuredTools) {
        if (context == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "计算工具可见性缺少执行上下文");
        }
        Subject subject = subjectOf(context);
        List<ToolDefinition> governanceVisible =
                facade.visibleTools(subject, context.traceId(), context.executionId());
        List<ToolDescriptor> descriptors = new ArrayList<>();
        for (ToolDefinition definition : governanceVisible) {
            String toolId = definition.toolId();
            Entry entry = entries.get(toolId);
            if (entry == null || !isTenantOwned(entry, context.tenantId())) {
                continue;
            }
            if (!context.isToolAllowed(toolId)) {
                continue;
            }
            if (!configuredAllows(configuredTools, toolId)) {
                continue;
            }
            descriptors.add(ToolDescriptor.from(definition));
        }
        descriptors.sort((a, b) -> a.toolId().compareTo(b.toolId()));
        return descriptors;
    }

    /** 按门面探针查询当前执行下所有可见工具标识（不叠加 Agent 配置集合），用于诊断与测试。 */
    public List<String> visibleToolIds(ExecutionContext context, Set<String> configuredTools) {
        return visibleDescriptors(context, configuredTools).stream().map(ToolDescriptor::toolId).toList();
    }

    public static Subject subjectOf(ExecutionContext context) {
        return new Subject(context.userId(), context.agentId(), context.tenantId(), context.role(),
                context.chainId(), context.depth(), context.permissions(), context.allowedTools(),
                context.budget());
    }

    /** 租户归属检查：全局工具任意租户可用，租户作用域工具仅所属租户可用。 */
    public static boolean isTenantOwned(Entry entry, String tenantId) {
        return entry.tenantId() == null || entry.tenantId().isBlank() || entry.tenantId().equals(tenantId);
    }

    public static boolean configuredAllows(Set<String> configuredTools, String toolId) {
        if (configuredTools == null || configuredTools.isEmpty()) {
            return false;
        }
        return configuredTools.contains("*") || configuredTools.contains(toolId);
    }

    /** 工具注册条目：工具定义、处理实现与可选的租户归属（null 表示全局）。 */
    public record Entry(ToolDefinition definition, AgentTool handler, String tenantId) {
    }
}
