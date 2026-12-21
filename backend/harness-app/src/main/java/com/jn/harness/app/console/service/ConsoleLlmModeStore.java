package com.jn.harness.app.console.service;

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
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 平台默认调用模式存储：内存单对象 + 本机 JSON 文件持久化（{mode, platformModelConfigId, updatedAt}）。
 * 启动时读取文件：缺失视为无持久化设置；解析失败记录告警并按无持久化设置处理，不阻断启动。
 * 每次变更在锁内写同目录临时文件后原子替换目标文件，不支持原子移动时回退普通替换。
 */
@Component
public class ConsoleLlmModeStore {

    private static final Logger log = LoggerFactory.getLogger(ConsoleLlmModeStore.class);

    private final ConsoleProperties properties;
    private final ObjectMapper objectMapper;
    private final ReentrantLock lock = new ReentrantLock();
    private LlmModeState state;

    public ConsoleLlmModeStore(ConsoleProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /** 启动加载持久化模式设置；文件缺失或解析失败按无持久化设置处理，不阻断启动。 */
    @PostConstruct
    public void load() {
        lock.lock();
        try {
            state = null;
            Path file = filePath();
            if (!Files.exists(file)) {
                return;
            }
            try {
                LlmModeState loaded = objectMapper.readValue(file.toFile(), LlmModeState.class);
                if (loaded != null && hasText(loaded.mode())) {
                    state = loaded;
                } else {
                    log.warn("平台默认调用模式持久化文件缺少 mode 字段，按无持久化设置处理: {}", file);
                }
            } catch (Exception ex) {
                log.warn("解析平台默认调用模式持久化文件失败，按无持久化设置处理: {} ({})", file, ex.getMessage());
                state = null;
            }
        } finally {
            lock.unlock();
        }
    }

    public Optional<LlmModeState> state() {
        lock.lock();
        try {
            return Optional.ofNullable(state);
        } finally {
            lock.unlock();
        }
    }

    /** 持久化并更新内存状态；写入失败抛出统一错误且不改变内存状态。 */
    public void save(LlmModeState next) {
        lock.lock();
        try {
            persist(next);
            state = next;
        } finally {
            lock.unlock();
        }
    }

    public Path filePath() {
        return Path.of(properties.llmModeFileValue());
    }

    private void persist(LlmModeState next) {
        Path target = filePath();
        Path tmp = null;
        try {
            Path parent = target.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmpDir = parent == null ? Path.of(".") : parent;
            tmp = Files.createTempFile(tmpDir, "console-llm-mode-", ".tmp");
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), next);
            moveReplacing(tmp, target);
        } catch (IOException ex) {
            throw new HarnessException(ErrorCode.INTERNAL_ERROR, "平台默认调用模式持久化失败: " + ex.getMessage(),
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
