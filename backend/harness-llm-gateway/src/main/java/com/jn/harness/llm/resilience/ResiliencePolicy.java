package com.jn.harness.llm.resilience;

import java.time.Duration;

/** 上游调用容错策略：最大尝试次数、重试退避、熔断失败阈值与熔断开启持续时长。 */
public record ResiliencePolicy(
        int maxAttempts,
        Duration retryBackoff,
        int failureThreshold,
        Duration circuitOpenDuration) {

    public ResiliencePolicy {
        maxAttempts = maxAttempts < 1 ? 1 : maxAttempts;
        retryBackoff = retryBackoff == null || retryBackoff.isNegative() ? Duration.ZERO : retryBackoff;
        failureThreshold = failureThreshold < 1 ? 1 : failureThreshold;
        circuitOpenDuration = circuitOpenDuration == null || circuitOpenDuration.isNegative()
                || circuitOpenDuration.isZero() ? Duration.ofSeconds(10) : circuitOpenDuration;
    }

    public static ResiliencePolicy defaults() {
        return new ResiliencePolicy(2, Duration.ZERO, 3, Duration.ofSeconds(10));
    }
}
