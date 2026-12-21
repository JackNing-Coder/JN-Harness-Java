package com.jn.harness.governance.policy;

import com.jn.harness.governance.model.AccessRule;
import com.jn.harness.governance.model.AccessRule.ActorRoleView;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.RuleEffect;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** 默认签名策略包内容：覆盖角色-风险匹配、链深约束、拒绝优先规则与参数约束。 */
public final class DefaultPolicies {

    private DefaultPolicies() {
    }

    public static PolicyDocument document() {
        return new PolicyDocument(
                1L,
                Set.of("shell_exec", "delete_prod_db"),
                List.of(
                        new AccessRule("allow-basic-read-write", RuleEffect.ALLOW,
                                Set.of(ActorRoleView.TENANT_USER, ActorRoleView.TENANT_ADMIN, ActorRoleView.PLATFORM_AUDITOR),
                                Set.of(RiskLevel.L0, RiskLevel.L1), Set.of("*"), 3, null),
                        new AccessRule("allow-auditor-read", RuleEffect.ALLOW,
                                Set.of(ActorRoleView.PLATFORM_AUDITOR),
                                Set.of(RiskLevel.L0), Set.of("*"), null, null),
                        new AccessRule("allow-admin-l2-root", RuleEffect.ALLOW,
                                Set.of(ActorRoleView.TENANT_ADMIN),
                                Set.of(RiskLevel.L2), Set.of("*"), 0, null),
                        new AccessRule("deny-user-l2", RuleEffect.DENY,
                                Set.of(ActorRoleView.TENANT_USER),
                                Set.of(RiskLevel.L2), Set.of("*"), null, null),
                        new AccessRule("deny-deep-high-risk", RuleEffect.DENY,
                                Set.of(),
                                Set.of(RiskLevel.L2, RiskLevel.L3), Set.of("*"), null, 1),
                        new AccessRule("deny-deploy-prod", RuleEffect.DENY,
                                Set.of(),
                                Set.of(RiskLevel.L2), Set.of("deploy_prod"), null, null)),
                Set.of("unsafe_command", "force_delete"),
                Map.of("limit", 1000L),
                List.of("\\.\\.", "(?i)drop\\s+table"));
    }
}
