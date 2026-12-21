package com.jn.harness.agent.loop;

import java.time.Duration;

/** 有限重试策略：最大尝试次数与退避时长（默认零退避便于确定性测试）。 */
public record RetryPolicy(int maxAttempts, Duration backoff) {

    public RetryPolicy {
        maxAttempts = Math.max(1, maxAttempts);
        backoff = backoff == null || backoff.isNegative() ? Duration.ZERO : backoff;
    }

    public static RetryPolicy defaults() {
        return new RetryPolicy(3, Duration.ofMillis(5));
    }

    public static RetryPolicy noRetry() {
        return new RetryPolicy(1, Duration.ZERO);
    }

    public static RetryPolicy fixed(int maxAttempts, long backoffMillis) {
        return new RetryPolicy(maxAttempts, Duration.ofMillis(Math.max(0, backoffMillis)));
    }

    /** 在失败后等待线性退避（attempt 为刚失败的尝试序号），不响应中断异常以外逻辑。 */
    public void pause(int attempt) {
        if (backoff.isZero()) {
            return;
        }
        long millis = backoff.toMillis() * Math.max(1, attempt);
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
