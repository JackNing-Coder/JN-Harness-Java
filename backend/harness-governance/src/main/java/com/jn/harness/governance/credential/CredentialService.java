package com.jn.harness.governance.credential;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.HashUtils;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.governance.model.Subject;
import com.jn.harness.governance.model.ToolObject;
import com.jn.harness.infra.port.AtomicStore;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 一次性短时执行凭据服务：签发有效期不超过 90 秒的 HMAC 凭据，绑定受众（aud）、trace_id、
 * 工具标识与参数摘要；核销时通过原子存储防止重放与并发重复消费。
 */
public class CredentialService {

    public static final String PREFIX = "cred.v1.";
    public static final Duration MAX_TTL = Duration.ofSeconds(90);
    public static final String DEFAULT_SECRET = "jn-harness-credential-secret-v1";

    private final AtomicStore store;
    private final byte[] secret;
    private final Clock clock;

    public CredentialService(AtomicStore store) {
        this(store, DEFAULT_SECRET, Clock.systemUTC());
    }

    public CredentialService(AtomicStore store, String secret) {
        this(store, secret, Clock.systemUTC());
    }

    public CredentialService(AtomicStore store, String secret, Clock clock) {
        this.store = store;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.clock = clock;
    }

    public IssuedCredential issue(Subject subject, ToolObject object, String traceId, String executionId) {
        return issue(subject, object, traceId, executionId, MAX_TTL);
    }

    public IssuedCredential issue(Subject subject, ToolObject object, String traceId, String executionId, Duration ttl) {
        if (subject == null || object == null || object.toolId() == null || object.toolId().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "凭据签发缺少主体或工具");
        }
        Duration requested = ttl == null || ttl.isNegative() || ttl.isZero() ? MAX_TTL : ttl;
        Duration effective = requested.compareTo(MAX_TTL) > 0 ? MAX_TTL : requested;
        Instant now = Instant.now(clock);
        Instant expiresAt = now.plus(effective);
        String audience = audience(subject);
        String paramsDigest = paramsDigest(object.params());
        String jti = "jti-" + UUID.randomUUID();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jti", jti);
        payload.put("aud", audience);
        payload.put("tenant_id", subject.tenantId());
        payload.put("user_id", subject.userId());
        payload.put("agent_id", subject.agentId());
        payload.put("tool_id", object.toolId());
        payload.put("trace_id", traceId);
        payload.put("execution_id", executionId);
        payload.put("chain_id", subject.chainId());
        payload.put("depth", subject.depth());
        payload.put("params_digest", paramsDigest);
        payload.put("issued_at", now.toEpochMilli());
        payload.put("expires_at", expiresAt.toEpochMilli());

        String payloadB64 = HashUtils.base64UrlEncode(JsonUtils.canonicalJson(payload));
        String signature = HashUtils.hmacSha256Base64(payloadB64, secret);
        String token = PREFIX + payloadB64 + "." + signature;
        return new IssuedCredential(token, jti, audience, object.toolId(), traceId, paramsDigest, now, expiresAt);
    }

    /**
     * 核销凭据：校验签名、有效期、受众、trace_id、工具与参数摘要，成功后原子标记 jti 为已使用。
     */
    public CredentialClaims consume(String token, String expectedAudience, String expectedToolId,
                                    String expectedTraceId, Map<String, Object> expectedParams) {
        if (token == null || !token.startsWith(PREFIX)) {
            throw new HarnessException(ErrorCode.CREDENTIAL_INVALID, "凭据格式无效");
        }
        String rest = token.substring(PREFIX.length());
        int dot = rest.lastIndexOf('.');
        if (dot <= 0 || dot == rest.length() - 1) {
            throw new HarnessException(ErrorCode.CREDENTIAL_INVALID, "凭据格式无效");
        }
        String payloadB64 = rest.substring(0, dot);
        String signature = rest.substring(dot + 1);
        String expectedSignature = HashUtils.hmacSha256Base64(payloadB64, secret);
        if (!HashUtils.constantTimeEquals(expectedSignature, signature)) {
            throw new HarnessException(ErrorCode.CREDENTIAL_INVALID, "凭据签名校验失败");
        }
        Map<String, Object> payload;
        try {
            payload = JsonUtils.toMap(HashUtils.base64UrlDecode(payloadB64));
        } catch (RuntimeException ex) {
            throw new HarnessException(ErrorCode.CREDENTIAL_INVALID, "凭据内容无法解析");
        }
        String jti = str(payload, "jti");
        String audience = str(payload, "aud");
        String toolId = str(payload, "tool_id");
        String traceId = str(payload, "trace_id");
        String paramsDigest = str(payload, "params_digest");
        long expiresAtMillis = num(payload, "expires_at");
        Instant now = Instant.now(clock);
        if (now.toEpochMilli() >= expiresAtMillis) {
            throw new HarnessException(ErrorCode.CREDENTIAL_EXPIRED, "凭据已过期");
        }
        if (!equalsSafe(expectedAudience, audience) || !equalsSafe(expectedToolId, toolId)) {
            throw new HarnessException(ErrorCode.CREDENTIAL_MISMATCH, "凭据与受众或目标工具不匹配");
        }
        if (!equalsSafe(expectedTraceId, traceId)) {
            throw new HarnessException(ErrorCode.CREDENTIAL_MISMATCH, "凭据与 trace_id 不匹配");
        }
        String expectedDigest = paramsDigest(expectedParams);
        if (!HashUtils.constantTimeEquals(expectedDigest, paramsDigest)) {
            throw new HarnessException(ErrorCode.CREDENTIAL_MISMATCH, "凭据与参数摘要不匹配，疑似篡改参数重放");
        }
        long remainMillis = Math.max(1, expiresAtMillis - now.toEpochMilli());
        boolean firstUse = store.setIfAbsent("cred:jti:" + jti, Duration.ofMillis(remainMillis));
        if (!firstUse) {
            throw new HarnessException(ErrorCode.CREDENTIAL_REPLAYED, "凭据已被核销，禁止重放");
        }
        return new CredentialClaims(
                jti, str(payload, "tenant_id"), str(payload, "user_id"), str(payload, "agent_id"),
                toolId, traceId, str(payload, "execution_id"), str(payload, "chain_id"),
                (int) num(payload, "depth"), audience, paramsDigest,
                Instant.ofEpochMilli(num(payload, "issued_at")), Instant.ofEpochMilli(expiresAtMillis));
    }

    public static String audience(Subject subject) {
        return subject.tenantId() + ":" + subject.agentId();
    }

    public static String paramsDigest(Map<String, Object> params) {
        return HashUtils.sha256Hex(JsonUtils.canonicalJson(params == null ? Map.of() : params));
    }

    private static String str(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private static long num(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value instanceof Number n) {
            return n.longValue();
        }
        return value == null ? 0 : Long.parseLong(String.valueOf(value));
    }

    private static boolean equalsSafe(String expected, String actual) {
        if (expected == null) {
            return true;
        }
        return expected.equals(actual);
    }
}
