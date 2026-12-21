package com.jn.harness.session.model;

/**
 * 会话状态：ACTIVE 活跃、COMPLETED 已完成、EXPIRED 已过期、CLOSED 已关闭、NOT_EXISTS 尚未创建。
 * COMPLETED / EXPIRED / CLOSED 为终态，终态会话不再接受新命令。
 */
public enum SessionStatus {

    ACTIVE,
    COMPLETED,
    EXPIRED,
    CLOSED,
    NOT_EXISTS;

    public boolean terminal() {
        return this == COMPLETED || this == EXPIRED || this == CLOSED;
    }
}
