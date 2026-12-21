package com.jn.harness.app.console.service;

import java.time.Instant;

/** 平台默认调用模式持久化记录：mode 为 stub 或 openai-compatible，platformModelConfigId 可空。 */
public record LlmModeState(
        String mode,
        String platformModelConfigId,
        Instant updatedAt) {
}
