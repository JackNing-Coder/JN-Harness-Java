package com.jn.harness.memory.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.model.MemoryStatus;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.model.MemoryWriteRequest;
import com.jn.harness.memory.port.MemoryStorePort;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 分层记忆服务：维护 L0/L1/L2/L3 四层记忆的写入、定位查询与失效标记。
 * L1 日速记默认保留 7 天（过期时间在写入时固化），其他层不过期；
 * 显式 memory_add 写入必须通过租户、业务域、类型与密级校验。
 */
public class MemoryService {

    public static final Duration DEFAULT_L1_RETENTION = Duration.ofDays(7);
    public static final String DEFAULT_DOMAIN = "general";

    private final MemoryStorePort store;
    private final Clock clock;
    private final Duration l1Retention;

    public MemoryService(MemoryStorePort store) {
        this(store, Clock.systemUTC(), DEFAULT_L1_RETENTION);
    }

    public MemoryService(MemoryStorePort store, Clock clock) {
        this(store, clock, DEFAULT_L1_RETENTION);
    }

    public MemoryService(MemoryStorePort store, Clock clock, Duration l1Retention) {
        if (store == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆存储端口不能为空");
        }
        this.store = store;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.l1Retention = l1Retention == null || l1Retention.isNegative() || l1Retention.isZero()
                ? DEFAULT_L1_RETENTION : l1Retention;
    }

    public MemoryStorePort store() {
        return store;
    }

    public Clock clock() {
        return clock;
    }

    public Duration l1Retention() {
        return l1Retention;
    }

    /** L0 原始会话 Checkpoint：绑定租户与会话，不过期。 */
    public MemoryRecord saveCheckpoint(String tenantId, String sessionId, String domain, String content,
                                       Map<String, Object> metadata) {
        requireText(tenantId, "tenantId", "租户标识不能为空");
        requireText(sessionId, "sessionId", "会话标识不能为空");
        requireText(content, "content", "会话 Checkpoint 内容不能为空");
        Instant now = clock.instant();
        MemoryRecord record = MemoryRecord.builder()
                .memoryId(newId(MemoryLayer.L0)).tenantId(tenantId).sessionId(sessionId)
                .domain(normalizeDomain(domain)).layer(MemoryLayer.L0).type(MemoryType.CONVERSATION_CHECKPOINT)
                .classification(MemoryClassification.INTERNAL).content(content).source("session_checkpoint")
                .sourceSessionId(sessionId).confidence(1.0d).status(MemoryStatus.ACTIVE)
                .createdAt(now).updatedAt(now).metadata(metadata).build();
        store.save(record);
        return record;
    }

    /** L1 日速记：默认保留 7 天（expiresAt = createdAt + retention），记录来源会话标识。 */
    public MemoryRecord appendDailyNote(String tenantId, String sessionId, String domain, String content,
                                        String source, String sourceSessionId, Map<String, Object> metadata) {
        requireText(tenantId, "tenantId", "租户标识不能为空");
        requireText(sessionId, "sessionId", "会话标识不能为空");
        requireText(content, "content", "日速记内容不能为空");
        Instant now = clock.instant();
        MemoryRecord record = MemoryRecord.builder()
                .memoryId(newId(MemoryLayer.L1)).tenantId(tenantId).sessionId(sessionId)
                .domain(normalizeDomain(domain)).layer(MemoryLayer.L1).type(MemoryType.DAILY_NOTE)
                .classification(MemoryClassification.INTERNAL).content(content)
                .source(source == null || source.isBlank() ? "daily_note" : source)
                .sourceSessionId(sourceSessionId == null || sourceSessionId.isBlank() ? sessionId : sourceSessionId)
                .confidence(0.7d).status(MemoryStatus.ACTIVE)
                .createdAt(now).updatedAt(now).expiresAt(now.plus(l1Retention)).metadata(metadata).build();
        store.save(record);
        return record;
    }

