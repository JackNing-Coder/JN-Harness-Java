package com.jn.harness.protocol.mcp;

import com.jn.harness.common.error.ErrorCode;

/** MCP JSON-RPC 标准错误码与平台错误码映射。 */
public final class McpErrorCodes {

    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;

    public static final int SERVER_ERROR = -32000;
    public static final int FORBIDDEN = -32001;
    public static final int TOOL_L3_FORBIDDEN = -32003;
    public static final int TOOL_NOT_REGISTERED = -32004;
    public static final int TOOL_DISABLED = -32005;
    public static final int APPROVAL_REQUIRED = -32006;
    public static final int APPROVAL_REJECTED = -32007;
    public static final int TIMEOUT = -32008;
    public static final int CANCELLED = -32009;

    private McpErrorCodes() {
    }

    public static int fromErrorCode(ErrorCode code) {
        if (code == null) {
            return INTERNAL_ERROR;
        }
        return switch (code) {
            case FORBIDDEN, TOOL_REJECTED, AUTH_FAILED, SANDBOX_VIOLATION -> FORBIDDEN;
            case VALIDATION_ERROR -> INVALID_PARAMS;
            case TOOL_L3_FORBIDDEN -> TOOL_L3_FORBIDDEN;
            case TOOL_NOT_REGISTERED, NOT_FOUND -> TOOL_NOT_REGISTERED;
            case TOOL_DISABLED -> TOOL_DISABLED;
            case APPROVAL_REQUIRED -> APPROVAL_REQUIRED;
            case APPROVAL_REJECTED, APPROVAL_TIMEOUT -> APPROVAL_REJECTED;
            case TIMEOUT -> TIMEOUT;
            case CANCELLED -> CANCELLED;
            case PROTOCOL_ERROR -> SERVER_ERROR;
            default -> INTERNAL_ERROR;
        };
    }
}
