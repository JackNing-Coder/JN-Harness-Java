package com.jn.harness.governance.decay;

import com.jn.harness.common.context.ExecutionContext;
import com.jn.harness.common.event.DomainEvent;
import com.jn.harness.common.event.EventBus;
import com.jn.harness.governance.model.Subject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 权限委派衰减：派生深度递增、预算取 min(请求值, 父级剩余)，工具与权限集合只能取父级剩余权限的交集；
 * 超出父级权限的申请被收窄并记录越权告警。
 */
public class DecayService {

    private static final Logger log = LoggerFactory.getLogger(DecayService.class);
    public static final String EVENT_DELEGATION_VIOLATION = "governance.delegation.violation";

    private final EventBus eventBus;

    public DecayService() {
        this(null);
    }

    public DecayService(EventBus eventBus) {
        this.eventBus = eventBus;
    }

    public DelegationResult delegate(Subject parent, String childAgentId, long requestedBudget,
                                     Set<String> requestedTools, Set<String> requestedPermissions) {
        List<String> warnings = new ArrayList<>();

        ClampResult tools = clamp(requestedTools, parent.allowedTools());
        ClampResult permissions = clamp(requestedPermissions, parent.permissions());
        List<String> strippedTools = new ArrayList<>(tools.stripped());
        List<String> strippedPermissions = new ArrayList<>(permissions.stripped());

        long parentBudget = parent.budget();
        long childBudget = Math.min(Math.max(requestedBudget, 0), parentBudget);
        boolean budgetClamped = requestedBudget > parentBudget;
        if (budgetClamped) {
            warnings.add("委派预算 " + requestedBudget + " 超过父级剩余预算 " + parentBudget + "，已收窄为 " + childBudget);
        }
        if (!strippedTools.isEmpty()) {
            warnings.add("越权委派工具权限被收窄，剥离工具: " + strippedTools);
        }
        if (!strippedPermissions.isEmpty()) {
            warnings.add("越权委派权限被收窄，剥离权限: " + strippedPermissions);
        }
        if (!warnings.isEmpty()) {
            String message = "委派越权告警(parent=" + parent.agentId() + ", child=" + childAgentId + "): "
                    + String.join("; ", warnings);
            log.warn(message);
            if (eventBus != null) {
                eventBus.publish(DomainEvent.of(EVENT_DELEGATION_VIOLATION, parent.tenantId(), null,
                        Map.of("parentAgentId", String.valueOf(parent.agentId()),
                                "childAgentId", String.valueOf(childAgentId),
                                "parentChainId", parent.chainId(),
                                "strippedTools", strippedTools,
                                "strippedPermissions", strippedPermissions,
                                "warnings", warnings)));
            }
        }

        Subject child = new Subject(parent.userId(), childAgentId, parent.tenantId(), parent.role(),
                parent.chainId(), parent.depth() + 1, permissions.kept(), tools.kept(), childBudget);
        return new DelegationResult(child, strippedTools, strippedPermissions, budgetClamped, warnings);
    }

    /** 基于执行上下文派生子执行上下文：深度 +1、预算与工具白名单按衰减规则收窄。 */
    public ExecutionContext delegate(ExecutionContext parent, String childAgentId, long requestedBudget,
                                     Set<String> requestedTools) {
        ClampResult tools = clamp(requestedTools, parent.allowedTools());
        int childBudget = (int) Math.min(Math.max(requestedBudget, 0), parent.budget());
        boolean clamped = requestedBudget > parent.budget();
        if (clamped || !tools.stripped().isEmpty()) {
            List<String> warnings = new ArrayList<>();
            if (clamped) {
                warnings.add("委派预算超过父级剩余预算，已收窄为 " + childBudget);
            }
            if (!tools.stripped().isEmpty()) {
                warnings.add("越权委派工具权限被收窄: " + tools.stripped());
            }
            String message = "委派越权告警(parent=" + parent.agentId() + ", child=" + childAgentId + "): "
                    + String.join("; ", warnings);
            log.warn(message);
            if (eventBus != null) {
                eventBus.publish(DomainEvent.of(EVENT_DELEGATION_VIOLATION, parent.tenantId(), parent.traceId(),
                        Map.of("parentAgentId", String.valueOf(parent.agentId()),
                                "childAgentId", String.valueOf(childAgentId),
                                "parentChainId", parent.chainId(),
                                "strippedTools", tools.stripped(),
                                "warnings", warnings)));
            }
        }
        return parent.derive()
                .agentId(childAgentId)
                .depth(parent.depth() + 1)
                .budget(childBudget)
                .allowedTools(tools.kept())
                .build();
    }

    private ClampResult clamp(Set<String> requested, Set<String> parentOwned) {
        if (requested == null || requested.isEmpty()) {
            return new ClampResult(parentOwned, List.of());
        }
        Set<String> kept = new LinkedHashSet<>();
        List<String> stripped = new ArrayList<>();
        boolean parentWildcard = parentOwned.contains("*");
        for (String item : requested) {
            if ("*".equals(item)) {
                if (parentWildcard) {
                    kept.add("*");
                } else {
                    kept.addAll(parentOwned);
                    stripped.add("*");
                }
            } else if (parentWildcard || parentOwned.contains(item)) {
                kept.add(item);
            } else {
                stripped.add(item);
            }
        }
        return new ClampResult(Set.copyOf(kept), List.copyOf(stripped));
    }

    private record ClampResult(Set<String> kept, List<String> stripped) {
    }
}
