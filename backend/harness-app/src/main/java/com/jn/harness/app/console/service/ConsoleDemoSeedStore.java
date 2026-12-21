package com.jn.harness.app.console.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.app.console.config.ConsoleProperties;
import com.jn.harness.app.console.dto.ConsoleDemoSeedDto;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 演示数据初始化标记存储：按租户保存首次初始化快照，本机 JSON 文件持久化。
 * 启动时读取文件：缺失视为未初始化；解析失败记录告警并按空标记处理，不阻断启动。
 * 每次写入在锁内写同目录临时文件后原子替换目标文件，不支持原子移动时回退普通替换；
 * 落盘失败仅告警并保留内存标记，重启后仍可依据已落盘的演示文档恢复初始化状态。
 */
@Component
public class ConsoleDemoSeedStore {

    private static final Logger log = LoggerFactory.getLogger(ConsoleDemoSeedStore.class);
    private static final TypeReference<List<ConsoleDemoSeedDto>> LIST_TYPE = new TypeReference<>() {
    };

    private final ConsoleProperties properties;
    private final ObjectMapper objectMapper;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, ConsoleDemoSeedDto> records = new LinkedHashMap<>();

    public ConsoleDemoSeedStore(ConsoleProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /** 启动加载持久化标记；文件缺失或解析失败按空标记处理，不阻断启动。 */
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
                List<ConsoleDemoSeedDto> loaded = objectMapper.readValue(file.toFile(), LIST_TYPE);
                if (loaded != null) {
                    for (ConsoleDemoSeedDto snapshot : loaded) {
                        if (snapshot != null && hasText(snapshot.tenantId())) {
                            records.put(snapshot.tenantId(), snapshot);
                        }
                    }
                }
            } catch (Exception ex) {
                log.warn("解析演示数据初始化标记持久化文件失败，按空标记处理: {} ({})",
                        file, ex.getMessage());
                records.clear();
            }
        } finally {
            lock.unlock();
        }
    }

    /** 判断租户是否存在持久化或内存初始化标记。 */
    public boolean contains(String tenantId) {
        if (!hasText(tenantId)) {
            return false;
        }
        lock.lock();
        try {
            return records.containsKey(tenantId);
        } finally {
            lock.unlock();
        }
    }

    /** 返回已持久化初始化标记的租户标识列表（供启动时重建内存态演示注册）。 */
    public List<String> tenantIds() {
        lock.lock();
        try {
            return List.copyOf(records.keySet());
        } finally {
            lock.unlock();
        }
    }

    /** 读取租户首次初始化快照。 */
    public Optional<ConsoleDemoSeedDto> find(String tenantId) {
        if (!hasText(tenantId)) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return Optional.ofNullable(records.get(tenantId));
        } finally {
            lock.unlock();
        }
    }

    /** 保存租户首次初始化快照：更新内存标记并尝试落盘，落盘失败告警不阻断主流程。 */
    public void save(ConsoleDemoSeedDto snapshot) {
        if (snapshot == null || !hasText(snapshot.tenantId())) {
            return;
        }
        lock.lock();
        try {
            records.put(snapshot.tenantId(), snapshot);
            persistLocked();
        } finally {
            lock.unlock();
        }
    }

    public Path filePath() {
        return Path.of(properties.demoSeedFileValue());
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
            tmp = Files.createTempFile(tmpDir, "console-demo-seeds-", ".tmp");
            objectMapper.writerWithDefaultPrettyPrinter()
                    .writeValue(tmp.toFile(), List.copyOf(records.values()));
            moveReplacing(tmp, target);
        } catch (IOException ex) {
            log.warn("演示数据初始化标记持久化失败，仅保留内存标记: {} ({})", target, ex.getMessage());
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
