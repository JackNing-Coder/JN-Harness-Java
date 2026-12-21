package com.jn.harness.app.console.dto;

import java.util.List;

/** 控制台列表统一响应体：items 为数据项，total 为当前返回项数。 */
public record ConsoleListDto<T>(List<T> items, int total) {

    public ConsoleListDto {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public static <T> ConsoleListDto<T> of(List<T> items) {
        List<T> safe = items == null ? List.of() : List.copyOf(items);
        return new ConsoleListDto<>(safe, safe.size());
    }
}
