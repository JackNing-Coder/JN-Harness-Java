package com.jn.harness.app.console.dto;

import com.jn.harness.llm.metering.MeteringSummary;

import java.util.LinkedHashMap;
import java.util.Map;

/** 按租户/时间范围/逻辑模型聚合的计量汇总。 */
public record LlmMeteringSummaryDto(
        String tenantId,
        long calls,
        long cacheHits,
        long inputTokens,
        long outputTokens,
        long totalTokens,
        long savedTokens,
        double totalCost,
        Map<String, ModelUsageDto> byModel) {

    public LlmMeteringSummaryDto {
        byModel = byModel == null ? Map.of() : Map.copyOf(byModel);
    }

    public static LlmMeteringSummaryDto from(MeteringSummary summary) {
        if (summary == null) {
            return null;
        }
        Map<String, ModelUsageDto> byModel = new LinkedHashMap<>();
        summary.byModel().forEach((model, usage) -> byModel.put(model, ModelUsageDto.from(usage)));
        return new LlmMeteringSummaryDto(
                summary.tenantId(),
                summary.calls(),
                summary.cacheHits(),
                summary.inputTokens(),
                summary.outputTokens(),
                summary.totalTokens(),
                summary.savedTokens(),
                summary.totalCost(),
                byModel);
    }

    /** 单一逻辑模型的用量汇总。 */
    public record ModelUsageDto(
            long calls,
            long inputTokens,
            long outputTokens,
            long totalTokens,
            long cacheHits,
            double cost) {

        public static ModelUsageDto from(MeteringSummary.ModelUsage usage) {
            if (usage == null) {
                return null;
            }
            return new ModelUsageDto(usage.calls(), usage.inputTokens(), usage.outputTokens(),
                    usage.totalTokens(), usage.cacheHits(), usage.cost());
        }
    }
}
