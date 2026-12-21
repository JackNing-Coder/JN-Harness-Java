package com.jn.harness.llm.auth;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 虚拟 Key 服务：签发、鉴权、停用/启用与租户模型授权映射。 */
public class VirtualKeyService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String INVALID_KEY_MESSAGE = "虚拟 Key 无效或已停用";

    private final Map<String, VirtualKey> byKeyId = new ConcurrentHashMap<>();
    private final Map<String, VirtualKey> byApiKey = new ConcurrentHashMap<>();
    private final Clock clock;

    public VirtualKeyService() {
        this(Clock.systemUTC());
    }

    public VirtualKeyService(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** 为租户签发虚拟 Key，并绑定允许访问的逻辑模型集合（可含通配符 *）。 */
    public VirtualKey issue(String tenantId, Set<String> allowedLogicalModels) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "租户标识不能为空");
        }
        if (allowedLogicalModels == null || allowedLogicalModels.isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "允许访问的逻辑模型集合不能为空");
        }
        String keyId = "vk-" + UUID.randomUUID().toString().replace("-", "");
        String apiKey = "sk-harness-" + tenantId + "-" + randomHex(12);
        VirtualKey key = new VirtualKey(keyId, tenantId, apiKey, allowedLogicalModels, true,
                Instant.ofEpochMilli(clock.millis()));
        byKeyId.put(keyId, key);
        byApiKey.put(apiKey, key);
        return key;
    }

    /** 校验虚拟 Key，失败时不泄露任何租户或模型配置信息。 */
    public VirtualKey authenticate(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new HarnessException(ErrorCode.AUTH_FAILED, INVALID_KEY_MESSAGE);
        }
        VirtualKey key = byApiKey.get(apiKey);
        if (key == null || !key.enabled()) {
            throw new HarnessException(ErrorCode.AUTH_FAILED, INVALID_KEY_MESSAGE);
        }
        return key;
    }

    public boolean disable(String keyId) {
        return toggle(keyId, false);
    }

    public boolean enable(String keyId) {
        return toggle(keyId, true);
    }

    private boolean toggle(String keyId, boolean enabled) {
        if (keyId == null || keyId.isBlank()) {
            return false;
        }
        VirtualKey updated = byKeyId.computeIfPresent(keyId, (id, key) -> key.withEnabled(enabled));
        if (updated == null) {
            return false;
        }
        byApiKey.put(updated.apiKey(), updated);
        return true;
    }

    public Optional<VirtualKey> findByKeyId(String keyId) {
        return keyId == null ? Optional.empty() : Optional.ofNullable(byKeyId.get(keyId));
    }

    public Optional<VirtualKey> findByApiKey(String apiKey) {
        return apiKey == null ? Optional.empty() : Optional.ofNullable(byApiKey.get(apiKey));
    }

    public List<VirtualKey> keysByTenant(String tenantId) {
        List<VirtualKey> result = new ArrayList<>();
        if (tenantId == null) {
            return result;
        }
        byKeyId.values().forEach(key -> {
            if (tenantId.equals(key.tenantId())) {
                result.add(key);
            }
        });
        return result;
    }

    private static String randomHex(int byteCount) {
        byte[] bytes = new byte[byteCount];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(byteCount * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
