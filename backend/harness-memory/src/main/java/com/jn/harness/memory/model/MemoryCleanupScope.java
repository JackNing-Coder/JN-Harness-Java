package com.jn.harness.memory.model;

/** 记忆清理范围：按租户清理全部记忆与缓存，或仅清理指定会话。 */
public enum MemoryCleanupScope {
    TENANT,
    SESSION
}
