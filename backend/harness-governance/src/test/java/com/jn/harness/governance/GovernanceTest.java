package com.jn.harness.governance;

import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.DomainEvent;
import com.jn.harness.common.event.LocalEventBus;
import com.jn.harness.governance.approval.ApprovalService;
import com.jn.harness.governance.approval.ApprovalStatus;
import com.jn.harness.governance.approval.ApprovalTask;
import com.jn.harness.governance.credential.CredentialClaims;
import com.jn.harness.governance.credential.CredentialService;
import com.jn.harness.governance.credential.IssuedCredential;
import com.jn.harness.governance.decay.DecayService;
import com.jn.harness.governance.decay.DelegationResult;
import com.jn.harness.governance.decision.DecideKernel;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.governance.gateway.DownstreamContext;
import com.jn.harness.governance.gateway.ExecutionGateway;
import com.jn.harness.governance.gateway.ToolExecutionOutcome;
import com.jn.harness.governance.model.DecideRequest;
import com.jn.harness.governance.model.DecideResult;
import com.jn.harness.governance.model.DecisionContext;
import com.jn.harness.governance.model.Effect;
import com.jn.harness.governance.model.Guardrails;
import com.jn.harness.governance.model.Phase;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.Subject;
import com.jn.harness.governance.model.ToolAction;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.model.ToolObject;
import com.jn.harness.governance.policy.PolicyDocument;
import com.jn.harness.governance.policy.PolicyManager;
import com.jn.harness.governance.policy.SignedPolicyPackage;
import com.jn.harness.governance.registry.RegisteredTool;
import com.jn.harness.governance.registry.ToolRegistry;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.observability.metrics.MetricsSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 2 权限子系统与 Tool 治理测试：覆盖风险分级与护栏注册、四要素判定与动作推导、
 * 八环短路、phase 一致性、签名策略包、委派衰减、一次性凭据、人工审批与下游双标识。
 */
class GovernanceTest {

