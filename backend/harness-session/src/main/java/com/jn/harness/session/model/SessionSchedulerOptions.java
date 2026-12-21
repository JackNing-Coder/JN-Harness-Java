package com.jn.harness.session.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Duration;
import java.util.Map;

/** 会话调度器选项：空闲过期、租约、心跳与并发限流阈值。 */
public record SessionSchedulerOptions(
        Duration idleTtl,
        Duration leaseTtl,
        Duration heartbeatInterval,
        Duration heartbeatTimeout,
        int maxConcurrentSessions,
        int maxRunningPerTenant,
        int maxQueuedCommandsPerSession) {

    public static final Duration DEFAULT_IDLE_TTL = Duration.ofMinutes(30);
    public static final Duration DEFAULT_LEASE_TTL = Duration.ofSeconds(30);
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(5);
    public static final Duration DEFAULT_HEARTBEAT_TIMEOUT = Duration.ofSeconds(15);
    public static final int DEFAULT_MAX_CONCURRENT_SESSIONS = 16;
    public static final int DEFAULT_MAX_RUNNING_PER_TENANT = 8;
    public static final int DEFAULT_MAX_QUEUED_COMMANDS_PER_SESSION = 100;

    public SessionSchedulerOptions {
        if (idleTtl == null || idleTtl.isZero() || idleTtl.isNegative()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "会话空闲过期时间必须为正",
                    Map.<String, Object>of("field", "idleTtl"));
        }
        if (leaseTtl == null || leaseTtl.isZero() || leaseTtl.isNegative()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "会话租约时间必须为正",
                    Map.<String, Object>of("field", "leaseTtl"));
        }
        if (heartbeatInterval == null || heartbeatInterval.isZero() || heartbeatInterval.isNegative()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "心跳间隔必须为正",
                    Map.<String, Object>of("field", "heartbeatInterval"));
        }
        if (heartbeatTimeout == null || heartbeatTimeout.isZero() || heartbeatTimeout.isNegative()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "心跳超时阈值必须为正",
                    Map.<String, Object>of("field", "heartbeatTimeout"));
        }
        if (maxConcurrentSessions <= 0) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "最大并发会话数必须为正",
                    Map.<String, Object>of("field", "maxConcurrentSessions"));
        }
        if (maxRunningPerTenant <= 0) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "租户并发会话配额必须为正",
                    Map.<String, Object>of("field", "maxRunningPerTenant"));
        }
        if (maxQueuedCommandsPerSession <= 0) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "单会话队列容量必须为正",
                    Map.<String, Object>of("field", "maxQueuedCommandsPerSession"));
        }
    }

    public static SessionSchedulerOptions defaults() {
        return new SessionSchedulerOptions(DEFAULT_IDLE_TTL, DEFAULT_LEASE_TTL, DEFAULT_HEARTBEAT_INTERVAL,
                DEFAULT_HEARTBEAT_TIMEOUT, DEFAULT_MAX_CONCURRENT_SESSIONS, DEFAULT_MAX_RUNNING_PER_TENANT,
                DEFAULT_MAX_QUEUED_COMMANDS_PER_SESSION);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private Duration idleTtl = DEFAULT_IDLE_TTL;
        private Duration leaseTtl = DEFAULT_LEASE_TTL;
        private Duration heartbeatInterval = DEFAULT_HEARTBEAT_INTERVAL;
        private Duration heartbeatTimeout = DEFAULT_HEARTBEAT_TIMEOUT;
        private int maxConcurrentSessions = DEFAULT_MAX_CONCURRENT_SESSIONS;
        private int maxRunningPerTenant = DEFAULT_MAX_RUNNING_PER_TENANT;
        private int maxQueuedCommandsPerSession = DEFAULT_MAX_QUEUED_COMMANDS_PER_SESSION;

        public Builder idleTtl(Duration value) { this.idleTtl = value; return this; }
        public Builder leaseTtl(Duration value) { this.leaseTtl = value; return this; }
        public Builder heartbeatInterval(Duration value) { this.heartbeatInterval = value; return this; }
        public Builder heartbeatTimeout(Duration value) { this.heartbeatTimeout = value; return this; }
        public Builder maxConcurrentSessions(int value) { this.maxConcurrentSessions = value; return this; }
        public Builder maxRunningPerTenant(int value) { this.maxRunningPerTenant = value; return this; }
        public Builder maxQueuedCommandsPerSession(int value) { this.maxQueuedCommandsPerSession = value; return this; }

        public SessionSchedulerOptions build() {
            return new SessionSchedulerOptions(idleTtl, leaseTtl, heartbeatInterval, heartbeatTimeout,
                    maxConcurrentSessions, maxRunningPerTenant, maxQueuedCommandsPerSession);
        }
    }
}
