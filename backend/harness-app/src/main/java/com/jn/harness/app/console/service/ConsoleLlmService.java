package com.jn.harness.app.console.service;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.LlmBackendDto;
import com.jn.harness.app.console.dto.LlmCacheStatsDto;
import com.jn.harness.app.console.dto.LlmChatRequest;
import com.jn.harness.app.console.dto.LlmChatResponse;
import com.jn.harness.app.console.dto.LlmIssuedKeyDto;
import com.jn.harness.app.console.dto.LlmKeyDto;
import com.jn.harness.app.console.dto.LlmKeyIssueRequest;
import com.jn.harness.app.console.dto.LlmLogicalModelDto;
import com.jn.harness.app.console.dto.LlmMeteringDto;
import com.jn.harness.app.console.dto.LlmMeteringRecordDto;
import com.jn.harness.app.console.dto.LlmMeteringSummaryDto;
import com.jn.harness.app.console.dto.LlmModelsDto;
import com.jn.harness.app.console.dto.LlmOverviewDto;
import com.jn.harness.app.console.dto.LlmQuotaDto;
import com.jn.harness.app.console.dto.LlmRouteExplainRequest;
import com.jn.harness.app.console.dto.LlmRouteExplanationDto;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.llm.LlmGatewayService;
import com.jn.harness.llm.auth.VirtualKey;
import com.jn.harness.llm.auth.VirtualKeyService;
import com.jn.harness.llm.cache.SemanticCache;
import com.jn.harness.llm.metering.MeteringRecord;
import com.jn.harness.llm.metering.MeteringService;
import com.jn.harness.llm.metering.MeteringSummary;
import com.jn.harness.llm.model.ChatMessage;
import com.jn.harness.llm.model.LlmRequest;
import com.jn.harness.llm.model.LlmResponse;
import com.jn.harness.llm.quota.QuotaPolicy;
import com.jn.harness.llm.quota.QuotaService;
import com.jn.harness.llm.routing.BackendEndpoint;
import com.jn.harness.llm.routing.LogicalModelDefinition;
import com.jn.harness.llm.routing.ModelRegistry;
import com.jn.harness.llm.routing.RoutingDecision;
import com.jn.harness.observability.audit.AuditService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * LLM 网关控制台服务：封装虚拟 Key、模型路由解释、语义缓存统计、配额快照与计量查询。
 * 列表与模型视图仅暴露掩码密钥，租户数据严格按请求上下文隔离。
 */
@Service
public class ConsoleLlmService {

    private static final int DEFAULT_METERING_LIMIT = 50;
    private static final int MAX_METERING_LIMIT = 500;
    private static final double DEFAULT_TEMPERATURE = 0.7d;
    private static final int DEFAULT_MAX_TOKENS = 1024;
    private static final String CONSOLE_AGENT_ID = "console-llm";

    private static final String ACTION_KEY_ISSUE = "llm.key.issue";
    private static final String ACTION_KEY_DISABLE = "llm.key.disable";
    private static final String ACTION_KEY_ENABLE = "llm.key.enable";
    private static final String ACTION_CHAT = "llm.chat";

    private final LlmGatewayService gateway;
    private final AuditService auditService;

    public ConsoleLlmService(LlmGatewayService gateway, AuditService auditService) {
        this.gateway = gateway;
        this.auditService = auditService;
    }

    // ------------------------------------------------------------------ 概览 / 虚拟 Key / 模型

    public LlmOverviewDto overview(ConsoleRequestContext context) {
        String tenantId = context.tenantId();
        List<VirtualKey> tenantKeys = gateway.keys().keysByTenant(tenantId);
        int enabledKeyCount = 0;
        for (VirtualKey key : tenantKeys) {
            if (key.enabled()) {
                enabledKeyCount++;
            }
        }
        ModelRegistry registry = gateway.registry();
        Instant dayStart = startOfTodayUtc();
        return new LlmOverviewDto(
                tenantId,
                tenantKeys.size(),
                enabledKeyCount,
                registry.logicalModels().size(),
                registry.backends().size(),
                cacheStatsSnapshot(),
                quotaSnapshot(tenantId),
                meteringSummary(tenantId, dayStart, null));
    }

