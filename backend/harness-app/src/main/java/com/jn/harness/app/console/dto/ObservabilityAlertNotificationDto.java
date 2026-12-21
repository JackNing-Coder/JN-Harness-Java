package com.jn.harness.app.console.dto;

import com.jn.harness.observability.alert.AlertRecord;

/** 告警通知记录视图：接收方、消息与发送时间。 */
public record ObservabilityAlertNotificationDto(
        String receiver,
        String message,
        long sentAtMillis) {

    public static ObservabilityAlertNotificationDto from(AlertRecord.NotificationRecord record) {
        if (record == null) {
            return null;
        }
        return new ObservabilityAlertNotificationDto(
                record.receiver(),
                record.message(),
                record.sentAt() == null ? 0L : record.sentAt().toEpochMilli());
    }
}
