package com.jn.harness.governance.decision;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.governance.approval.ApprovalService;
import com.jn.harness.governance.approval.ApprovalStatus;
import com.jn.harness.governance.approval.ApprovalTask;
import com.jn.harness.governance.credential.CredentialService;
import com.jn.harness.governance.credential.IssuedCredential;
import com.jn.harness.governance.model.DecideRequest;
import com.jn.harness.governance.model.DecideResult;
import com.jn.harness.governance.model.DecisionContext;
import com.jn.harness.governance.model.Effect;
import com.jn.harness.governance.model.Phase;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.RuleEffect;
import com.jn.harness.governance.model.Subject;
import com.jn.harness.governance.model.ToolAction;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.model.ToolObject;
import com.jn.harness.governance.model.AccessRule;
import com.jn.harness.governance.policy.PolicyDocument;
import com.jn.harness.governance.policy.PolicyManager;
import com.jn.harness.governance.registry.RegisteredTool;
import com.jn.harness.governance.registry.ToolRegistry;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 无状态判定内核：按查询开销由低到高执行八环短路流水线，统一服务 VISIBILITY / DELEGATION / ENFORCE
 * 三种 phase。内核不在进程内保存会话级授权状态；策略来自签名策略包，动作只由工具风险等级推导。
 */
public class DecideKernel {

    public static final String RING_1_BLACKLIST = "1:blacklist";
    public static final String RING_2_REGISTRATION = "2:registration";
    public static final String RING_3_ROLE_RISK = "3:role-risk";
    public static final String RING_4_TENANT = "4:tenant-ownership";
    public static final String RING_5_PARAMS = "5:params-constraints";
    public static final String RING_6_QUOTA = "6:quota";
    public static final String RING_7_TAINT_SINK = "7:taint-sink";
    public static final String RING_8_APPROVAL = "8:approval";

    private final ToolRegistry registry;
    private final PolicyManager policyManager;
    private final CredentialService credentialService;
    private final ApprovalService approvalService;

    public DecideKernel(ToolRegistry registry, PolicyManager policyManager,
                        CredentialService credentialService, ApprovalService approvalService) {
        this.registry = registry;
        this.policyManager = policyManager;
        this.credentialService = credentialService;
        this.approvalService = approvalService;
    }

    public DecideResult decide(DecideRequest request, Phase phase) {
        if (request == null || request.subject() == null || request.object() == null
                || request.object().toolId() == null || request.object().toolId().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "判定请求缺少主体或工具标识");
        }
        Subject subject = request.subject();
        ToolObject object = request.object();
        DecisionContext ctx = request.context();
        String toolId = object.toolId();
        PolicyDocument policy = policyManager.current();
        List<String> ringTrace = new ArrayList<>();

        // 环 1：黑名单（最低开销）
        ringTrace.add(RING_1_BLACKLIST);
        if (policy.blacklist().contains(toolId)) {
            return deny(null, null, "工具在黑名单中，禁止调用", RING_1_BLACKLIST, "blacklist:" + toolId,
                    "blacklist:" + toolId, ringTrace, ErrorCode.FORBIDDEN);
        }

        // 环 2：注册与指纹校验；L3 仅计划输出，不进入可执行路径
        ringTrace.add(RING_2_REGISTRATION);
        if (registry.isPlanOnly(toolId)) {
            return deny(ToolAction.PLAN_ONLY, RiskLevel.L3, "L3 高危工具仅计划输出，禁止执行",
                    RING_2_REGISTRATION, "l3-plan-only", "l3-plan-only", ringTrace, ErrorCode.TOOL_L3_FORBIDDEN);
        }
        RegisteredTool registered = registry.lookupExecutable(toolId).orElse(null);
        if (registered == null) {
            return deny(null, null, "工具未注册，禁止调用", RING_2_REGISTRATION, "unregistered",
                    "unregistered", ringTrace, ErrorCode.TOOL_NOT_REGISTERED);
        }
        ToolDefinition tool = registered.definition();
        if (!tool.enabled()) {
            return deny(tool.riskLevel().derivedAction(), tool.riskLevel(), "工具已停用，禁止调用",
                    RING_2_REGISTRATION, "tool-disabled", "tool-disabled", ringTrace, ErrorCode.TOOL_DISABLED);
        }
        if (ctx.expectedToolFingerprint() != null
                && !registered.fingerprint().equals(ctx.expectedToolFingerprint())) {
            return deny(tool.riskLevel().derivedAction(), tool.riskLevel(), "注册指纹校验失败，工具定义可能被篡改",
                    RING_2_REGISTRATION, "fingerprint-mismatch", "fingerprint-mismatch", ringTrace,
                    ErrorCode.FORBIDDEN);
        }

