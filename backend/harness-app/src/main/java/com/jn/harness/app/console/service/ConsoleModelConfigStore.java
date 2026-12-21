package com.jn.harness.app.console.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.app.console.config.ConsoleProperties;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 用户自定义大模型配置存储：内存索引 + 本机 JSON 文件持久化。
 * 启动时读取文件（缺失视为空、解析失败告警并按空处理，不阻断启动），
 * 每次变更在锁内写同目录临时文件后原子替换目标文件；不支持原子移动时回退普通替换。
 */
@Component
public class ConsoleModelConfigStore {

    private static final Logger log = LoggerFactory.getLogger(ConsoleModelConfigStore.class);
    private static final TypeReference<List<ModelConfigRecord>> LIST_TYPE = new TypeReference<>() {
    };

    private final ConsoleProperties properties;
    private final ObjectMapper objectMapper;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, ModelConfigRecord> records = new LinkedHashMap<>();

    public ConsoleModelConfigStore(ConsoleProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /** 启动加载持久化配置；文件缺失或解析失败按空配置处理，不阻断启动。 */
    @PostConstruct
    public void load() {
        lock.lock();
        try {
            records.clear();
            Path file = filePath();
            if (!Files.exists(file)) {
                return;
            }
            try {
                List<ModelConfigRecord> loaded = objectMapper.readValue(file.toFile(), LIST_TYPE);
                if (loaded != null) {
                    for (ModelConfigRecord record : loaded) {
                        if (record != null && hasText(record.configId())) {
                            records.put(record.configId(), record);
                        }
                    }
                }
            } catch (Exception ex) {
                log.warn("解析大模型配置持久化文件失败，按空配置处理: {} ({})", file, ex.getMessage());
                records.clear();
            }
        } finally {
            lock.unlock();
        }
    }

    public List<ModelConfigRecord> all() {
        lock.lock();
        try {
            return List.copyOf(records.values());
        } finally {
            lock.unlock();
        }
    }

    public List<ModelConfigRecord> byTenant(String tenantId) {
        lock.lock();
        try {
            List<ModelConfigRecord> matched = new ArrayList<>();
            for (ModelConfigRecord record : records.values()) {
                if (tenantId != null && tenantId.equals(record.tenantId())) {
                    matched.add(record);
                }
            }
            return matched;
        } finally {
            lock.unlock();
        }
    }

    public Optional<ModelConfigRecord> find(String configId) {
        if (!hasText(configId)) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return Optional.ofNullable(records.get(configId));
        } finally {
            lock.unlock();
        }
    }

    public Optional<ModelConfigRecord> findByTenantAndName(String tenantId, String name) {
        if (!hasText(tenantId) || !hasText(name)) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return records.values().stream()
                    .filter(record -> tenantId.equals(record.tenantId()) && name.equals(record.name()))
                    .findFirst();
        } finally {
            lock.unlock();
        }
    }

    public void put(ModelConfigRecord record) {
        lock.lock();
        try {
            Map<String, ModelConfigRecord> previous = new LinkedHashMap<>(records);
            records.put(record.configId(), record);
            try {
                persistLocked();
            } catch (RuntimeException ex) {
                records.clear();
                records.putAll(previous);
                throw ex;
            }
        } finally {
            lock.unlock();
        }
    }

    public Optional<ModelConfigRecord> remove(String configId) {
        if (!hasText(configId)) {
            return Optional.empty();
        }
        lock.lock();
        try {
            Map<String, ModelConfigRecord> previous = new LinkedHashMap<>(records);
            ModelConfigRecord removed = records.remove(configId);
            if (removed == null) {
                return Optional.empty();
            }
            try {
                persistLocked();
            } catch (RuntimeException ex) {
                records.clear();
                records.putAll(previous);
                throw ex;
            }
            return Optional.of(removed);
        } finally {
            lock.unlock();
        }
    }

    public Path filePath() {
        return Path.of(properties.modelConfigFileValue());
    }

    private void persistLocked() {
        Path target = filePath();
        Path tmp = null;
        try {
            Path parent = target.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmpDir = parent == null ? Path.of(".") : parent;
            tmp = Files.createTempFile(tmpDir, "console-model-configs-", ".tmp");
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), new ArrayList<>(records.values()));
            moveReplacing(tmp, target);
        } catch (IOException ex) {
            throw new HarnessException(ErrorCode.INTERNAL_ERROR, "大模型配置持久化失败: " + ex.getMessage(),
                    Map.<String, Object>of("file", target.toString()));
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // 临时文件清理失败不影响主流程
                }
            }
        }
    }

    private static void moveReplacing(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