    /** 显式 memory_add 写入 L2 原子记忆：强校验租户、业务域、类型、密级与内容。 */
    public MemoryRecord saveAtomic(MemoryWriteRequest request) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "memory_add 写入请求不能为空");
        }
        requireText(request.tenantId(), "tenantId", "memory_add 缺少租户标识");
        requireText(request.domain(), "domain", "memory_add 缺少业务域");
        requireText(request.content(), "content", "memory_add 缺少记忆内容");
        if (request.type() == null || (request.type() instanceof String text && text.isBlank())) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "memory_add 缺少记忆类型",
                    Map.<String, Object>of("field", "type"));
        }
        MemoryType type = MemoryType.parseStrict(request.type(), "type");
        if (!type.atomic()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                    "显式 memory_add 仅允许写入 L2 原子记忆类型，实际为: " + type,
                    Map.<String, Object>of("field", "type", "layer", type.layer().name()));
        }
        if (request.classification() == null
                || (request.classification() instanceof String text && text.isBlank())) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "memory_add 缺少记忆密级",
                    Map.<String, Object>of("field", "classification"));
        }
        MemoryClassification classification = MemoryClassification.parseStrict(request.classification(),
                "classification");
        Instant now = clock.instant();
        MemoryRecord record = MemoryRecord.builder()
                .memoryId(newId(MemoryLayer.L2)).tenantId(request.tenantId().trim())
                .sessionId(request.sessionId()).domain(request.domain().trim())
                .layer(MemoryLayer.L2).type(type).classification(classification)
                .content(request.content()).source(request.source() == null || request.source().isBlank()
                        ? "memory_add" : request.source())
                .confidence(request.confidence() <= 0d ? 0.8d : request.confidence())
                .status(MemoryStatus.ACTIVE).createdAt(now).updatedAt(now).metadata(request.metadata()).build();
        store.save(record);
        return record;
    }

    /** L3 画像/场景文档：租户级画像，不过期。 */
    public MemoryRecord saveProfile(String tenantId, String sessionId, String domain, String content,
                                    MemoryClassification classification, MemoryType type,
                                    Map<String, Object> metadata) {
        requireText(tenantId, "tenantId", "租户标识不能为空");
        requireText(content, "content", "画像内容不能为空");
        MemoryType effectiveType = type == null ? MemoryType.PROFILE : type;
        if (effectiveType.layer() != MemoryLayer.L3) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "画像写入要求 L3 类型，实际为: " + effectiveType,
                    Map.<String, Object>of("field", "type"));
        }
        Instant now = clock.instant();
        MemoryRecord record = MemoryRecord.builder()
                .memoryId(newId(MemoryLayer.L3)).tenantId(tenantId).sessionId(sessionId)
                .domain(normalizeDomain(domain)).layer(MemoryLayer.L3).type(effectiveType)
                .classification(classification == null ? MemoryClassification.INTERNAL : classification)
                .content(content).source("profile").confidence(0.9d).status(MemoryStatus.ACTIVE)
                .createdAt(now).updatedAt(now).metadata(metadata).build();
        store.save(record);
        return record;
    }

    /** 通用持久化：用于测试注入或内部迁移，补齐标识、时间戳与 L1 过期时间。 */
    public MemoryRecord save(MemoryRecord record) {
        if (record == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "待保存记忆记录不能为空");
        }
        requireText(record.tenantId(), "tenantId", "记忆记录缺少租户标识");
        requireText(record.content(), "content", "记忆记录缺少内容");
        Instant now = clock.instant();
        String memoryId = record.memoryId().isBlank() ? newId(record.layer()) : record.memoryId();
        Instant createdAt = record.createdAt() == null ? now : record.createdAt();
        Instant updatedAt = record.updatedAt() == null ? createdAt : record.updatedAt();
        Instant expiresAt = record.expiresAt();
        if (record.layer() == MemoryLayer.L1 && expiresAt == null) {
            expiresAt = createdAt.plus(l1Retention);
        }
        MemoryRecord normalized = new MemoryRecord(memoryId, record.tenantId(), record.sessionId(),
                record.domain(), record.layer(), record.type(), record.classification(), record.content(),
                record.source(), record.sourceSessionId(), record.confidence(), record.status(),
                createdAt, updatedAt, expiresAt, record.metadata());
        store.save(normalized);
        return normalized;
    }

    public Optional<MemoryRecord> findById(String memoryId) {
        return store.findById(memoryId);
    }

    /** 按租户+会话定位（含会话来源标识匹配），默认仅返回 ACTIVE 记录。 */
    public List<MemoryRecord> findByTenantAndSession(String tenantId, String sessionId) {
        return store.query(MemoryQuery.builder().tenantId(tenantId).sessionId(sessionId).build());
    }

    /** 按租户+记忆类型定位，默认仅返回 ACTIVE 记录。 */
    public List<MemoryRecord> findByTenantAndType(String tenantId, MemoryType type) {
        return store.query(MemoryQuery.builder().tenantId(tenantId).type(type).build());
    }

    /** 按租户+层级定位，默认仅返回 ACTIVE 记录。 */
    public List<MemoryRecord> findByTenantAndLayer(String tenantId, MemoryLayer layer) {
        return store.query(MemoryQuery.builder().tenantId(tenantId).layer(layer).build());
    }

    /** 按租户+会话+类型定位查询。 */
    public List<MemoryRecord> locate(String tenantId, String sessionId, MemoryType type) {
        return store.query(MemoryQuery.builder().tenantId(tenantId).sessionId(sessionId).type(type).build());
    }

    public List<MemoryRecord> query(MemoryQuery query) {
        return store.query(query == null ? MemoryQuery.builder().build() : query);
    }

    /** 将记忆标记为 INACTIVE（用于冲突判决 REMOVE 等失效场景），保留记录用于追溯。 */
    public Optional<MemoryRecord> markInactive(String memoryId, Instant at) {
        Optional<MemoryRecord> existing = store.findById(memoryId);
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        MemoryRecord updated = existing.get().withStatus(MemoryStatus.INACTIVE,
                at == null ? clock.instant() : at);
        store.save(updated);
        return Optional.of(updated);
    }

    public boolean delete(String memoryId) {
        return store.delete(memoryId);
    }

    private static void requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, message,
                    Map.<String, Object>of("field", field));
        }
    }

    private static String normalizeDomain(String domain) {
        return domain == null || domain.isBlank() ? DEFAULT_DOMAIN : domain.trim();
    }

    private static String newId(MemoryLayer layer) {
        return layer.name().toLowerCase() + "-" + UUID.randomUUID();
    }
}