        // 动作强制由风险等级推导，忽略模型在调用请求中声明的动作
        RiskLevel riskLevel = tool.riskLevel();
        ToolAction derivedAction = riskLevel.derivedAction();

        // 环 3：角色-风险匹配（先合并授权规则，再合并拒绝规则，拒绝优先）
        ringTrace.add(RING_3_ROLE_RISK);
        RuleMatch match = matchRules(policy.rules(), subject, riskLevel, toolId);
        if (match.denyRuleId() != null) {
            return deny(derivedAction, riskLevel, "命中拒绝规则（拒绝优先）: " + match.denyRuleId(),
                    RING_3_ROLE_RISK, match.denyRuleId(), match.denyRuleId(), ringTrace, ErrorCode.FORBIDDEN);
        }
        if (match.allowRuleId() == null) {
            return deny(derivedAction, riskLevel, "无匹配的授权规则（默认拒绝）",
                    RING_3_ROLE_RISK, "default-deny", "default-deny", ringTrace, ErrorCode.FORBIDDEN);
        }

        // 环 4：租户归属校验
        ringTrace.add(RING_4_TENANT);
        if (subject.tenantId() == null || subject.tenantId().isBlank()) {
            return deny(derivedAction, riskLevel, "缺少租户标识，租户归属校验失败",
                    RING_4_TENANT, "tenant-mismatch", "tenant-mismatch", ringTrace, ErrorCode.FORBIDDEN);
        }
        String urnTenant = tenantOf(object.resourceUrn());
        if (urnTenant != null && !urnTenant.equals(subject.tenantId())) {
            return deny(derivedAction, riskLevel, "资源不属于当前租户，租户归属校验失败",
                    RING_4_TENANT, "tenant-mismatch", "tenant-mismatch", ringTrace, ErrorCode.FORBIDDEN);
        }

        // 环 5：参数约束与上下文约束（必填参数、禁止参数、数值上限、禁止模式、冻结窗口、预算、工单）
        ringTrace.add(RING_5_PARAMS);
        DecideResult paramDeny = checkParamsAndContext(policy, tool, object.params(), subject, ctx, derivedAction,
                ringTrace);
        if (paramDeny != null) {
            return paramDeny;
        }

        // L0 只读工具在通过前几环后快速放行，跳过配额、污点-汇点与人工审批等昂贵检查；
        // 强执行 phase 下仍签发一次性执行凭据，保证经执行网关核销后调用下游
        if (riskLevel == RiskLevel.L0) {
            if (phase == Phase.ENFORCE && credentialService != null) {
                return allow(request, object, derivedAction, riskLevel, "L0 只读工具快速放行",
                        null, match.allowRuleId(), null, ringTrace, phase, 90L);
            }
            return new DecideResult(Effect.ALLOW, derivedAction, riskLevel, "L0 只读工具快速放行",
                    null, match.allowRuleId(), null, ringTrace, null, null, true, null);
        }

        // 环 6：配额熔断
        ringTrace.add(RING_6_QUOTA);
        if (ctx.quotaRemaining() <= 0) {
            return deny(derivedAction, riskLevel, "配额已耗尽，配额熔断触发",
                    RING_6_QUOTA, "quota-exhausted", "quota-exhausted", ringTrace, ErrorCode.QUOTA_EXCEEDED);
        }

        // 环 7：污点-汇点组合越权
        ringTrace.add(RING_7_TAINT_SINK);
        if (ctx.tainted() && tool.isSink()) {
            return deny(derivedAction, riskLevel, "污点数据流向敏感汇点，判定为组合越权",
                    RING_7_TAINT_SINK, "taint-sink", "taint-sink", ringTrace, ErrorCode.FORBIDDEN);
        }

