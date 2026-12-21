package com.jn.harness.app.console.dto;

import java.util.List;

/** 记忆列表响应：items 为按条件过滤后的记录，total 为返回条数，counts 为未按层级过滤时的各层计数。 */
public record MemoryListDto(List<MemoryRecordDto> items, int total, MemoryCountsDto counts) {

    public MemoryListDto {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public static MemoryListDto of(List<MemoryRecordDto> items, MemoryCountsDto counts) {
        List<MemoryRecordDto> safe = items == null ? List.of() : List.copyOf(items);
        return new MemoryListDto(safe, safe.size(), counts);
    }
}
