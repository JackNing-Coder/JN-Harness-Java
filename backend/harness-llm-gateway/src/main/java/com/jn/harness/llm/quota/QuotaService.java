package com.jn.harness.llm.quota;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 租户双维配额控制：RPM 采用 60 秒滑动窗口，月度 token 用量按 UTC 自然月累计并在跨月时清零。
 * 超限时抛出带恢复语义的明确错误（RATE_LIMITED / QUOTA_EXCEEDED）。
 */
public class QuotaService {

    public static final long WINDOW_MILLIS = 60_000L;

    private static final class TenantQuota {
        private final Deque<Long> requestTimestamps = new ArrayDeque<>();
        private String monthKey;
        private long usedTokens;
    }

    private final Map<String, TenantQuota> states = new ConcurrentHashMap<>();
    private final Clock clock;
    private volatile QuotaPolicy policy;

    public QuotaService() {
        this(QuotaPolicy.DEFAULT, Clock.systemUTC());
    }

    public QuotaService(Clock clock) {
        this(QuotaPolicy.DEFAULT, clock);
    }

    public QuotaService(QuotaPolicy policy, Clock clock) {
        this.policy = policy == null ? QuotaPolicy.DEFAULT : policy;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public void setPolicy(QuotaPolicy policy) {
        if (policy != null) {
            this.policy = policy;
        }
    }

    public QuotaPolicy policy() {
        return policy;
    }

    /** 预检配额：月度 token 已耗尽或滑动窗口内请求数超限时拒绝，否则登记本次请求。 */
    public void acquire(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "租户标识不能为空");
        }
        long now = clock.millis();
        QuotaPolicy current = policy;
        TenantQuota quota = states.computeIfAbsent(tenantId, k -> new TenantQuota());
        synchronized (quota) {
            String monthKey = monthKey(now);
            if (!monthKey.equals(quota.monthKey)) {
                quota.monthKey = monthKey;
                quota.usedTokens = 0L;
            }
            if (current.monthlyTokens() > 0 && quota.usedTokens >= current.monthlyTokens()) {
                Instant resetAt = YearMonth.from(Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC))
                        .plusMonths(1).atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
                throw new HarnessException(ErrorCode.QUOTA_EXCEEDED, "租户月度 token 配额已耗尽",
                        Map.<String, Object>of(
                                "monthlyLimit", current.monthlyTokens(),
                                "usedTokens", quota.usedTokens,
                                "resetAt", resetAt.toString()));
            }
            long windowStart = now - WINDOW_MILLIS;
            while (!quota.requestTimestamps.isEmpty() && quota.requestTimestamps.peekFirst() <= windowStart) {
                quota.requestTimestamps.pollFirst();
            }
            if (current.rpm() > 0 && quota.requestTimestamps.size() >= current.rpm()) {
                long earliest = quota.requestTimestamps.peekFirst();
                long retryAfterMs = Math.max(1L, earliest + WINDOW_MILLIS - now);
                throw new HarnessException(ErrorCode.RATE_LIMITED, "租户请求频率超过 RPM 配额",
                        Map.<String, Object>of(
                                "rpmLimit", current.rpm(),
                                "retryAfterMs", retryAfterMs,
                                "windowMillis", WINDOW_MILLIS));
            }
            quota.requestTimestamps.addLast(now);
        }
    }

    /** 记录本次调用消耗的 token 数，计入当月累计。 */
    public void recordTokens(String tenantId, long tokens) {
        if (tenantId == null || tenantId.isBlank() || tokens <= 0) {
            return;
        }
        long now = clock.millis();
        TenantQuota quota = states.computeIfAbsent(tenantId, k -> new TenantQuota());
        synchronized (quota) {
            String monthKey = monthKey(now);
            if (!monthKey.equals(quota.monthKey)) {
                quota.monthKey = monthKey;
                quota.usedTokens = 0L;
            }
            quota.usedTokens += tokens;
        }
    }

    /**
     * 读取当前 60 秒滑动窗口内已登记的请求数；只读，不清理过期时间戳也不登记新请求。
     */
    public long rpmUsed(String tenantId) {
        if (tenantId == null) {
            return 0L;
        }
        TenantQuota quota = states.get(tenantId);
        if (quota == null) {
            return 0L;
        }
        long windowStart = clock.millis() - WINDOW_MILLIS;
        synchronized (quota) {
            long count = 0L;
            for (Long timestamp : quota.requestTimestamps) {
                if (timestamp > windowStart) {
                    count++;
                }
            }
            return count;
        }
    }

    /** 读取当前 60 秒滑动窗口内剩余可用请求数；配额未限制（rpm<=0）时返回 0。 */
    public long rpmRemaining(String tenantId) {
        QuotaPolicy current = policy;
        if (current.rpm() <= 0) {
            return 0L;
        }
        return Math.max(0L, current.rpm() - rpmUsed(tenantId));
    }

    /** 当前 UTC 自然月已消耗 token 数。 */
    public long usedTokens(String tenantId) {
        if (tenantId == null) {
            return 0L;
        }
        TenantQuota quota = states.get(tenantId);
        if (quota == null) {
            return 0L;
        }
        synchronized (quota) {
            if (!monthKey(clock.millis()).equals(quota.monthKey)) {
                return 0L;
            }
            return quota.usedTokens;
        }
    }

    private static String monthKey(long millis) {
        return YearMonth.from(Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC)).toString();
    }
}