        // 环 8：人工在环审批
        ringTrace.add(RING_8_APPROVAL);
        boolean needsApproval = riskLevel.requiresApproval() || tool.guardrails().approvalModeRequired();
        if (needsApproval) {
            String approvalTaskId = ctx.approvalTaskId();
            if (approvalTaskId != null && !approvalTaskId.isBlank()) {
                ApprovalTask task = approvalService.get(approvalTaskId);
                ApprovalStatus status = approvalService.effectiveStatus(task);
                if (status == ApprovalStatus.APPROVED) {
                    return allow(request, object, derivedAction, riskLevel, "审批已通过，允许执行",
                            RING_8_APPROVAL, approvalTaskId, approvalTaskId, ringTrace, phase, 90L);
                }
                if (status == ApprovalStatus.TIMED_OUT) {
                    return deny(derivedAction, riskLevel, "审批超时，调用终止",
                            RING_8_APPROVAL, "approval-timeout", "approval-timeout", ringTrace,
                            ErrorCode.APPROVAL_TIMEOUT);
                }
                if (status == ApprovalStatus.REJECTED || status == ApprovalStatus.CONSUMED) {
                    return deny(derivedAction, riskLevel, "审批被拒绝或已使用，调用终止",
                            RING_8_APPROVAL, "approval-rejected", "approval-rejected", ringTrace,
                            ErrorCode.APPROVAL_REJECTED);
                }
                if (status == null) {
                    return deny(derivedAction, riskLevel, "审批任务不存在",
                            RING_8_APPROVAL, "approval-invalid", "approval-invalid", ringTrace,
                            ErrorCode.APPROVAL_REJECTED);
                }
                return requireApproval(derivedAction, riskLevel, approvalTaskId, ringTrace);
            }
            if (phase == Phase.ENFORCE) {
                ApprovalTask task = approvalService.create(request.executionId(), subject.tenantId(),
                        subject.agentId(), toolId, object.params(), "L2 高风险工具需要人工审批");
                return requireApproval(derivedAction, riskLevel, task.taskId(), ringTrace);
            }
            return requireApproval(derivedAction, riskLevel, null, ringTrace);
        }

