package com.jn.harness.llm.resilience;

import java.time.Clock;
import java.time.Duration;

/** 按后端计数的熔断器：连续失败达到阈值后开启，开启时长结束后放行一次半开探测。 */
final class CircuitBreaker {

    private final int failureThreshold;
    private final long openDurationMillis;
    private final Clock clock;
    private int consecutiveFailures;
    private long openedAt = -1L;

    CircuitBreaker(int failureThreshold, Duration openDuration, Clock clock) {
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openDurationMillis = openDuration == null ? 0L : openDuration.toMillis();
        this.clock = clock;
    }

    synchronized boolean allow() {
        if (openedAt < 0) {
            return true;
        }
        if (clock.millis() - openedAt >= openDurationMillis) {
            openedAt = -1L;
            consecutiveFailures = Math.max(0, failureThreshold - 1);
            return true;
        }
        return false;
    }

    synchronized void recordSuccess() {
        consecutiveFailures = 0;
        openedAt = -1L;
    }

    synchronized void recordFailure() {
        consecutiveFailures++;
        if (consecutiveFailures >= failureThreshold) {
            openedAt = clock.millis();
        }
    }

    synchronized boolean isOpen() {
        return openedAt >= 0 && clock.millis() - openedAt < openDurationMillis;
    }

    synchronized void reset() {
        consecutiveFailures = 0;
        openedAt = -1L;
    }
}
