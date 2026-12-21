package com.jn.harness.app.console.dto;

import java.time.Instant;

/** 平台默认调用模式视图：mode 为 stub 或 openai-compatible，包含所选远端配置名称与更新时间。 */
public record LlmModeDto(
        String mode,
        String platformModelConfigId,
        String platformModelConfigName,
        Instant updatedAt) {
}
