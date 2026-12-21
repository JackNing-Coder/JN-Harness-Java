package com.jn.harness.app.console.dto;

import java.time.Instant;
import java.util.List;

/** 计量查询结果：时间/模型过滤条件、汇总、最近记录（最新在前）与匹配总数。 */
public record LlmMeteringDto(
        Instant from,
        Instant to,
        String model,
        int totalRecords,
        LlmMeteringSummaryDto summary,
        List<LlmMeteringRecordDto> records) {

    public LlmMeteringDto {
        records = records == null ? List.of() : List.copyOf(records);
    }
}
