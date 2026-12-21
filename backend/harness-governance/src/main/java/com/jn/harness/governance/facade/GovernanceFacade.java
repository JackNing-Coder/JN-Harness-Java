package com.jn.harness.governance.facade;

import com.jn.harness.governance.approval.ApprovalService;
import com.jn.harness.governance.credential.CredentialService;
import com.jn.harness.governance.decision.DecideKernel;
import com.jn.harness.governance.model.DecideRequest;
import com.jn.harness.governance.model.DecideResult;
import com.jn.harness.governance.model.DecisionContext;
import com.jn.harness.governance.model.Phase;
import com.jn.harness.governance.model.Subject;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.model.ToolObject;
import com.jn.harness.governance.policy.PolicyManager;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.infra.port.AtomicStore;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 治理统一门面：编排面（可见性裁剪 / 委派校验）与执行网关（强执行判定）共享同一判定内核，
 * 保证同一输入与策略版本下各 phase 判定口径一致。
 */
public class GovernanceFacade {

    private final ToolRegistry registry;
    private final PolicyManager policies;
    private final CredentialService credentials;
    private final ApprovalService approvals;
    private final DecideKernel kernel;

    public GovernanceFacade(ToolRegistry registry, PolicyManager policies, CredentialService credentials,
                            ApprovalService approvals) {
        this.registry = registry;
        this.policies = policies;
        this.credentials = credentials;
        this.approvals = approvals;
        this.kernel = new DecideKernel(registry, policies, credentials, approvals);
    }

    /** 以 local 原子存储创建默认治理栈（默认策略包 + 默认密钥）。 */
    public static GovernanceFacade createDefault(AtomicStore store) {
        return createDefault(store, Clock.systemUTC());
    }

    public static GovernanceFacade createDefault(AtomicStore store, Clock clock) {
        AtomicStore effectiveStore = store == null ? new LocalAtomicStore() : store;
        Clock effectiveClock = clock == null ? Clock.systemUTC() : clock;
        return new GovernanceFacade(new ToolRegistry(), new PolicyManager(),
                new CredentialService(effectiveStore, CredentialService.DEFAULT_SECRET, effectiveClock),
                new ApprovalService(effectiveClock));
    }

    public DecideResult decide(DecideRequest request, Phase phase) {
        return kernel.decide(request, phase);
    }

    public DecideResult decideVisibility(DecideRequest request) {
        return kernel.decide(request, Phase.VISIBILITY);
    }

    public DecideResult decideDelegation(DecideRequest request) {
        return kernel.decide(request, Phase.DELEGATION);
    }

    public DecideResult enforce(DecideRequest request) {
        return kernel.decide(request, Phase.ENFORCE);
    }

    /**
     * 可见性裁剪：对可执行注册表中的每个已启用工具做可见性判定，返回对当前主体可见的工具集合。
     * 探针参数补齐必填字段占位值、工单护栏带占位工单，避免执行期上下文遮蔽工具可见性；
     * 是否真正允许执行仍由强执行 phase 结合真实参数与上下文判定。
     */
    public List<ToolDefinition> visibleTools(Subject subject, String traceId, String executionId) {
        List<ToolDefinition> visible = new ArrayList<>();
        for (ToolDefinition definition : registry.executableTools()) {
            if (!definition.enabled()) {
                continue;
            }
            DecisionContext context = DecisionContext.standard();
            if (definition.guardrails().requiresTicket()) {
                context = context.withTicket("visibility-probe");
            }
            DecideRequest probe = new DecideRequest(subject,
                    ToolObject.of(definition.toolId(), probeParams(definition)), context, traceId, executionId);
            DecideResult result = kernel.decide(probe, Phase.VISIBILITY);
            if (result.visible()) {
                visible.add(definition);
            }
        }
        return visible;
    }

    public List<ToolDefinition> planOnlyTools() {
        return registry.planOnlyTools();
    }

    private static Map<String, Object> probeParams(ToolDefinition definition) {
        Map<String, Object> params = new LinkedHashMap<>();
        Object required = definition.inputSchema().get("required");
        if (required instanceof List<?> requiredList) {
            for (Object name : requiredList) {
                params.put(String.valueOf(name), "");
            }
        }
        return params;
    }

    public ToolRegistry registry() {
        return registry;
    }

    public PolicyManager policies() {
        return policies;
    }

    public CredentialService credentials() {
        return credentials;
    }

    public ApprovalService approvals() {
        return approvals;
    }

    public DecideKernel kernel() {
        return kernel;
    }
}