    private MutableClock clock;
    private GovernanceFacade facade;
    private ToolRegistry registry;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        facade = GovernanceFacade.createDefault(new LocalAtomicStore(), clock);
        registry = facade.registry();
        registry.register(tool("read_doc", RiskLevel.L0));
        registry.register(tool("write_doc", RiskLevel.L1));
        registry.register(tool("ticket_doc", RiskLevel.L1, true, List.of()));
        registry.register(tool("search_doc", RiskLevel.L1, false, List.of("query")));
        registry.register(tool("refund_order", RiskLevel.L2));
        registry.register(tool("deploy_prod", RiskLevel.L2));
        registry.register(tool("shell_exec", RiskLevel.L0));
        registry.register(tool("drop_cluster", RiskLevel.L3));
    }

    // ---------- 2.1 风险分级、九元护栏与 L3 拦截 ----------

    @Test
    void registrationRejectsMissingGuardrailsAndKeepsL3PlanOnly() {
        ToolDefinition incomplete = new ToolDefinition("bad_tool", "bad", "缺少护栏",
                Map.of(), RiskLevel.L1,
                Guardrails.of(Map.of(Guardrails.SIDE_EFFECT, "write")), "tenant", true);
        HarnessException ex = assertThrows(HarnessException.class, () -> registry.register(incomplete));
        assertEquals(ErrorCode.VALIDATION_ERROR, ex.errorCode());
        @SuppressWarnings("unchecked")
        List<String> missing = (List<String>) ex.detail("missingFields").orElseThrow();
        assertEquals(List.of("reversibility", "blast_radius", "data_class", "requires_ticket"), missing);
        assertFalse(registry.isRegistered("bad_tool"));

        ToolDefinition l2 = tool("approve_report", RiskLevel.L2);
        RegisteredTool registered = registry.register(l2);
        assertEquals(RegisteredTool.Availability.EXECUTABLE, registered.availability());
        assertNotNull(registered.fingerprint());
        assertEquals(64, registered.fingerprint().length());
        registry.lookupExecutable("approve_report").ifPresent(t -> {
            assertEquals(RiskLevel.L2, t.definition().riskLevel());
            assertEquals("full", t.definition().guardrails().get(Guardrails.AUDIT_LEVEL));
        });

        RegisteredTool l3 = registry.register(tool("wipe_cluster", RiskLevel.L3));
        assertEquals(RegisteredTool.Availability.PLAN_ONLY, l3.availability());
        assertNull(l3.fingerprint());
        assertTrue(registry.isPlanOnly("wipe_cluster"));
        assertTrue(registry.lookupExecutable("wipe_cluster").isEmpty());
        assertTrue(registry.lookupPlanOnly("wipe_cluster").isPresent());
        assertTrue(registry.executableTools().stream().noneMatch(d -> d.toolId().equals("wipe_cluster")));

        // L3 即使管理员执行也被拒绝，且不进入可执行路径
        DecideResult l3Result = facade.enforce(request(subject(ActorRole.TENANT_ADMIN, 0, 100),
                "drop_cluster", Map.of(), DecisionContext.standard(), "trace-l3", "exec-l3"));
        assertTrue(l3Result.denied());
        assertEquals(ErrorCode.TOOL_L3_FORBIDDEN, l3Result.errorCode());
        assertEquals(DecideKernel.RING_2_REGISTRATION, l3Result.hitRing());

        AtomicInteger invoked = new AtomicInteger();
        ExecutionGateway gateway = new ExecutionGateway(facade);
        gateway.registerConnector("drop_cluster", (toolId, params, ctx) -> {
            invoked.incrementAndGet();
            return "should-not-run";
        });
        HarnessException gatewayEx = assertThrows(HarnessException.class,
                () -> gateway.execute(request(subject(ActorRole.TENANT_ADMIN, 0, 100),
                        "drop_cluster", Map.of(), DecisionContext.standard(), "trace-l3", "exec-l3")));
        assertEquals(ErrorCode.TOOL_L3_FORBIDDEN, gatewayEx.errorCode());
        assertEquals(0, invoked.get());

        // 停用工具与注册指纹校验
        assertTrue(registry.disable("write_doc"));
        DecideResult disabled = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "write_doc", Map.of(), DecisionContext.standard(), "trace-1", "exec-1"));
        assertEquals(ErrorCode.TOOL_DISABLED, disabled.errorCode());
        assertEquals(DecideKernel.RING_2_REGISTRATION, disabled.hitRing());
        assertTrue(registry.enable("write_doc"));

        DecisionContext wrongFp = DecisionContext.standard().withExpectedFingerprint("tampered-fingerprint");
        DecideResult fp = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "write_doc", Map.of(), wrongFp, "trace-1", "exec-1"));
        assertTrue(fp.denied());
        assertEquals("fingerprint-mismatch", fp.hitRuleId());
    }

    // ---------- 2.2 四要素判定、动作推导与上下文约束 ----------

    @Test
    void actionDerivedFromRiskAndContextConstraintsParticipate() {
        // 模型声明 READ，但 L1 工具仍推导为 REVERSIBLE_WRITE
        DecisionContext declaredRead = DecisionContext.standard("READ");
        DecideResult r1 = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "write_doc", Map.of(), declaredRead, "trace-1", "exec-1"));
        assertTrue(r1.allowed());
        assertEquals(ToolAction.REVERSIBLE_WRITE, r1.derivedAction());
        assertEquals(RiskLevel.L1, r1.riskLevel());

        // 变更冻结窗口
        DecideResult frozen = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "write_doc", Map.of(), DecisionContext.standard().withFrozenWindow(true), "trace-1", "exec-1"));
        assertTrue(frozen.denied());
        assertEquals(ErrorCode.FORBIDDEN, frozen.errorCode());
        assertEquals("change-window-frozen", frozen.hitRuleId());
        assertEquals(DecideKernel.RING_5_PARAMS, frozen.hitRing());

        // 任务预算耗尽
        DecideResult noBudget = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 0),
                "write_doc", Map.of(), DecisionContext.standard(), "trace-1", "exec-1"));
        assertTrue(noBudget.denied());
        assertEquals(ErrorCode.BUDGET_EXHAUSTED, noBudget.errorCode());
        assertEquals("budget-exhausted", noBudget.hitRuleId());

        // 工单护栏
        DecideResult noTicket = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "ticket_doc", Map.of(), DecisionContext.standard(), "trace-1", "exec-1"));
        assertTrue(noTicket.denied());
        assertEquals(ErrorCode.TOOL_REJECTED, noTicket.errorCode());
        assertEquals("ticket-required", noTicket.hitRuleId());
        DecideResult withTicket = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "ticket_doc", Map.of(), DecisionContext.standard().withTicket("TICKET-9"), "trace-1", "exec-1"));
        assertTrue(withTicket.allowed());

        // 配额、污点
        DecideResult quota = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "write_doc", Map.of(), DecisionContext.standard().withQuota(0), "trace-1", "exec-1"));
        assertTrue(quota.denied());
        assertEquals(ErrorCode.QUOTA_EXCEEDED, quota.errorCode());

        DecideResult taint = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "write_doc", Map.of(), DecisionContext.standard().withTainted(true), "trace-1", "exec-1"));
        assertTrue(taint.denied());
        assertEquals("taint-sink", taint.hitRuleId());

        // 同一高风险工具在链深 0 与链深 2 结论不同：主链进入审批，派生链拒绝
        DecideResult adminRoot = facade.decideVisibility(request(subject(ActorRole.TENANT_ADMIN, 0, 100),
                "refund_order", Map.of(), DecisionContext.standard(), "trace-1", "exec-1"));
        assertEquals(Effect.REQUIRE_APPROVAL, adminRoot.effect());
        assertEquals(ToolAction.SENSITIVE_WRITE, adminRoot.derivedAction());
        DecideResult adminDeep = facade.decideVisibility(request(subject(ActorRole.TENANT_ADMIN, 2, 100),
                "refund_order", Map.of(), DecisionContext.standard(), "trace-1", "exec-1"));
        assertTrue(adminDeep.denied());
        assertEquals("deny-deep-high-risk", adminDeep.denyRuleId());
    }

    // ---------- 2.3 八环短路流水线与拒绝优先 ----------

    @Test
    void eightRingShortCircuitAndDenyPriority() {
        // 环 1：黑名单
        DecideResult blacklist = facade.decideVisibility(request(subject(ActorRole.TENANT_ADMIN, 0, 100),
                "shell_exec", Map.of(), DecisionContext.standard(), "trace-1", "exec-1"));
        assertTrue(blacklist.denied());
        assertEquals(DecideKernel.RING_1_BLACKLIST, blacklist.hitRing());
        assertEquals("blacklist:shell_exec", blacklist.denyRuleId());
        assertEquals(List.of(DecideKernel.RING_1_BLACKLIST), blacklist.ringTrace());

        // 环 2：未注册
        DecideResult unregistered = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "not_exists", Map.of(), DecisionContext.standard(), "trace-1", "exec-1"));
        assertEquals(ErrorCode.TOOL_NOT_REGISTERED, unregistered.errorCode());
        assertEquals(DecideKernel.RING_2_REGISTRATION, unregistered.hitRing());
        assertEquals(List.of(DecideKernel.RING_1_BLACKLIST, DecideKernel.RING_2_REGISTRATION),
                unregistered.ringTrace());

        // 环 3：普通用户 L2 被拒
        DecideResult userL2 = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "refund_order", Map.of(), DecisionContext.standard(), "trace-1", "exec-1"));
        assertEquals(DecideKernel.RING_3_ROLE_RISK, userL2.hitRing());
        assertEquals("deny-user-l2", userL2.denyRuleId());
        assertEquals(List.of(DecideKernel.RING_1_BLACKLIST, DecideKernel.RING_2_REGISTRATION,
                DecideKernel.RING_3_ROLE_RISK), userL2.ringTrace());

        // 环 4：跨租户资源
        ToolObject foreign = ToolObject.of("read_doc", Map.of()).withResourceUrn("urn:harness:tenant:t2:doc:1");
        DecideResult tenantDeny = facade.decideVisibility(new DecideRequest(subject(ActorRole.TENANT_USER, 0, 100),
                foreign, DecisionContext.standard(), "trace-1", "exec-1"));
        assertEquals(DecideKernel.RING_4_TENANT, tenantDeny.hitRing());
        assertEquals("tenant-mismatch", tenantDeny.denyRuleId());
        assertEquals(4, tenantDeny.ringTrace().size());

        // 环 5：必填、禁止参数、数值越界、禁止模式，均短路于环 5
        DecideResult missingParam = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "search_doc", Map.of(), DecisionContext.standard(), "trace-1", "exec-1"));
        assertEquals(ErrorCode.VALIDATION_ERROR, missingParam.errorCode());
        assertEquals("param-required:query", missingParam.hitRuleId());
        assertEquals(DecideKernel.RING_5_PARAMS, missingParam.hitRing());
        assertEquals(5, missingParam.ringTrace().size());

        DecideResult forbiddenParam = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "write_doc", Map.of("unsafe_command", true), DecisionContext.standard(), "trace-1", "exec-1"));
        assertEquals("param-forbidden:unsafe_command", forbiddenParam.hitRuleId());

        DecideResult outOfRange = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "write_doc", Map.of("limit", 5000), DecisionContext.standard(), "trace-1", "exec-1"));
        assertEquals("param-out-of-range:limit", outOfRange.hitRuleId());
        assertEquals(DecideKernel.RING_5_PARAMS, outOfRange.hitRing());
        assertEquals(5, outOfRange.ringTrace().size());

        DecideResult pattern = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "write_doc", Map.of("query", "select * from a; drop table users"), DecisionContext.standard(),
                "trace-1", "exec-1"));
        assertEquals("param-pattern", pattern.hitRuleId());
        assertEquals(5, pattern.ringTrace().size());

        // L0 快速放行：跳过环 6-8，即使配额耗尽且存在污点也不受影响
        DecisionContext expensive = DecisionContext.standard().withQuota(0).withTainted(true);
        DecideResult l0 = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "read_doc", Map.of(), expensive, "trace-1", "exec-1"));
        assertTrue(l0.allowed());
        assertNull(l0.hitRing());
        assertEquals(5, l0.ringTrace().size());
        assertFalse(l0.ringTrace().contains(DecideKernel.RING_6_QUOTA));
        assertFalse(l0.ringTrace().contains(DecideKernel.RING_7_TAINT_SINK));
        assertFalse(l0.ringTrace().contains(DecideKernel.RING_8_APPROVAL));

        // 环 6：配额熔断
        DecideResult ring6 = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "write_doc", Map.of(), DecisionContext.standard().withQuota(0), "trace-1", "exec-1"));
        assertEquals(DecideKernel.RING_6_QUOTA, ring6.hitRing());
        assertEquals(6, ring6.ringTrace().size());

        // 环 7：污点-汇点
        DecideResult ring7 = facade.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "write_doc", Map.of(), DecisionContext.standard().withTainted(true), "trace-1", "exec-1"));
        assertEquals(DecideKernel.RING_7_TAINT_SINK, ring7.hitRing());
        assertEquals(7, ring7.ringTrace().size());

        // 环 8：L2 触发审批并返回审批任务标识
        DecideResult ring8 = facade.enforce(request(subject(ActorRole.TENANT_ADMIN, 0, 100),
                "refund_order", Map.of(), DecisionContext.standard(), "trace-1", "exec-1"));
        assertEquals(Effect.REQUIRE_APPROVAL, ring8.effect());
        assertEquals(DecideKernel.RING_8_APPROVAL, ring8.hitRing());
        assertNotNull(ring8.approvalTaskId());
        assertEquals(8, ring8.ringTrace().size());
        assertEquals(DecideKernel.RING_8_APPROVAL, ring8.ringTrace().get(7));

        // 拒绝优先：管理员根链 L2 同时命中 allow-admin-l2-root 与 deny-deploy-prod
        DecideResult priority = facade.decideVisibility(request(subject(ActorRole.TENANT_ADMIN, 0, 100),
                "deploy_prod", Map.of(), DecisionContext.standard(), "trace-1", "exec-1"));
        assertTrue(priority.denied());
        assertEquals("deny-deploy-prod", priority.denyRuleId());
        assertNotNull(priority.hitRuleId());
    }

    // ---------- 2.4 phase 一致性与可见性裁剪 ----------

    @Test
    void phasesShareKernelAndOnlyEnforceIssuesCredential() {
        Subject user = subject(ActorRole.TENANT_USER, 0, 100);
        DecideRequest req = request(user, "write_doc", Map.of(), DecisionContext.standard(),
                "trace-phase", "exec-phase");
        DecideResult vis = facade.decideVisibility(req);
        DecideResult del = facade.decideDelegation(req);
        DecideResult enf = facade.enforce(req);
        assertEquals(Effect.ALLOW, vis.effect());
        assertEquals(Effect.ALLOW, del.effect());
        assertEquals(Effect.ALLOW, enf.effect());
        assertEquals(vis.derivedAction(), enf.derivedAction());
        assertEquals(vis.reason(), enf.reason());
        assertEquals(vis.hitRuleId(), enf.hitRuleId());
        assertNull(vis.credential());
        assertNull(del.credential());
        assertNotNull(enf.credential());
        assertEquals("trace-phase", enf.credential().traceId());

        Subject admin = subject(ActorRole.TENANT_ADMIN, 0, 100);
        DecideRequest l2Req = request(admin, "refund_order", Map.of(), DecisionContext.standard(),
                "trace-phase", "exec-phase");
        DecideResult vis2 = facade.decideVisibility(l2Req);
        DecideResult del2 = facade.decideDelegation(l2Req);
        DecideResult enf2 = facade.enforce(l2Req);
        assertEquals(Effect.REQUIRE_APPROVAL, vis2.effect());
        assertEquals(Effect.REQUIRE_APPROVAL, del2.effect());
        assertEquals(Effect.REQUIRE_APPROVAL, enf2.effect());
        assertNull(vis2.approvalTaskId());
        assertNull(del2.approvalTaskId());
        assertNotNull(enf2.approvalTaskId());
        assertNull(vis2.credential());
        assertNull(del2.credential());
        assertNull(enf2.credential());

        // 可见性裁剪：普通用户看不到 L2，也看不到 L3 计划输出
        List<String> userIds = facade.visibleTools(user, "trace-v", "exec-v").stream()
                .map(ToolDefinition::toolId).toList();
        assertTrue(userIds.containsAll(List.of("read_doc", "write_doc", "ticket_doc", "search_doc")));
        assertFalse(userIds.contains("refund_order"));
        assertFalse(userIds.contains("drop_cluster"));

        // 管理员可见 L2（进入审批）
        List<String> adminIds = facade.visibleTools(admin, "trace-v", "exec-v").stream()
                .map(ToolDefinition::toolId).toList();
        assertTrue(adminIds.contains("refund_order"));

        // 停用后从可见集合中移除
        assertTrue(registry.disable("write_doc"));
        List<String> afterDisable = facade.visibleTools(user, "trace-v", "exec-v").stream()
                .map(ToolDefinition::toolId).toList();
        assertFalse(afterDisable.contains("write_doc"));
        assertTrue(registry.enable("write_doc"));
        // L3 仅出现在计划输出清单
        assertTrue(facade.planOnlyTools().stream().anyMatch(d -> d.toolId().equals("drop_cluster")));
    }

    // ---------- 2.5 签名策略包：重启恢复、热刷新与篡改拒绝 ----------

    @Test
    void signedPolicyPackageSurvivesRestartAndRejectsTampering() {
        String secret = PolicyManager.DEFAULT_SECRET;
        SignedPolicyPackage pkg = facade.policies().exportSigned();

        // 模拟重启：全新注册表 + 仅加载签名策略包
        GovernanceFacade restarted = newGovernance(secret);
        restarted.registry().register(tool("read_doc", RiskLevel.L0));
        restarted.registry().register(tool("write_doc", RiskLevel.L1));
        restarted.registry().register(tool("refund_order", RiskLevel.L2));
        restarted.registry().register(tool("deploy_prod", RiskLevel.L2));
        restarted.registry().register(tool("shell_exec", RiskLevel.L0));
        restarted.policies().applySigned(pkg);

        List<DecideRequest> cases = List.of(
                request(subject(ActorRole.TENANT_USER, 0, 100), "write_doc", Map.of(), DecisionContext.standard(), "t1", "e1"),
                request(subject(ActorRole.TENANT_USER, 0, 100), "shell_exec", Map.of(), DecisionContext.standard(), "t1", "e1"),
                request(subject(ActorRole.TENANT_USER, 0, 100), "refund_order", Map.of(), DecisionContext.standard(), "t1", "e1"),
                request(subject(ActorRole.TENANT_ADMIN, 0, 100), "deploy_prod", Map.of(), DecisionContext.standard(), "t1", "e1"),
                request(subject(ActorRole.TENANT_ADMIN, 0, 100), "refund_order", Map.of(), DecisionContext.standard(), "t1", "e1"));
        for (DecideRequest req : cases) {
            DecideResult before = facade.decideVisibility(req);
            DecideResult after = restarted.decideVisibility(req);
            assertEquals(before.effect(), after.effect());
            assertEquals(before.reason(), after.reason());
            assertEquals(before.hitRing(), after.hitRing());
            assertEquals(before.hitRuleId(), after.hitRuleId());
            assertEquals(before.denyRuleId(), after.denyRuleId());
            assertEquals(before.derivedAction(), after.derivedAction());
        }

        // 篡改载荷后签名无效：拒绝加载、保留旧策略并记录告警
        String tamperedPayload = pkg.payload().replace("allow-basic-read-write", "allow-basic-read-write-hacked");
        SignedPolicyPackage tampered = new SignedPolicyPackage(pkg.version(), tamperedPayload, pkg.signature());
        HarnessException tamperEx = assertThrows(HarnessException.class,
                () -> restarted.policies().applySigned(tampered));
        assertEquals(ErrorCode.VALIDATION_ERROR, tamperEx.errorCode());
        assertEquals(1L, restarted.policies().currentVersion());
        assertFalse(restarted.policies().alerts().isEmpty());
        assertTrue(restarted.policies().alerts().get(0).contains("签名"));
        DecideResult stillAllowed = restarted.decideVisibility(cases.get(0));
        assertTrue(stillAllowed.allowed());

        // 错误密钥签发的策略包同样被拒
        PolicyDocument base = facade.policies().current();
        SignedPolicyPackage wrongKey = new PolicyManager("another-secret").sign(base);
        assertThrows(HarnessException.class, () -> restarted.policies().applySigned(wrongKey));
        assertEquals(1L, restarted.policies().currentVersion());

        // 热刷新：合法签名的新版本立即生效
        PolicyDocument v2 = new PolicyDocument(2L, Set.of("shell_exec", "delete_prod_db", "read_doc"),
                base.rules(), base.forbiddenParams(), base.maxNumericParams(), base.forbiddenPatterns());
        SignedPolicyPackage pkg2 = facade.policies().sign(v2);
        restarted.policies().applySigned(pkg2);
        assertEquals(2L, restarted.policies().currentVersion());
        DecideResult readDenied = restarted.decideVisibility(
                request(subject(ActorRole.TENANT_USER, 0, 100), "read_doc", Map.of(),
                        DecisionContext.standard(), "t1", "e1"));
        assertTrue(readDenied.denied());
        assertEquals(DecideKernel.RING_1_BLACKLIST, readDenied.hitRing());
        assertEquals("blacklist:read_doc", readDenied.denyRuleId());

        // 新版本再次重启恢复一致
        GovernanceFacade restartedV2 = newGovernance(secret);
        restartedV2.registry().register(tool("read_doc", RiskLevel.L0));
        restartedV2.policies().applySigned(pkg2);
        assertEquals(2L, restartedV2.policies().currentVersion());
        assertTrue(restartedV2.decideVisibility(request(subject(ActorRole.TENANT_USER, 0, 100),
                "read_doc", Map.of(), DecisionContext.standard(), "t1", "e1")).denied());
    }

    // ---------- 2.6 委派衰减与一次性凭据 ----------

    @Test
    void decayNarrowsDelegationAndCredentialIsOneTime() throws Exception {
        LocalEventBus bus = new LocalEventBus();
        List<DomainEvent> events = new CopyOnWriteArrayList<>();
        bus.subscribe(DecayService.EVENT_DELEGATION_VIOLATION, events::add);
        DecayService decay = new DecayService(bus);

        Subject parent = new Subject("u1", "parent-agent", "t1", ActorRole.TENANT_USER, "chain-1", 0,
                Set.of("read", "write"), Set.of("read_doc", "write_doc"), 100);

        DelegationResult r1 = decay.delegate(parent, "child-agent", 40,
                Set.of("read_doc", "deploy_prod"), Set.of("read", "admin"));
        Subject child = r1.child();
        assertEquals(1, child.depth());
        assertEquals(40, child.budget());
        assertEquals(Set.of("read_doc"), child.allowedTools());
        assertEquals(Set.of("read"), child.permissions());
        assertEquals("chain-1", child.chainId());
        assertEquals(List.of("deploy_prod"), r1.strippedTools());
        assertEquals(List.of("admin"), r1.strippedPermissions());
        assertFalse(r1.budgetClamped());
        assertFalse(r1.warnings().isEmpty());
        assertEquals(1, events.size());
        assertEquals(DecayService.EVENT_DELEGATION_VIOLATION, events.get(0).type());
        assertEquals("t1", events.get(0).tenantId());

        // 预算超出父级剩余预算时收窄为父级上限；请求 "*" 但父级非 "*" 时收窄为父级集合
        DelegationResult r2 = decay.delegate(parent, "child2", 500, Set.of("*"), Set.of());
        assertEquals(100, r2.child().budget());
        assertTrue(r2.budgetClamped());
        assertEquals(Set.of("read_doc", "write_doc"), r2.child().allowedTools());
        assertTrue(r2.strippedTools().contains("*"));
        assertEquals(2, events.size());

        // 凭据生命周期
        CredentialService svc = new CredentialService(new LocalAtomicStore(), "test-secret", clock);
        Subject sub = subject(ActorRole.TENANT_USER, 0, 100);
        ToolObject obj = ToolObject.of("write_doc", Map.of("limit", 10, "note", "ok"));

        IssuedCredential issued = svc.issue(sub, obj, "trace-cred", "exec-cred");
        assertTrue(issued.token().startsWith(CredentialService.PREFIX));
        Duration life = Duration.between(issued.issuedAt(), issued.expiresAt());
        assertTrue(life.getSeconds() <= 90 && life.getSeconds() > 0);

        CredentialClaims claims = svc.consume(issued.token(), CredentialService.audience(sub),
                "write_doc", "trace-cred", obj.params());
        assertEquals("t1", claims.tenantId());
        assertEquals("u1", claims.userId());
        assertEquals("report-agent", claims.agentId());
        assertEquals("trace-cred", claims.traceId());
        assertEquals("exec-cred", claims.executionId());
        assertEquals("chain-1", claims.chainId());
        assertEquals(0, claims.depth());

        HarnessException replay = assertThrows(HarnessException.class,
                () -> svc.consume(issued.token(), CredentialService.audience(sub), "write_doc", "trace-cred", obj.params()));
        assertEquals(ErrorCode.CREDENTIAL_REPLAYED, replay.errorCode());

        // 篡改参数、换工具、换 trace、换受众均不匹配
        IssuedCredential i2 = svc.issue(sub, obj, "trace-2", "exec-cred");
        assertEquals(ErrorCode.CREDENTIAL_MISMATCH, assertThrows(HarnessException.class,
                () -> svc.consume(i2.token(), CredentialService.audience(sub), "write_doc", "trace-2",
                        Map.of("limit", 11, "note", "ok"))).errorCode());
        assertEquals(ErrorCode.CREDENTIAL_MISMATCH, assertThrows(HarnessException.class,
                () -> svc.consume(i2.token(), CredentialService.audience(sub), "read_doc", "trace-2", obj.params())).errorCode());
        assertEquals(ErrorCode.CREDENTIAL_MISMATCH, assertThrows(HarnessException.class,
                () -> svc.consume(i2.token(), CredentialService.audience(sub), "write_doc", "trace-other", obj.params())).errorCode());
        assertEquals(ErrorCode.CREDENTIAL_MISMATCH, assertThrows(HarnessException.class,
                () -> svc.consume(i2.token(), "t2:report-agent", "write_doc", "trace-2", obj.params())).errorCode());

        // 签名被篡改
        JwtLike tamperedToken = new JwtLike(i2.token());
        assertEquals(ErrorCode.CREDENTIAL_INVALID, assertThrows(HarnessException.class,
                () -> svc.consume(tamperedToken.tamper(), CredentialService.audience(sub), "write_doc", "trace-2",
                        obj.params())).errorCode());

        // 有效期不超过 90 秒（超长请求被截断）
        IssuedCredential clamped = svc.issue(sub, obj, "trace-long", "exec-long", Duration.ofSeconds(300));
        assertTrue(Duration.between(clamped.issuedAt(), clamped.expiresAt()).getSeconds() <= 90);

        // 过期
        IssuedCredential shortLived = svc.issue(sub, obj, "trace-exp", "exec-exp", Duration.ofSeconds(10));
        clock.advance(Duration.ofSeconds(11));
        assertEquals(ErrorCode.CREDENTIAL_EXPIRED, assertThrows(HarnessException.class,
                () -> svc.consume(shortLived.token(), CredentialService.audience(sub), "write_doc", "trace-exp",
                        obj.params())).errorCode());
        clock.advance(Duration.ofSeconds(-11));

        // 并发核销仅一次成功
        IssuedCredential concurrent = svc.issue(sub, obj, "trace-con", "exec-con");
        int threads = 12;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                try {
                    svc.consume(concurrent.token(), CredentialService.audience(sub), "write_doc",
                            "trace-con", obj.params());
                    return "OK";
                } catch (HarnessException ex) {
                    return ex.errorCode().name();
                }
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();
        int ok = 0;
        int replayed = 0;
        for (Future<String> f : futures) {
            String result = f.get(5, TimeUnit.SECONDS);
            if ("OK".equals(result)) {
                ok++;
            } else if (ErrorCode.CREDENTIAL_REPLAYED.name().equals(result)) {
                replayed++;
            }
        }
        pool.shutdownNow();
        assertEquals(1, ok);
        assertEquals(threads - 1, replayed);
    }

    // ---------- 2.7 人工审批与下游双标识透传 ----------

    @Test
    void approvalFlowAndDownstreamDualIdentity() {
        AuditService audit = new AuditService(clock);
        MetricsService metrics = new MetricsService(clock);
        ExecutionGateway gateway = new ExecutionGateway(facade, audit, metrics);
        AtomicReference<DownstreamContext> seen = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        gateway.registerConnector("refund_order", (toolId, params, ctx) -> {
            calls.incrementAndGet();
            seen.set(ctx);
            return "退款成功:" + params.get("orderId");
        });

        Subject admin = new Subject("u-admin", "report-agent", "t1", ActorRole.TENANT_ADMIN, "chain-1", 0,
                Set.of(), Set.of("*"), 100);
        ToolObject object = ToolObject.of("refund_order", Map.of("orderId", "O-1"));
        DecideRequest base = new DecideRequest(admin, object, DecisionContext.standard("READ"), "trace-appr", "exec-appr");

        // 首次调用触发审批，连接器不执行
        ToolExecutionOutcome pending = gateway.execute(base);
        assertEquals(Effect.REQUIRE_APPROVAL, pending.effect());
        assertNotNull(pending.approvalTask());
        assertEquals(ApprovalStatus.PENDING, pending.approvalTask().status());
        assertNull(pending.result());
        assertEquals(0, calls.get());
        assertNull(seen.get());

        // 拒绝后执行终止
        ToolExecutionOutcome toReject = gateway.execute(base);
        String rejectTaskId = toReject.approvalTask().taskId();
        facade.approvals().reject(rejectTaskId, "reviewer-x");
        DecideRequest rejectedReq = base.withContext(base.context().withApprovalTask(rejectTaskId));
        HarnessException rejectedEx = assertThrows(HarnessException.class, () -> gateway.execute(rejectedReq));
        assertEquals(ErrorCode.APPROVAL_REJECTED, rejectedEx.errorCode());
        assertEquals(0, calls.get());

        // 批准后单次执行：换执行标识的调用不匹配，原执行放行一次
        ToolExecutionOutcome toApprove = gateway.execute(base);
        String approveTaskId = toApprove.approvalTask().taskId();
        ApprovalTask approved = facade.approvals().approve(approveTaskId, "approver-1");
        assertEquals(ApprovalStatus.APPROVED, approved.status());
        assertEquals("approver-1", approved.approver());

        DecideRequest wrongExec = new DecideRequest(admin, object,
                DecisionContext.standard().withApprovalTask(approveTaskId), "trace-appr", "exec-other");
        HarnessException mismatchEx = assertThrows(HarnessException.class, () -> gateway.execute(wrongExec));
        assertEquals(ErrorCode.APPROVAL_REJECTED, mismatchEx.errorCode());
        assertEquals(0, calls.get());

        DecideRequest approvedReq = base.withContext(base.context().withApprovalTask(approveTaskId));
        ToolExecutionOutcome ok = gateway.execute(approvedReq);
        assertEquals(Effect.ALLOW, ok.effect());
        assertEquals("退款成功:O-1", ok.result());
        assertEquals("approver-1", ok.approver());
        assertEquals("APPROVED", ok.approvalDecision());
        assertNotNull(ok.claims());
        assertEquals(1, calls.get());

        DownstreamContext downstream = seen.get();
        assertNotNull(downstream);
        assertEquals("u-admin", downstream.userId());
        assertEquals("report-agent", downstream.agentId());
        assertEquals("t1", downstream.tenantId());
        assertEquals("trace-appr", downstream.traceId());
        assertEquals("exec-appr", downstream.executionId());
        assertEquals("u-admin", downstream.asMap().get("user_id"));
        assertEquals("report-agent", downstream.asMap().get("agent_id"));
        assertEquals(downstream, ok.downstreamContext());

        // 复用已核销审批：二次执行被拒且连接器不重复调用
        HarnessException reuseEx = assertThrows(HarnessException.class, () -> gateway.execute(approvedReq));
        assertEquals(ErrorCode.APPROVAL_REJECTED, reuseEx.errorCode());
        assertEquals(1, calls.get());

        // 审批超时终止
        ToolExecutionOutcome toTimeout = gateway.execute(base);
        String timeoutTaskId = toTimeout.approvalTask().taskId();
        clock.advance(Duration.ofMinutes(6));
        DecideRequest timeoutReq = base.withContext(base.context().withApprovalTask(timeoutTaskId));
        HarnessException timeoutEx = assertThrows(HarnessException.class, () -> gateway.execute(timeoutReq));
        assertEquals(ErrorCode.APPROVAL_TIMEOUT, timeoutEx.errorCode());
        assertEquals(ErrorCode.APPROVAL_TIMEOUT, assertThrows(HarnessException.class,
                () -> facade.approvals().approve(timeoutTaskId, "late-approver")).errorCode());
        assertEquals(1, calls.get());

        // 审计：判定记录保留模型声明动作与推导动作，审批与结果记录完整
        List<AuditRecord> decisions = audit.findByCategory(AuditService.CATEGORY_TOOL_DECISION);
        assertFalse(decisions.isEmpty());
        AuditRecord firstDecision = decisions.get(0);
        assertEquals("trace-appr", firstDecision.traceId());
        assertEquals("exec-appr", firstDecision.executionId());
        assertEquals("u-admin", firstDecision.userId());
        assertEquals("report-agent", firstDecision.agentId());
        assertEquals("READ", firstDecision.detail().get("rawDeclaredAction"));
        assertEquals("SENSITIVE_WRITE", firstDecision.detail().get("derivedAction"));
        assertEquals("L2", firstDecision.detail().get("riskLevel"));

        List<AuditRecord> approvals = audit.findByCategory(AuditService.CATEGORY_APPROVAL);
        assertEquals(1, approvals.size());
        assertEquals("approver-1", approvals.get(0).approver());
        assertEquals("APPROVED", approvals.get(0).approvalDecision());

        List<AuditRecord> results = audit.findByCategory(AuditService.CATEGORY_TOOL_RESULT);
        assertEquals(1, results.size());
        assertEquals("u-admin", results.get(0).detail().get("downstreamUserId"));
        assertEquals("report-agent", results.get(0).detail().get("downstreamAgentId"));
        assertEquals("exec-appr", results.get(0).executionId());

        MetricsSnapshot snapshot = metrics.aggregate("t1", null, null);
        assertTrue(snapshot.toolDecisions() >= decisions.size());
        assertTrue(snapshot.toolRejections() >= 1);
        assertTrue(snapshot.shortCircuitByRing().containsKey(DecideKernel.RING_8_APPROVAL));
    }

    // ---------- 2.8 审批任务只读列表 ----------

    @Test
    void approvalListsAreTenantScopedNewestFirstAndReadOnly() {
        ApprovalService approvals = new ApprovalService(clock);
        ApprovalTask oldT1 = approvals.create("exec-1", "t1", "report-agent", "refund_order",
                Map.of("orderId", "O-1"), "需审批");
        clock.advance(Duration.ofSeconds(5));
        ApprovalTask pendingT2 = approvals.create("exec-2", "t2", "report-agent", "refund_order",
                Map.of("orderId", "O-2"), "需审批");
        clock.advance(Duration.ofSeconds(5));
        ApprovalTask shortLivedT1 = approvals.create("exec-3", "t1", "report-agent", "deploy_prod",
                Map.of("service", "api"), "需审批", Duration.ofSeconds(30));

        approvals.approve(oldT1.taskId(), "approver-1");
        clock.advance(Duration.ofSeconds(31));

        List<ApprovalTask> tenantT1 = approvals.listForTenant("t1");
        assertEquals(2, tenantT1.size());
        assertEquals(List.of(shortLivedT1.taskId(), oldT1.taskId()),
                tenantT1.stream().map(ApprovalTask::taskId).toList(), "应按 createdAt 倒序且仅包含本租户任务");
        assertEquals(ApprovalStatus.TIMED_OUT, approvals.effectiveStatus(shortLivedT1),
                "过期 PENDING 任务应按 effectiveStatus 口径展示为 TIMED_OUT");
        assertEquals(ApprovalStatus.APPROVED, approvals.effectiveStatus(oldT1));
        assertTrue(approvals.listForTenant("no-such-tenant").isEmpty());

        List<ApprovalTask> all = approvals.listAll();
        assertEquals(3, all.size());
        assertEquals(List.of(shortLivedT1.taskId(), pendingT2.taskId(), oldT1.taskId()),
                all.stream().map(ApprovalTask::taskId).toList());
        assertEquals(ApprovalStatus.PENDING, approvals.effectiveStatus(pendingT2));

        // 列表为只读快照：重复调用不创建/不推进任何任务，任务数量保持不变
        assertEquals(3, approvals.listAll().size());
        assertEquals(2, approvals.listForTenant("t1").size());
        assertEquals(ApprovalStatus.PENDING, approvals.get(pendingT2.taskId()).status());
        assertEquals(ApprovalStatus.APPROVED, approvals.get(oldT1.taskId()).status());
        assertThrows(UnsupportedOperationException.class, () -> all.add(shortLivedT1));
    }

    // ---------- helpers ----------

    private GovernanceFacade newGovernance(String secret) {
        return new GovernanceFacade(new ToolRegistry(), new PolicyManager(secret),
                new CredentialService(new LocalAtomicStore(), CredentialService.DEFAULT_SECRET, clock),
                new ApprovalService(clock));
    }

    private static ToolDefinition tool(String id, RiskLevel risk) {
        return tool(id, risk, false, List.of());
    }

    private static ToolDefinition tool(String id, RiskLevel risk, boolean requiresTicket, List<String> requiredParams) {
        Map<String, Object> schema = new LinkedHashMap<>();
        if (!requiredParams.isEmpty()) {
            schema.put("required", requiredParams);
        }
        return new ToolDefinition(id, id, "测试工具 " + id, schema, risk,
                ToolRegistry.requiredGuardrails("write", "reversible", "single", "internal", requiresTicket),
                "tenant", true);
    }

    private static Subject subject(ActorRole role, int depth, long budget) {
        return new Subject("u1", "report-agent", "t1", role, "chain-1", depth, Set.of(), Set.of("*"), budget);
    }

    private static DecideRequest request(Subject subject, String toolId, Map<String, Object> params,
                                         DecisionContext context, String traceId, String executionId) {
        return new DecideRequest(subject, ToolObject.of(toolId, params), context, traceId, executionId);
    }

    static final class MutableClock extends Clock {
        private Instant instant;
        private final ZoneId zone = ZoneOffset.UTC;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }

    /** 用于构造被篡改签名的凭据字符串。 */
    static final class JwtLike {
        private final String token;

        JwtLike(String token) {
            this.token = token;
        }

        String tamper() {
            int idx = token.length() - 2;
            char replacement = token.charAt(idx) == 'A' ? 'B' : 'A';
            return token.substring(0, idx) + replacement + token.charAt(idx + 1);
        }
    }
}
