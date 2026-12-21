package com.jn.harness.llm.resilience;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.llm.client.ModelClient;
import com.jn.harness.llm.model.ModelCallRequest;
import com.jn.harness.llm.model.ModelResponse;
import com.jn.harness.llm.routing.BackendEndpoint;
import com.jn.harness.llm.routing.ModelRegistry;
import com.jn.harness.llm.routing.RoutingDecision;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 带重试、熔断与降级的模型调用器：
 * 主后端失败且错误可重试时按策略重试，连续失败达到阈值触发熔断；主后端不可用时切换到降级后端。
 * 流式调用若已向下游输出片段，则不再重试或降级，避免重复输出。
 */
public class ResilientModelInvoker {

    @FunctionalInterface
    private interface BackendCall {
        ModelResponse call(ModelClient client, BackendEndpoint backend);
    }

    private final Map<String, ModelClient> clients = new ConcurrentHashMap<>();
    private final Map<String, CircuitBreaker> circuits = new ConcurrentHashMap<>();
    private final ResiliencePolicy policy;
    private final Clock clock;

    public ResilientModelInvoker() {
        this(ResiliencePolicy.defaults(), Clock.systemUTC());
    }

    public ResilientModelInvoker(ResiliencePolicy policy) {
        this(policy, Clock.systemUTC());
    }

    public ResilientModelInvoker(ResiliencePolicy policy, Clock clock) {
        this.policy = policy == null ? ResiliencePolicy.defaults() : policy;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public ResilientModelInvoker(Map<String, ModelClient> clients, ResiliencePolicy policy) {
        this(policy, Clock.systemUTC());
        if (clients != null) {
            this.clients.putAll(clients);
        }
    }

    public ResilientModelInvoker(Map<String, ModelClient> clients, ResiliencePolicy policy, Clock clock) {
        this(policy, clock);
        if (clients != null) {
            this.clients.putAll(clients);
        }
    }

    public void registerClient(String backendId, ModelClient client) {
        if (backendId == null || backendId.isBlank() || client == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "后端标识与模型客户端不能为空");
        }
        clients.put(backendId, client);
    }

    /** 注销运行时注册的模型客户端并同步移除熔断器状态；仅允许 console-user-* 与 platform-remote。 */
    public boolean unregisterClient(String backendId) {
        if (backendId == null || backendId.isBlank()
                || !(backendId.startsWith(ModelRegistry.CONSOLE_USER_BACKEND_PREFIX)
                || ModelRegistry.PLATFORM_REMOTE_BACKEND.equals(backendId))) {
            return false;
        }
        circuits.remove(backendId);
        return clients.remove(backendId) != null;
    }

    public boolean isCircuitOpen(String backendId) {
        CircuitBreaker breaker = backendId == null ? null : circuits.get(backendId);
        return breaker != null && breaker.isOpen();
    }

    public void resetCircuits() {
        circuits.clear();
    }

    public ResiliencePolicy policy() {
        return policy;
    }

    /** 非流式调用：按路由结果调用主后端，必要时重试或降级到降级后端。 */
    public InvocationOutcome invoke(RoutingDecision route, ModelCallRequest request) {
        return execute(route, (client, backend) -> client.chat(bind(request, backend)), () -> false);
    }

    /** 流式调用：逐段回调；若已经输出片段后上游失败，则直接失败而不重试/降级。 */
    public InvocationOutcome stream(RoutingDecision route, ModelCallRequest request, Consumer<String> onChunk) {
        AtomicBoolean emitted = new AtomicBoolean(false);
        Consumer<String> guarded = chunk -> {
            if (chunk != null && !chunk.isEmpty()) {
                emitted.set(true);
                if (onChunk != null) {
                    onChunk.accept(chunk);
                }
            }
        };
        return execute(route, (client, backend) -> client.stream(bind(request, backend), guarded), emitted::get);
    }