    public ConsoleListDto<LlmKeyDto> keys(ConsoleRequestContext context) {
        List<VirtualKey> tenantKeys = new ArrayList<>(gateway.keys().keysByTenant(context.tenantId()));
        tenantKeys.sort(Comparator
                .comparing(VirtualKey::createdAt, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(VirtualKey::keyId, Comparator.nullsLast(Comparator.naturalOrder())));
        List<LlmKeyDto> items = tenantKeys.stream().map(LlmKeyDto::from).toList();
        return ConsoleListDto.of(items);
    }

    public LlmModelsDto models(ConsoleRequestContext context) {
        ModelRegistry registry = gateway.registry();
        List<LlmBackendDto> backends = registry.backends().stream()
                .sorted(Comparator.comparing(BackendEndpoint::backendId, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(LlmBackendDto::from)
                .toList();
        List<LlmLogicalModelDto> logicalModels = registry.logicalModels().stream()
                .sorted(Comparator.comparing(LogicalModelDefinition::logicalModel,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .map(LlmLogicalModelDto::from)
                .toList();
        return new LlmModelsDto(backends, logicalModels);
    }

    public LlmRouteExplanationDto explainRoute(ConsoleRequestContext context, LlmRouteExplainRequest request) {
        if (request == null) {
            throw validation("body", "路由解释请求体不能为空");
        }
        String logicalModel = requireText(request.logicalModel(), "logicalModel", "路由解释请求缺少逻辑模型名");
        String scene = blankToNull(request.scene());
        LogicalModelDefinition definition = gateway.registry().requireLogicalModel(logicalModel);
        RoutingDecision decision = gateway.router().route(logicalModel, scene);
        return new LlmRouteExplanationDto(
                decision.logicalModel(),
                decision.scene(),
                decision.sceneMatched(),
                LlmBackendDto.from(decision.backend()),
                LlmBackendDto.from(decision.fallbackBackend()),
                LlmLogicalModelDto.sortedScenes(definition.sceneBackends()));
    }

    // ------------------------------------------------------------------ 缓存 / 配额 / 计量

    public LlmCacheStatsDto cacheStats(ConsoleRequestContext context) {
        return cacheStatsSnapshot();
    }

    public LlmQuotaDto quotas(ConsoleRequestContext context) {
        return quotaSnapshot(context.tenantId());
    }

    public LlmMeteringDto metering(ConsoleRequestContext context, String fromRaw, String toRaw, String model,
                                   Integer limit) {
        Instant from = parseInstant(fromRaw, "from");
        Instant to = parseInstant(toRaw, "to");
        if (from != null && to != null && from.isAfter(to)) {
            throw validation("from", "起始时间不能晚于结束时间");
        }
        int effectiveLimit = resolveLimit(limit);
        String normalizedModel = blankToNull(model);
        String tenantId = context.tenantId();
        MeteringService metering = gateway.metering();
        List<MeteringRecord> matched = metering.query(tenantId, from, to, normalizedModel);
        MeteringSummary summary = metering.summarize(tenantId, from, to);
        List<LlmMeteringRecordDto> records = new ArrayList<>();
        for (int i = matched.size() - 1; i >= 0 && records.size() < effectiveLimit; i--) {
            records.add(LlmMeteringRecordDto.from(matched.get(i)));
        }
        return new LlmMeteringDto(
                from,
                to,
                normalizedModel,
                matched.size(),
                LlmMeteringSummaryDto.from(summary),
                records);
    }

    // ------------------------------------------------------------------ 虚拟 Key 签发 / 停用启用

    public LlmIssuedKeyDto issueKey(ConsoleRequestContext context, LlmKeyIssueRequest request) {
        Set<String> allowedModels = resolveAllowedModels(request);
        VirtualKey issued = gateway.keys().issue(context.tenantId(), allowedModels);
        LlmIssuedKeyDto dto = LlmIssuedKeyDto.from(issued);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", ACTION_KEY_ISSUE);
        detail.put("success", true);
        detail.put("keyId", dto.keyId());
        detail.put("tenantId", dto.tenantId());
        detail.put("maskedKey", dto.maskedKey());
        detail.put("allowedLogicalModels", dto.allowedLogicalModels());
        context.audit(auditService, "console-llm-key-" + dto.keyId(), CONSOLE_AGENT_ID,
                "控制台签发虚拟 Key: " + dto.keyId(), detail);
        return dto;
    }

    public LlmKeyDto disableKey(ConsoleRequestContext context, String keyId) {
        return toggleKey(context, keyId, false);
    }

    public LlmKeyDto enableKey(ConsoleRequestContext context, String keyId) {
        return toggleKey(context, keyId, true);
    }

    private LlmKeyDto toggleKey(ConsoleRequestContext context, String keyId, boolean enabled) {
        String normalizedKeyId = requireText(keyId, "keyId", "虚拟 Key 标识不能为空");
        VirtualKeyService keys = gateway.keys();
        VirtualKey existing = keys.findByKeyId(normalizedKeyId)
                .orElseThrow(() -> ConsoleRequestContext.notFound("虚拟 Key", normalizedKeyId));
        context.requireSameTenant(existing.tenantId(), "虚拟 Key", normalizedKeyId);
        boolean toggled = enabled ? keys.enable(normalizedKeyId) : keys.disable(normalizedKeyId);
        if (!toggled) {
            throw ConsoleRequestContext.notFound("虚拟 Key", normalizedKeyId);
        }
        VirtualKey updated = keys.findByKeyId(normalizedKeyId)
                .orElseThrow(() -> ConsoleRequestContext.notFound("虚拟 Key", normalizedKeyId));
        LlmKeyDto dto = LlmKeyDto.from(updated);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", enabled ? ACTION_KEY_ENABLE : ACTION_KEY_DISABLE);
        detail.put("success", true);
        detail.put("keyId", dto.keyId());
        detail.put("maskedKey", dto.maskedKey());
        detail.put("enabled", dto.enabled());
        context.audit(auditService, "console-llm-key-" + dto.keyId(), CONSOLE_AGENT_ID,
                (enabled ? "控制台启用虚拟 Key: " : "控制台停用虚拟 Key: ") + dto.keyId(), detail);
        return dto;
    }

    private static Set<String> resolveAllowedModels(LlmKeyIssueRequest request) {
        if (request == null || request.allowedLogicalModels() == null || request.allowedLogicalModels().isEmpty()) {
            return Set.of("*");
        }
        Set<String> cleaned = new LinkedHashSet<>();
        for (String model : request.allowedLogicalModels()) {
            if (!hasText(model)) {
                throw validation("allowedLogicalModels", "允许访问的逻辑模型名不能为空");
            }
            cleaned.add(model.trim());
        }
        return Set.copyOf(cleaned);
    }

    // ------------------------------------------------------------------ 对话调试

    public LlmChatResponse chat(ConsoleRequestContext context, LlmChatRequest request) {
        if (request == null) {
            throw validation("body", "对话请求体不能为空");
        }
        ResolvedChatKey resolvedKey = resolveChatKey(context, request);
        String logicalModel = requireText(request.logicalModel(), "logicalModel", "对话请求缺少逻辑模型名");
        String scene = blankToNull(request.scene());
        List<ChatMessage> messages = toMessages(request.messages());
        double temperature = request.temperature() == null ? DEFAULT_TEMPERATURE : request.temperature();
        int maxTokens = request.maxTokens() == null ? DEFAULT_MAX_TOKENS : request.maxTokens();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("userId", context.userId());
        LlmRequest llmRequest = new LlmRequest(resolvedKey.apiKey(), logicalModel, scene, messages,
                temperature, maxTokens, false, null, context.traceId(), metadata);
        LlmResponse response;
        try {
            response = gateway.chat(llmRequest);
        } catch (HarnessException ex) {
            recordChatAudit(context, resolvedKey.keyId(), logicalModel, scene, null, ex.errorCode().name());
            throw ex;
        }
        MeteringSummary metering = gateway.metering().summarize(context.tenantId(), null, null);
        LlmChatResponse chatResponse = LlmChatResponse.from(response, metering);
        recordChatAudit(context, resolvedKey.keyId(), logicalModel, scene, response, null);
        return chatResponse;
    }

    private ResolvedChatKey resolveChatKey(ConsoleRequestContext context, LlmChatRequest request) {
        String apiKey = blankToNull(request.apiKey());
        String keyId = blankToNull(request.keyId());
        if (apiKey == null && keyId == null) {
            throw validation("apiKey", "对话请求必须提供 apiKey 或 keyId");
        }
        VirtualKeyService keys = gateway.keys();
        if (apiKey != null) {
            Optional<VirtualKey> found = keys.findByApiKey(apiKey);
            if (found.isPresent()) {
                VirtualKey key = found.get();
                if (!context.tenantId().equals(key.tenantId())) {
                    throw new HarnessException(ErrorCode.AUTH_FAILED, "虚拟 Key 无效或已停用");
                }
                return new ResolvedChatKey(apiKey, key.keyId());
            }
            return new ResolvedChatKey(apiKey, null);
        }
        VirtualKey key = keys.findByKeyId(keyId)
                .orElseThrow(() -> ConsoleRequestContext.notFound("虚拟 Key", keyId));
        context.requireSameTenant(key.tenantId(), "虚拟 Key", keyId);
        return new ResolvedChatKey(key.apiKey(), key.keyId());
    }

    private static List<ChatMessage> toMessages(List<LlmChatRequest.Message> rawMessages) {
        if (rawMessages == null || rawMessages.isEmpty()) {
            throw validation("messages", "对话消息不能为空");
        }
        List<ChatMessage> messages = new ArrayList<>(rawMessages.size());
        for (LlmChatRequest.Message message : rawMessages) {
            if (message == null) {
                throw validation("messages", "对话消息元素不能为空");
            }
            messages.add(new ChatMessage(message.role(), message.content()));
        }
        return messages;
    }

    private void recordChatAudit(ConsoleRequestContext context, String keyId, String logicalModel, String scene,
                                 LlmResponse response, String errorCode) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", ACTION_CHAT);
        detail.put("success", response != null);
        putIfPresent(detail, "keyId", keyId);
        detail.put("logicalModel", logicalModel);
        putIfPresent(detail, "scene", scene);
        String summary;
        if (response != null) {
            putIfPresent(detail, "backendId", response.backendId());
            putIfPresent(detail, "actualModel", response.actualModel());
            detail.put("cacheHit", response.cacheHit());
            detail.put("degraded", response.degraded());
            detail.put("inputTokens", response.inputTokens());
            detail.put("outputTokens", response.outputTokens());
            Map<String, Object> metadata = response.metadata() == null ? Map.of() : response.metadata();
            putIfPresent(detail, "cost", metadata.get("cost"));
            putIfPresent(detail, "savedTokens", metadata.get("savedTokens"));
            summary = "控制台 LLM 对话: " + logicalModel + " -> " + response.actualModel()
                    + (response.cacheHit() ? "（语义缓存命中）" : "");
        } else {
            putIfPresent(detail, "errorCode", errorCode);
            summary = "控制台 LLM 对话失败: " + logicalModel;
        }
        context.audit(auditService, "console-llm-chat-" + context.traceId(), CONSOLE_AGENT_ID, summary, detail);
    }

    private record ResolvedChatKey(String apiKey, String keyId) {
    }

    // ------------------------------------------------------------------ 私有辅助

    private LlmCacheStatsDto cacheStatsSnapshot() {
        SemanticCache cache = gateway.cache();
        return LlmCacheStatsDto.from(cache.stats(), cache.totalEntries(), cache.threshold());
    }

    private LlmMeteringSummaryDto meteringSummary(String tenantId, Instant from, Instant to) {
        return LlmMeteringSummaryDto.from(gateway.metering().summarize(tenantId, from, to));
    }

    private LlmQuotaDto quotaSnapshot(String tenantId) {
        QuotaService quotas = gateway.quotas();
        QuotaPolicy policy = quotas.policy();
        long rpmLimit = policy.rpm();
        long monthlyTokenLimit = policy.monthlyTokens();
        long rpmUsed = quotas.rpmUsed(tenantId);
        long rpmRemaining = quotas.rpmRemaining(tenantId);
        long usedTokens = quotas.usedTokens(tenantId);
        long monthlyTokensRemaining = monthlyTokenLimit <= 0L ? 0L : Math.max(0L, monthlyTokenLimit - usedTokens);
        double rpmUtilization = rpmLimit <= 0L ? 0.0d : round6((double) rpmUsed / rpmLimit);
        double tokenUtilization = monthlyTokenLimit <= 0L ? 0.0d : round6((double) usedTokens / monthlyTokenLimit);
        return new LlmQuotaDto(
                tenantId,
                rpmLimit,
                rpmUsed,
                rpmRemaining,
                rpmUtilization,
                monthlyTokenLimit,
                usedTokens,
                monthlyTokensRemaining,
                tokenUtilization,
                QuotaService.WINDOW_MILLIS);
    }

    private static Instant startOfTodayUtc() {
        return Instant.now().atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC);
    }

    private static int resolveLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_METERING_LIMIT;
        }
        if (limit < 1 || limit > MAX_METERING_LIMIT) {
            throw validation("limit", "limit 必须在 1 到 " + MAX_METERING_LIMIT + " 之间");
        }
        return limit;
    }

    private static Instant parseInstant(String raw, String field) {
        String value = blankToNull(raw);
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException ignored) {
            // 继续尝试带偏移量的 ISO-8601 日期时间。
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException ex) {
            throw validation(field, field + " 必须是 ISO-8601 时间格式: " + value);
        }
    }

    private static double round6(double value) {
        return Math.round(value * 1_000_000d) / 1_000_000d;
    }

    private static String requireText(String value, String field, String message) {
        if (!hasText(value)) {
            throw validation(field, message);
        }
        return value.trim();
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static void putIfPresent(Map<String, Object> detail, String key, Object value) {
        if (value != null) {
            detail.put(key, value);
        }
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
