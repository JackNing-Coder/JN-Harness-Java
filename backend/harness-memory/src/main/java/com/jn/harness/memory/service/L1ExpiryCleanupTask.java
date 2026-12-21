package com.jn.harness.memory.service;

import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.port.MemoryStorePort;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * L1 日速记七天过期清理任务：仅扫描并删除 L1 层已过期记录，
 * 不触碰 L0 原始会话、L2 原子记忆与 L3 画像数据。
 */
public class L1ExpiryCleanupTask {

    private final MemoryStorePort store;
    private final Clock clock;

    public L1ExpiryCleanupTask(MemoryStorePort store) {
        this(store, Clock.systemUTC());
    }

    public L1ExpiryCleanupTask(MemoryStorePort store, Clock clock) {
        if (store == null) {
            throw new IllegalArgumentException("记忆存储端口不能为空");
        }
        this.store = store;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** 按当前时钟执行一次过期清理。 */
    public CleanupOutcome run() {
        return run(clock.instant());
    }

    /** 按给定时间执行一次过期清理，返回删除数量与标识列表。 */
    public CleanupOutcome run(Instant now) {
        Instant effectiveNow = now == null ? clock.instant() : now;
        List<MemoryRecord> expired = store.query(MemoryQuery.builder()
                .layer(MemoryLayer.L1)
                .includeInactive(true)
                .expiredBefore(effectiveNow)
                .build());
        List<String> deletedIds = new ArrayList<>();
        for (MemoryRecord record : expired) {
            if (store.delete(record.memoryId())) {
                deletedIds.add(record.memoryId());
            }
        }
        return new CleanupOutcome(deletedIds.size(), List.copyOf(deletedIds), effectiveNow);
    }

    /** 过期清理结果：删除数量、被删除记录标识与执行时间。 */
    public record CleanupOutcome(int deletedCount, List<String> deletedMemoryIds, Instant executedAt) {
        public CleanupOutcome {
            deletedMemoryIds = deletedMemoryIds == null ? List.of() : List.copyOf(deletedMemoryIds);
        }
    }
}
