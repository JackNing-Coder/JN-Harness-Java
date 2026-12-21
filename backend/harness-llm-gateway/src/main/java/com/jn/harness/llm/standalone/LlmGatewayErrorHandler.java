package com.jn.harness.llm.standalone;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;

/** 网关统一异常处理：将平台错误码映射为 OpenAI 风格的错误响应体。 */
@RestControllerAdvice
public class LlmGatewayErrorHandler {

    @ExceptionHandler(HarnessException.class)
    public ResponseEntity<Map<String, Object>> handleHarnessException(HarnessException exception) {
        ErrorCode errorCode = exception.errorCode();
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", errorCode.code());
        error.put("errorCode", errorCode.name());
        error.put("type", errorCode.name().toLowerCase());
        error.put("message", exception.getMessage() == null ? errorCode.defaultMessage() : exception.getMessage());
        if (!exception.details().isEmpty()) {
            error.put("details", exception.details());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        return ResponseEntity.status(errorCode.httpStatus()).body(body);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNoResourceFound(NoResourceFoundException exception) {
        return errorResponse(ErrorCode.NOT_FOUND, "请求路径不存在");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotSupported(HttpRequestMethodNotSupportedException exception) {
        return errorResponse(ErrorCode.METHOD_NOT_ALLOWED, "不支持的请求方法: " + exception.getMethod());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpectedException(Exception exception) {
        return errorResponse(ErrorCode.INTERNAL_ERROR, "网关内部错误");
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(ErrorCode errorCode, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", errorCode.code());
        error.put("errorCode", errorCode.name());
        error.put("type", errorCode.name().toLowerCase());
        error.put("message", message);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        return ResponseEntity.status(errorCode.httpStatus()).body(body);
    }
}
