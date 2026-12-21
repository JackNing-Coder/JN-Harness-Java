package com.jn.harness.common.error;

import java.util.Map;
import java.util.Optional;

/** 携带统一错误码的业务异常。 */
public class HarnessException extends RuntimeException {

    private final ErrorCode errorCode;
    private final Map<String, Object> details;

    public HarnessException(ErrorCode errorCode) {
        this(errorCode, errorCode.defaultMessage(), Map.of());
    }

    public HarnessException(ErrorCode errorCode, String message) {
        this(errorCode, message, Map.of());
    }

    public HarnessException(ErrorCode errorCode, String message, Map<String, Object> details) {
        super(message);
        this.errorCode = errorCode;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    public ErrorCode errorCode() {
        return errorCode;
    }

    public Map<String, Object> details() {
        return details;
    }

    public Optional<Object> detail(String key) {
        return Optional.ofNullable(details.get(key));
    }
}
