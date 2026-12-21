package com.jn.harness.app.console;

import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.app.console.web.ConsoleServiceTokenFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 控制台服务令牌过滤器集成测试：配置了 harness.console.service-token 时，
 * 覆盖无令牌 401、错误令牌 401、正确令牌放行与 OPTIONS 预检放行，并断言响应体不回显配置值。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "harness.console.service-token=test-secret")
@ActiveProfiles("local")
@Import(ConsoleServiceTokenFilterTest.ProbeController.class)
class ConsoleServiceTokenFilterTest {

    private static final String PROBE = "/api/console/probe";

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    void missingServiceTokenReturnsUnauthorizedWithoutEchoingConfiguredValue() {
        ResponseEntity<String> response = restTemplate.exchange(PROBE, HttpMethod.GET,
                new HttpEntity<>(baseHeaders()), String.class);

        assertEquals(401, response.getStatusCode().value());
        String body = response.getBody();
        assertNotNull(body);
        assertTrue(body.contains("\"code\":40101"), "应返回统一错误码 40101: " + body);
        assertTrue(body.contains("\"errorCode\":\"AUTH_FAILED\""), "应返回 AUTH_FAILED: " + body);
        assertTrue(body.contains("\"traceId\""), "错误体应包含 traceId: " + body);
        assertFalse(body.contains("test-secret"), "响应体不应回显配置的服务令牌");
        assertNotNull(response.getHeaders().getFirst("X-Trace-Id"), "TraceFilter 应回写 X-Trace-Id");
    }

    @Test
    void wrongServiceTokenReturnsUnauthorized() {
        HttpHeaders headers = baseHeaders();
        headers.set(ConsoleServiceTokenFilter.HEADER_SERVICE_TOKEN, "wrong-secret");
        ResponseEntity<String> response = restTemplate.exchange(PROBE, HttpMethod.GET,
                new HttpEntity<>(headers), String.class);

        assertEquals(401, response.getStatusCode().value());
        String body = response.getBody();
        assertNotNull(body);
        assertTrue(body.contains("AUTH_FAILED"));
        assertFalse(body.contains("test-secret"));
        assertFalse(body.contains("wrong-secret"));
    }

    @Test
    void matchingServiceTokenPassesThroughFilter() {
        HttpHeaders headers = baseHeaders();
        headers.set(ConsoleServiceTokenFilter.HEADER_SERVICE_TOKEN, "test-secret");
        ResponseEntity<String> response = restTemplate.exchange(PROBE, HttpMethod.GET,
                new HttpEntity<>(headers), String.class);

        assertEquals(200, response.getStatusCode().value());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().contains("\"tenantId\":\"demo-tenant\""));
    }

    @Test
    void optionsPreflightIsNotBlockedByTokenFilter() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.ORIGIN, "http://localhost:5173");
        headers.set(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET");
        headers.set(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "X-Tenant-Id,X-Service-Token");
        ResponseEntity<String> response = restTemplate.exchange(PROBE, HttpMethod.OPTIONS,
                new HttpEntity<>(headers), String.class);

        assertNotEquals(401, response.getStatusCode().value(), "OPTIONS 预检不应被令牌过滤器拦截");
        String body = response.getBody();
        assertTrue(body == null || !body.contains("AUTH_FAILED"));
        assertEquals("http://localhost:5173",
                response.getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
    }

    @Test
    void unauthorizedResponseEchoesCorsForAllowedOrigin() {
        HttpHeaders headers = baseHeaders();
        headers.set(HttpHeaders.ORIGIN, "http://localhost:5173");
        ResponseEntity<String> response = restTemplate.exchange(PROBE, HttpMethod.GET,
                new HttpEntity<>(headers), String.class);

        assertEquals(401, response.getStatusCode().value());
        assertEquals("http://localhost:5173",
                response.getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
        assertTrue(response.getHeaders().getVary() != null
                && response.getHeaders().getVary().contains("Origin"), "应声明 Vary: Origin");
        assertNotNull(response.getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS));
        String body = response.getBody();
        assertNotNull(body);
        assertTrue(body.contains("AUTH_FAILED"));
    }

    @Test
    void unauthorizedResponseOmitsCorsForDisallowedOrigin() {
        HttpHeaders headers = baseHeaders();
        headers.set(HttpHeaders.ORIGIN, "http://evil.example");
        ResponseEntity<String> response = restTemplate.exchange(PROBE, HttpMethod.GET,
                new HttpEntity<>(headers), String.class);

        assertEquals(401, response.getStatusCode().value());
        assertTrue(response.getHeaders().getFirst(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN) == null,
                "非允许来源不应回写 Access-Control-Allow-Origin");
    }

    private static HttpHeaders baseHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Tenant-Id", "demo-tenant");
        return headers;
    }

    /** 测试探针控制器：解析控制台上下文并回显，不依赖具体业务域。 */
    @RestController
    static class ProbeController {

        @GetMapping(PROBE_PATH)
        Map<String, Object> probe(HttpServletRequest http) {
            ConsoleRequestContext context = ConsoleRequestContext.resolve(http);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("tenantId", context.tenantId());
            body.put("userId", context.userId());
            body.put("role", context.role().name());
            body.put("traceId", context.traceId());
            return body;
        }

        private static final String PROBE_PATH = "/api/console/probe";
    }
}
