package com.jn.harness.observability.alert;

import java.time.Clock;
import java.time.Instant;

/** 告警通知通道，默认实现将通知记录在告警对象上。 */
@FunctionalInterface
public interface NotificationChannel {

    void send(AlertRecord alert, String receiver, String message);

    /** 记录型通知通道：用于本地演示与测试。 */
    static NotificationChannel recording() {
        return recording(Clock.systemUTC());
    }

    /** 记录型通知通道（使用注入时钟）：用于本地演示与测试。 */
    static NotificationChannel recording(Clock clock) {
        Clock effective = clock == null ? Clock.systemUTC() : clock;
        return (alert, receiver, message) -> alert.addNotification(
                new AlertRecord.NotificationRecord(receiver, message, Instant.now(effective)));
    }
}
