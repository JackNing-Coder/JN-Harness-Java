package com.jn.harness.common.error;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 平台统一错误码，所有模块对外错误均映射到此枚举。 */
public enum ErrorCode {

    VALIDATION_ERROR(40001, 400, "请求参数校验失败", false),
    PROTOCOL_ERROR(40002, 400, "协议消息格式非法", false),
    AUTH_FAILED(40101, 401, "鉴权失败", false),
    CREDENTIAL_INVALID(40102, 401, "执行凭据无效", false),
    CREDENTIAL_EXPIRED(40103, 401, "执行凭据已过期", false),
    CREDENTIAL_MISMATCH(40104, 401, "执行凭据与调用不匹配", false),
    CREDENTIAL_REPLAYED(40105, 401, "执行凭据已被核销，禁止重放", false),
    FORBIDDEN(40301, 403, "权限不足", false),
    TOOL_REJECTED(40304, 403, "工具调用被治理规则拒绝", false),
    TOOL_L3_FORBIDDEN(40303, 403, "L3 高危工具禁止执行", false),
    APPROVAL_REJECTED(40305, 403, "人工审批未通过", false),
    SANDBOX_VIOLATION(40306, 403, "沙箱越权访问被阻止", false),
    NOT_FOUND(40400, 404, "资源不存在", false),
    METHOD_NOT_ALLOWED(40500, 405, "不支持的请求方法", false),
    TOOL_NOT_REGISTERED(40401, 404, "工具未注册", false),
    TOOL_DISABLED(40402, 404, "工具已停用", false),
    TIMEOUT(40801, 408, "调用超时", true),
    APPROVAL_TIMEOUT(40802, 408, "人工审批超时", false),
    SANDBOX_TIMEOUT(40803, 408, "沙箱执行超时", false),
    CONFLICT(40900, 409, "资源状态冲突", false),
    APPROVAL_REQUIRED(40901, 409, "需要人工审批", false),
    SESSION_FINISHED(40902, 409, "会话已结束，不再接受新命令", false),
    SESSION_EXPIRED(40903, 409, "会话已过期", false),
    INVALID_STATE_TRANSITION(40904, 409, "非法状态迁移", false),
    HIT_MAX_ITERATIONS(42201, 422, "达到最大迭代次数", false),
    BUDGET_EXHAUSTED(42904, 429, "任务预算已耗尽", false),
    RATE_LIMITED(42901, 429, "请求过于频繁", true),
    QUOTA_EXCEEDED(42902, 429, "配额已耗尽", false),
    SANDBOX_RESOURCE_EXCEEDED(42905, 429, "沙箱资源超限", false),
    OVERLOADED(42903, 503, "系统过载，请稍后重试", true),
    CANCELLED(49901, 499, "执行已取消", false),

    INTERNAL_ERROR(50000, 500, "内部错误", false),
    INGESTION_FAILED(50002, 500, "知识入库失败", true),
    MODEL_UPSTREAM_ERROR(50201, 502, "模型上游服务异常", true),
    MODEL_CIRCUIT_OPEN(50301, 503, "模型熔断开启", true);

    private static final Map<Integer, ErrorCode> BY_CODE =
            Arrays.stream(values()).collect(Collectors.toMap(ErrorCode::code, Function.identity()));

    private final int code;
    private final int httpStatus;
    private final String defaultMessage;
    private final boolean retryable;

    ErrorCode(int code, int httpStatus, String defaultMessage, boolean retryable) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
        this.retryable = retryable;
    }

    public int code() { return code; }
    public int httpStatus() { return httpStatus; }
    public String defaultMessage() { return defaultMessage; }
    public boolean retryable() { return retryable; }

    public static Optional<ErrorCode> fromCode(int code) {
        return Optional.ofNullable(BY_CODE.get(code));
    }
}
