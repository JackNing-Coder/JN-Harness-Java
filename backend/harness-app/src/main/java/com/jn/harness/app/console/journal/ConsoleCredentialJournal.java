package com.jn.harness.app.console.journal;

import com.jn.harness.common.util.HashUtils;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 一次性凭据元数据日志：仅保存掩码 token（前 12 位 + ***）与元数据快照，
 * 明文 token 只出现在签发响应中一次；核销时通过 token 摘要定位日志并更新状态。
 */
@Component
public class ConsoleCredentialJournal {

    public static final String STATUS_ISSUED = "ISSUED";
    public static final String STATUS_CONSUMED = "CONSUMED";
    private static final int MASK_PREFIX_LENGTH = 12;

    private final ConcurrentHashMap<String, Map<String, CredentialRecord>> byTenant = new ConcurrentHashMap<>();

    /**
     * 记录一次凭据签发元数据。token 仅用于生成掩码与摘要，不会被保存。
     */
    public CredentialRecord record(String credentialId, String tenantId, String toolId, String executionId,
                                   String traceId, SubjectSnapshot subject, Map<String, Object> params,
                                   String paramsDigest, String token, Instant issuedAt, Instant expiresAt) {
        if (credentialId == null || credentialId.isBlank() || tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("凭据元数据缺少标识或租户");
        }
        CredentialRecord record = new CredentialRecord(
                credentialId,
                tenantId,
                toolId,
                executionId,
                traceId,
                subject,
                params,
                paramsDigest,
                maskToken(token),
                token == null ? null : HashUtils.sha256Hex(token),
                issuedAt,
                expiresAt,
                STATUS_ISSUED,
                null);
        Map<String, CredentialRecord> tenantEntries =
                byTenant.computeIfAbsent(tenantId, key -> new LinkedHashMap<>());
        synchronized (tenantEntries) {
            tenantEntries.put(credentialId, record);
        }
        return record;
    }

    /** 按租户列出凭据元数据（最新在前），仅包含掩码 token。 */
    public List<CredentialRecord> listForTenant(String tenantId) {
        if (tenantId == null) {
            return List.of();
        }
        Map<String, CredentialRecord> tenantEntries = byTenant.get(tenantId);
        if (tenantEntries == null) {
            return List.of();
        }
        synchronized (tenantEntries) {
            List<CredentialRecord> result = new ArrayList<>(tenantEntries.values());
            Collections.reverse(result);
            return List.copyOf(result);
        }
    }

    /** 按租户与凭据标识查询元数据，其他租户不可见。 */
    public Optional<CredentialRecord> find(String tenantId, String credentialId) {
        if (tenantId == null || credentialId == null) {
            return Optional.empty();
        }
        Map<String, CredentialRecord> tenantEntries = byTenant.get(tenantId);
        if (tenantEntries == null) {
            return Optional.empty();
        }
        synchronized (tenantEntries) {
            return Optional.ofNullable(tenantEntries.get(credentialId));
        }
    }

    /** 按租户与 token 摘要定位元数据，用于核销时重建主体快照。 */
    public Optional<CredentialRecord> findByTokenDigest(String tenantId, String tokenDigest) {
        if (tenantId == null || tokenDigest == null) {
            return Optional.empty();
        }
        Map<String, CredentialRecord> tenantEntries = byTenant.get(tenantId);
        if (tenantEntries == null) {
            return Optional.empty();
        }
        synchronized (tenantEntries) {
            for (CredentialRecord record : tenantEntries.values()) {
                if (tokenDigest.equals(record.tokenDigest())) {
                    return Optional.of(record);
                }
            }
        }
        return Optional.empty();
    }

    /** 标记凭据已核销；不存在或不属于该租户时返回空。 */
    public Optional<CredentialRecord> markConsumed(String tenantId, String credentialId, Instant consumedAt) {
        if (tenantId == null || credentialId == null) {
            return Optional.empty();
        }
        Map<String, CredentialRecord> tenantEntries = byTenant.get(tenantId);
        if (tenantEntries == null) {
            return Optional.empty();
        }
        synchronized (tenantEntries) {
            CredentialRecord existing = tenantEntries.get(credentialId);
            if (existing == null) {
                return Optional.empty();
            }
            CredentialRecord updated = new CredentialRecord(
                    existing.credentialId(),
                    existing.tenantId(),
                    existing.toolId(),
                    existing.executionId(),
                    existing.traceId(),
                    existing.subject(),
                    existing.params(),
                    existing.paramsDigest(),
                    existing.maskedToken(),
                    existing.tokenDigest(),
                    existing.issuedAt(),
                    existing.expiresAt(),
                    STATUS_CONSUMED,
                    consumedAt == null ? Instant.now() : consumedAt);
            tenantEntries.put(credentialId, updated);
            return Optional.of(updated);
        }
    }

    public int countForTenant(String tenantId) {
        if (tenantId == null) {
            return 0;
        }
        Map<String, CredentialRecord> tenantEntries = byTenant.get(tenantId);
        if (tenantEntries == null) {
            return 0;
        }
        synchronized (tenantEntries) {
            return tenantEntries.size();
        }
    }

    public int countAll() {
        int total = 0;
        for (Map<String, CredentialRecord> tenantEntries : byTenant.values()) {
            synchronized (tenantEntries) {
                total += tenantEntries.size();
            }
        }
        return total;
    }

    /** 掩码 token：仅保留前 12 位并追加 ***，过短时整体掩码。 */
    public static String maskToken(String token) {
        if (token == null || token.isBlank()) {
            return "***";
        }
        return token.length() <= MASK_PREFIX_LENGTH ? "***" : token.substring(0, MASK_PREFIX_LENGTH) + "***";
    }

    /** 凭据元数据记录：掩码 token 与内部摘要可定位记录，不保存明文。 */
    public record CredentialRecord(
            String credentialId,
            String tenantId,
            String toolId,
            String executionId,
            String traceId,
            SubjectSnapshot subject,
            Map<String, Object> params,
            String paramsDigest,
            String maskedToken,
            String tokenDigest,
            Instant issuedAt,
            Instant expiresAt,
            String status,
            Instant consumedAt) {

        public CredentialRecord {
            params = params == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(params));
        }

        public String audience() {
            return subject == null ? null : subject.tenantId() + ":" + subject.agentId();
        }
    }
}
