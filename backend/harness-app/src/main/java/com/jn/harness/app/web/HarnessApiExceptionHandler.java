package com.jn.harness.app.web;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.trace.TraceContext;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingPathVariableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REST 统一异常处理：将领域异常映射为一致的错误响应体（error.code / error.errorCode / error.message /
 * error.details 与 traceId），并保持 HTTP 状态码与错误码表一致。
 */
@RestControllerAdvice
public class HarnessApiExceptionHandler {

    @ExceptionHandler(HarnessException.class)
    public ResponseEntity<Map<String, Object>> handleHarnessException(HarnessException ex) {
        ErrorCode code = ex.errorCode();
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code.code());
        error.put("errorCode", code.name());
        error.put("message", ex.getMessage() == null ? code.defaultMessage() : ex.getMessage());
        if (!ex.details().isEmpty()) {
            error.put("details", ex.details());
        }
        return ResponseEntity.status(code.httpStatus()).body(body(error));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class, MissingPathVariableException.class})
    public ResponseEntity<Map<String, Object>> handleBadRequest(Exception ex) {
        ErrorCode code = ErrorCode.VALIDATION_ERROR;
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code.code());
        error.put("errorCode", code.name());
        error.put("message", "请求参数或请求体格式不正确");
        return ResponseEntity.status(code.httpStatus()).body(body(error));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", 40500);
        error.put("errorCode", "METHOD_NOT_ALLOWED");
        error.put("message", "不支持的请求方法: " + ex.getMethod());
        return ResponseEntity.status(405).body(body(error));
    }

    private static Map<String, Object> body(Map<String, Object> error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        body.put("traceId", TraceContext.currentOrNew());
        return body;
    }
}
