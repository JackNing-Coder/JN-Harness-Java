package com.jn.harness.common.util;

import java.util.Arrays;

/** 幂等键工具：由业务要素确定性生成幂等键，用于命令去重、凭据绑定与重放防护。 */
public final class IdempotencyKeys {

    private IdempotencyKeys() {
    }

    public static String of(String... parts) {
        if (parts == null || parts.length == 0) {
            throw new IllegalArgumentException("幂等键要素不能为空");
        }
        String joined = String.join("\u001f", Arrays.stream(parts)
                .map(p -> p == null ? "" : p)
                .toList());
        return HashUtils.sha256Hex(joined);
    }

    public static String command(String tenantId, String sessionId, String commandId) {
        return of("command", tenantId, sessionId, commandId);
    }
}
