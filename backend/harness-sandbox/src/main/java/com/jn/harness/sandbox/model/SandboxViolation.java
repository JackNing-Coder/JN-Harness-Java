package com.jn.harness.sandbox.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Map;

/** 沙箱策略越权记录：类型（network_access/restricted_path/process_execution/sensitive_access）与明细。 */
public record SandboxViolation(String type, String detail) {

    public static final String TYPE_NETWORK_ACCESS = "network_access";
    public static final String TYPE_RESTRICTED_PATH = "restricted_path";
    public static final String TYPE_PROCESS_EXECUTION = "process_execution";
    public static final String TYPE_SENSITIVE_ACCESS = "sensitive_access";

    public SandboxViolation {
        if (type == null || type.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "越权类型不能为空",
                    Map.<String, Object>of("field", "type"));
        }
        if (detail == null || detail.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "越权明细不能为空",
                    Map.<String, Object>of("field", "detail"));
        }
    }
}
