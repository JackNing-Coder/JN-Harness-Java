package com.jn.harness.infra.local;

import com.jn.harness.common.util.HashUtils;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.infra.port.QueueItem;
import com.jn.harness.infra.port.QueueStore;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本地队列实现。传入持久化目录时，每次变更写入 JSON 文件，重建实例后可恢复未完成消息与序号。
 */
public class LocalQueueStore implements QueueStore {

    public static final class QueueState {
        public long nextSeq;
        public List<QueueItem> items = new ArrayList<>();
    }

    private final Path baseDir;
    private final Map<String, QueueState> states = new ConcurrentHashMap<>();

    public LocalQueueStore() {
        this(null);
    }

    public LocalQueueStore(Path baseDir) {
        this.baseDir = baseDir;
        if (baseDir != null) {
            try {
                Files.createDirectories(baseDir);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @Override
    public synchronized long append(String queueKey, String payload) {
        QueueState state = state(queueKey);
        long seq = ++state.nextSeq;
        state.items.add(new QueueItem(seq, payload));
        state.items.sort(Comparator.comparingLong(QueueItem::seq));
        persist(queueKey, state);
        return seq;
    }

    @Override
    public synchronized List<QueueItem> list(String queueKey) {
        QueueState state = state(queueKey);
        return List.copyOf(state.items);
    }

    @Override
    public synchronized boolean remove(String queueKey, long seq) {
        QueueState state = state(queueKey);
        boolean removed = state.items.removeIf(item -> item.seq() == seq);
        if (removed) {
            persist(queueKey, state);
        }
        return removed;
    }

    @Override
    public synchronized void clear(String queueKey) {
        QueueState state = state(queueKey);
        state.items.clear();
        persist(queueKey, state);
    }

    private QueueState state(String queueKey) {
        return states.computeIfAbsent(queueKey, this::load);
    }

    private QueueState load(String queueKey) {
        if (baseDir == null) {
            return new QueueState();
        }
        Path file = fileFor(queueKey);
        if (!Files.exists(file)) {
            return new QueueState();
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            QueueState loaded = JsonUtils.fromJson(json, QueueState.class);
            return loaded == null ? new QueueState() : loaded;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void persist(String queueKey, QueueState state) {
        if (baseDir == null) {
            return;
        }
        try {
            Files.writeString(fileFor(queueKey), JsonUtils.toJson(state), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path fileFor(String queueKey) {
        return baseDir.resolve("queue-" + HashUtils.sha256Hex(queueKey).substring(0, 24) + ".json");
    }

    /** 仅供持久化实现读取，返回队列对应的文件路径。 */
    public Optional<Path> storagePath(String queueKey) {
        return baseDir == null ? Optional.empty() : Optional.of(fileFor(queueKey));
    }
}
