package com.jn.harness.app.console.dto;

import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryRecord;

import java.util.List;

/** 记忆各层计数摘要：l0-l3 为四层条数，total 为四层之和。 */
public record MemoryCountsDto(long l0, long l1, long l2, long l3, long total) {

    public static MemoryCountsDto of(long l0, long l1, long l2, long l3) {
        return new MemoryCountsDto(l0, l1, l2, l3, l0 + l1 + l2 + l3);
    }

    public static MemoryCountsDto from(List<MemoryRecord> records) {
        long l0 = 0;
        long l1 = 0;
        long l2 = 0;
        long l3 = 0;
        if (records != null) {
            for (MemoryRecord record : records) {
                if (record == null || record.layer() == null) {
                    continue;
                }
                switch (record.layer()) {
                    case L0 -> l0++;
                    case L1 -> l1++;
                    case L2 -> l2++;
                    case L3 -> l3++;
                }
            }
        }
        return of(l0, l1, l2, l3);
    }

    public long countOf(MemoryLayer layer) {
        if (layer == null) {
            return 0L;
        }
        return switch (layer) {
            case L0 -> l0;
            case L1 -> l1;
            case L2 -> l2;
            case L3 -> l3;
        };
    }
}