    private InvocationOutcome execute(RoutingDecision route, BackendCall call, BooleanSupplier stopRetrying) {
        if (route == null || route.backend() == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "路由结果未解析到主后端");
        }
        BackendEndpoint primary = route.backend();
        BackendEndpoint fallback = route.fallbackBackend();
        if (fallback != null && fallback.backendId().equals(primary.backendId())) {
            fallback = null;
        }
        int[] attempts = new int[]{0};
        HarnessException primaryError;
        try {
            ModelResponse response = callWithResilience(primary, call, stopRetrying, attempts);
            return new InvocationOutcome(response, primary, false, null, attempts[0]);
        } catch (HarnessException e) {
            primaryError = e;
        }
        if (stopRetrying.getAsBoolean() || isCancellation(primaryError) || Thread.currentThread().isInterrupted()) {
            throw primaryError;
        }
        if (fallback != null) {
            try {
                ModelResponse response = callWithResilience(fallback, call, stopRetrying, attempts);
                return new InvocationOutcome(response, fallback, true, primary.backendId(), attempts[0]);
            } catch (HarnessException fallbackError) {
                Map<String, Object> details = new java.util.LinkedHashMap<>(fallbackError.details());
                details.put("primaryBackendId", primary.backendId());
                details.put("fallbackBackendId", fallback.backendId());
                details.put("primaryError", primaryError.getMessage() == null ? "" : primaryError.getMessage());
                throw new HarnessException(fallbackError.errorCode(), fallbackError.getMessage(), details);
            }
        }
        throw primaryError;
    }

    private ModelResponse callWithResilience(BackendEndpoint backend, BackendCall call,
                                             BooleanSupplier stopRetrying, int[] attempts) {
        ModelClient client = requireClient(backend);
        CircuitBreaker breaker = circuits.computeIfAbsent(backend.backendId(),
                id -> new CircuitBreaker(policy.failureThreshold(), policy.circuitOpenDuration(), clock));
        if (!breaker.allow()) {
            throw new HarnessException(ErrorCode.MODEL_CIRCUIT_OPEN, "模型后端熔断开启: " + backend.backendId(),
                    Map.<String, Object>of(
                            "backendId", backend.backendId(),
                            "circuitOpenDurationMs", policy.circuitOpenDuration().toMillis()));
        }
        HarnessException lastError = null;
        int maxAttempts = policy.maxAttempts();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (stopRetrying.getAsBoolean()) {
                break;
            }
            attempts[0]++;
            try {
                ModelResponse response = call.call(client, backend);
                breaker.recordSuccess();
                return response;
            } catch (RuntimeException ex) {
                HarnessException error = toHarnessException(ex, backend);
                lastError = error;
                if (isCancellation(error) || Thread.currentThread().isInterrupted()) {
                    // 线程被外部取消（如协议调用超时中断）不属于后端故障：不重试、不计熔断、不降级
                    break;
                }
                boolean upstreamClientError = isUpstreamClientError(error);
                if (!upstreamClientError) {
                    breaker.recordFailure();
                }
                if (stopRetrying.getAsBoolean()) {
                    break;
                }
                if (upstreamClientError || !error.errorCode().retryable() || attempt >= maxAttempts) {
                    break;
                }
                if (!breaker.allow()) {
                    break;
                }
                if (!sleepBackoff()) {
                    break;
                }
            }
        }
        if (lastError != null) {
            throw lastError;
        }
        throw new HarnessException(ErrorCode.MODEL_UPSTREAM_ERROR, "模型调用未产生结果",
                Map.of("backendId", backend.backendId()));
    }

    private ModelClient requireClient(BackendEndpoint backend) {
        ModelClient client = clients.get(backend.backendId());
        if (client == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "后端未配置模型客户端: " + backend.backendId());
        }
        return client;
    }

    private ModelCallRequest bind(ModelCallRequest request, BackendEndpoint backend) {
        return new ModelCallRequest(backend.backendId(), backend.actualModel(), request.messages(),
                request.temperature(), request.maxTokens(), request.scene(), request.traceId(), request.tools());
    }

    /** 取消错误（线程中断/外部取消）不应计作后端故障。 */
    private static boolean isCancellation(HarnessException error) {
        return error != null && error.errorCode() == ErrorCode.CANCELLED;
    }

    /** 上游 4xx 参数/鉴权错误属于请求级错误：不在同一后端重试，也不计入熔断失败。 */
    private static boolean isUpstreamClientError(HarnessException error) {
        if (error == null || error.errorCode() != ErrorCode.MODEL_UPSTREAM_ERROR) {
            return false;
        }
        Object status = error.details().get("status");
        return status instanceof Number number && number.intValue() >= 400 && number.intValue() < 500;
    }

    private HarnessException toHarnessException(RuntimeException ex, BackendEndpoint backend) {
        if (ex instanceof HarnessException harnessException) {
            return harnessException;
        }
        String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        return new HarnessException(ErrorCode.MODEL_UPSTREAM_ERROR, "上游模型调用异常: " + message,
                Map.of("backendId", backend.backendId()));
    }

    private boolean sleepBackoff() {
        Duration backoff = policy.retryBackoff();
        if (backoff == null || backoff.isZero() || backoff.isNegative()) {
            return true;
        }
        try {
            Thread.sleep(backoff.toMillis());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
