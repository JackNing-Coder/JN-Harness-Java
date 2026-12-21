package com.jn.harness.memory.local;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.port.MemoryStorePort;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本地四层记忆存储实现：按 L0/L1/L2/L3 分表（每层独立并发 Map），
 * 查询合并各层并按条件过滤，用于无 MySQL 环境的零依赖兜底。
 */
public class LocalMemoryStore implements MemoryStorePort {

    private final Map<MemoryLayer, Map<String, MemoryRecord>> layers = new EnumMap<>(MemoryLayer.class);

    public LocalMemoryStore() {
        for (MemoryLayer layer : MemoryLayer.values()) {
            layers.put(layer, new ConcurrentHashMap<>());
        }
    }

    @Override
    public void save(MemoryRecord record) {
        if (record == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "待保存的记忆记录不能为空");
        }
        if (record.memoryId().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆记录缺少标识");
        }
        layers.get(record.layer()).put(record.memoryId(), record);
    }

    @Override
    public Optional<MemoryRecord> findById(String memoryId) {
        if (memoryId == null || memoryId.isBlank()) {
            return Optional.empty();
        }
        for (MemoryLayer layer : MemoryLayer.values()) {
            MemoryRecord record = layers.get(layer).get(memoryId);
            if (record != null) {
                return Optional.of(record);
            }
        }
        return Optional.empty();
    }

    @Override
    public boolean delete(String memoryId) {
        if (memoryId == null || memoryId.isBlank()) {
            return false;
        }
        boolean removed = false;
        for (MemoryLayer layer : MemoryLayer.values()) {
            if (layers.get(layer).remove(memoryId) != null) {
                removed = true;
            }
        }
        return removed;
    }

    @Override
    public List<MemoryRecord> query(MemoryQuery query) {
        MemoryQuery effective = query == null ? MemoryQuery.builder().build() : query;
        List<MemoryRecord> matched = new ArrayList<>();
        for (MemoryLayer layer : MemoryLayer.values()) {
            if (effective.layer() != null && effective.layer() != layer) {
                continue;
            }
            for (MemoryRecord record : layers.get(layer).values()) {
                if (effective.matches(record)) {
                    matched.add(record);
                }
            }
        }
        matched.sort(Comparator.comparing(MemoryRecord::createdAt).thenComparing(MemoryRecord::memoryId));
        return List.copyOf(matched);
    }

    @Override
    public long count(MemoryQuery query) {
        return query(query).size();
    }

    /** 当前总记录数（诊断与测试用）。 */
    public int size() {
        int total = 0;
        for (MemoryLayer layer : MemoryLayer.values()) {
            total += layers.get(layer).size();
        }
        return total;
    }

    /** 各层记录数量快照（诊断与测试用）。 */
    public Map<MemoryLayer, Integer> countByLayer() {
        Map<MemoryLayer, Integer> counts = new LinkedHashMap<>();
        for (MemoryLayer layer : MemoryLayer.values()) {
            counts.put(layer, layers.get(layer).size());
        }
        return counts;
    }
}