        return allow(request, object, derivedAction, riskLevel, "判定通过", null, match.allowRuleId(),
                null, ringTrace, phase, 90L);
    }

    private DecideResult checkParamsAndContext(PolicyDocument policy, ToolDefinition tool,
                                               Map<String, Object> params, Subject subject,
                                               DecisionContext ctx, ToolAction derivedAction,
                                               List<String> ringTrace) {
        RiskLevel riskLevel = tool.riskLevel();
        // 必填参数
        Object requiredObj = tool.inputSchema().get("required");
        if (requiredObj instanceof List<?> requiredList) {
            for (Object nameObj : requiredList) {
                String name = String.valueOf(nameObj);
                if (params.get(name) == null) {
                    return deny(derivedAction, riskLevel, "缺少必填参数: " + name,
                            RING_5_PARAMS, "param-required:" + name, "param-required:" + name, ringTrace,
                            ErrorCode.VALIDATION_ERROR);
                }
            }
        }
        // 禁止参数
        for (String forbidden : policy.forbiddenParams()) {
            if (isTruthy(params.get(forbidden))) {
                return deny(derivedAction, riskLevel, "参数被策略禁止: " + forbidden,
                        RING_5_PARAMS, "param-forbidden:" + forbidden, "param-forbidden:" + forbidden,
                        ringTrace, ErrorCode.VALIDATION_ERROR);
            }
        }
        // 数值上限
        for (Map.Entry<String, Long> limit : policy.maxNumericParams().entrySet()) {
            Object value = params.get(limit.getKey());
            Double numeric = numericValue(value);
            if (numeric != null && numeric > limit.getValue()) {
                return deny(derivedAction, riskLevel,
                        "参数越界: " + limit.getKey() + "=" + value + " 超过上限 " + limit.getValue(),
                        RING_5_PARAMS, "param-out-of-range:" + limit.getKey(),
                        "param-out-of-range:" + limit.getKey(), ringTrace, ErrorCode.VALIDATION_ERROR);
            }
        }
        // 禁止模式
        List<String> strings = new ArrayList<>();
        collectStrings(params, strings);
        for (String patternText : policy.forbiddenPatterns()) {
            Pattern pattern;
            try {
                pattern = Pattern.compile(patternText);
            } catch (PatternSyntaxException ex) {
                continue;
            }
            for (String value : strings) {
                if (pattern.matcher(value).find()) {
                    return deny(derivedAction, riskLevel, "参数命中禁止模式: " + patternText,
                            RING_5_PARAMS, "param-pattern", "param-pattern", ringTrace, ErrorCode.VALIDATION_ERROR);
                }
            }
        }
        // 上下文：变更冻结窗口
        if (ctx.changeWindowFrozen()) {
            return deny(derivedAction, riskLevel, "变更冻结窗口内禁止调用",
                    RING_5_PARAMS, "change-window-frozen", "change-window-frozen", ringTrace, ErrorCode.FORBIDDEN);
        }
        // 上下文：任务预算
        if (subject.budget() <= 0) {
            return deny(derivedAction, riskLevel, "任务预算已耗尽，判定拒绝",
                    RING_5_PARAMS, "budget-exhausted", "budget-exhausted", ringTrace, ErrorCode.BUDGET_EXHAUSTED);
        }
        // 上下文：工单
        if (tool.guardrails().requiresTicket() && (ctx.ticketId() == null || ctx.ticketId().isBlank())) {
            return deny(derivedAction, riskLevel, "工具需要工单，但上下文中未提供工单标识",
                    RING_5_PARAMS, "ticket-required", "ticket-required", ringTrace, ErrorCode.TOOL_REJECTED);
        }
        return null;
    }

    private DecideResult allow(DecideRequest request, ToolObject object, ToolAction derivedAction, RiskLevel riskLevel,
                              String reason, String hitRing, String hitRuleId, String approvalTaskId,
                              List<String> ringTrace, Phase phase, long ttlSeconds) {
        Subject subject = request.subject();
        IssuedCredential credential = null;
        if (phase == Phase.ENFORCE && credentialService != null) {
            String executionId = request.executionId() == null || request.executionId().isBlank()
                    ? "exec-" + subject.agentId() : request.executionId();
            credential = credentialService.issue(subject, object, request.traceId(), executionId,
                    Duration.ofSeconds(ttlSeconds));
        }
        return new DecideResult(Effect.ALLOW, derivedAction, riskLevel, reason, hitRing, hitRuleId, null,
                ringTrace, credential, approvalTaskId, true, null);
    }

    private DecideResult deny(ToolAction derivedAction, RiskLevel riskLevel, String reason, String hitRing,
                              String hitRuleId, String denyRuleId, List<String> ringTrace, ErrorCode errorCode) {
        return new DecideResult(Effect.DENY, derivedAction, riskLevel, reason, hitRing, hitRuleId, denyRuleId,
                ringTrace, null, null, false, errorCode);
    }

    private DecideResult requireApproval(ToolAction derivedAction, RiskLevel riskLevel, String approvalTaskId,
                                         List<String> ringTrace) {
        return new DecideResult(Effect.REQUIRE_APPROVAL, derivedAction, riskLevel, "L2 高风险工具需要人工审批",
                RING_8_APPROVAL, "approval-required", null, ringTrace, null, approvalTaskId, true,
                ErrorCode.APPROVAL_REQUIRED);
    }

    private RuleMatch matchRules(List<AccessRule> rules, Subject subject, RiskLevel riskLevel, String toolId) {
        String allowRuleId = null;
        String denyRuleId = null;
        // 先合并授权规则，再合并拒绝规则；拒绝规则优先级更高、覆盖授权结论
        for (AccessRule rule : rules) {
            if (rule.effect() == RuleEffect.ALLOW && rule.matches(subject, riskLevel, toolId)) {
                if (allowRuleId == null) {
                    allowRuleId = rule.id();
                }
            }
        }
        for (AccessRule rule : rules) {
            if (rule.effect() == RuleEffect.DENY && rule.matches(subject, riskLevel, toolId)) {
                denyRuleId = rule.id();
                break;
            }
        }
        return new RuleMatch(allowRuleId, denyRuleId);
    }

    private record RuleMatch(String allowRuleId, String denyRuleId) {
    }

    private static boolean isTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0;
        }
        String text = String.valueOf(value).trim();
        return !text.isEmpty() && !"false".equalsIgnoreCase(text) && !"0".equals(text) && !"no".equalsIgnoreCase(text);
    }

    private static Double numericValue(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static void collectStrings(Object value, List<String> out) {
        if (value == null) {
            return;
        }
        if (value instanceof String s) {
            out.add(s);
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(v -> collectStrings(v, out));
        } else if (value instanceof Iterable<?> iterable) {
            iterable.forEach(v -> collectStrings(v, out));
        } else if (value instanceof Number || value instanceof Boolean) {
            out.add(String.valueOf(value));
        }
    }

    /** 解析资源 URN 中的租户：urn:harness:tenant:<tenantId>:... 或 urn:tenant:<tenantId>:... */
    private static String tenantOf(String resourceUrn) {
        if (resourceUrn == null || resourceUrn.isBlank()) {
            return null;
        }
        String[] parts = resourceUrn.split(":");
        for (int i = 0; i < parts.length - 1; i++) {
            if ("tenant".equalsIgnoreCase(parts[i])) {
                return parts[i + 1];
            }
        }
        return null;
    }
}
