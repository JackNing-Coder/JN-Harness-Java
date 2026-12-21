package com.jn.harness.memory.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.model.MemorySearchHit;
import com.jn.harness.memory.model.MemorySearchRequest;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.model.MemoryWriteRequest;
import com.jn.harness.memory.service.MemoryRetrievalService;
import com.jn.harness.memory.service.MemoryService;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 记忆工具目录：暴露显式 memory_add 写入工具（后续扩展 memory_search 主动召回），
 * 调用级校验租户与调用上下文一致，业务校验租户、业务域、类型、密级与内容。
 */
public class MemoryToolCatalog {

    public static final String TOOL_MEMORY_ADD = "memory_add";
    public static final String TOOL_MEMORY_SEARCH = "memory_search";

    private final MemoryService memoryService;
    private final MemoryRetrievalService retrievalService;
    private final Map<String, MemoryToolDefinition> definitions = new LinkedHashMap<>();

    /** 仅注册写入工具 memory_add，保持对未装配检索服务的调用方兼容。 */
    public MemoryToolCatalog(MemoryService memoryService) {
        this(memoryService, null);
    }

    /** 注册写入工具 memory_add 与主动召回工具 memory_search。 */
    public MemoryToolCatalog(MemoryService memoryService, MemoryRetrievalService retrievalService) {
        if (memoryService == null) {
            throw new IllegalArgumentException("记忆工具目录缺少记忆服务");
        }
        this.memoryService = memoryService;
        this.retrievalService = retrievalService;
        register(memoryAddDefinition());
        if (retrievalService != null) {
            register(memorySearchDefinition());
        }
    }

    public List<MemoryToolDefinition> definitions() {
        return List.copyOf(definitions.values());
    }

    public Optional<MemoryToolDefinition> find(String toolId) {
        if (toolId == null || toolId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(definitions.get(toolId.trim()));
    }

    /** 执行记忆工具：未注册工具返回 TOOL_NOT_REGISTERED，参数与业务校验错误统一抛出结构化异常。 */
    public Object execute(String toolId, Map<String, Object> arguments, MemoryToolCall call) {
        if (toolId == null || toolId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆工具标识不能为空",
                    Map.<String, Object>of("field", "toolId"));
        }
        if (call == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆工具调用缺少调用上下文",
                    Map.<String, Object>of("field", "call"));
        }
        MemoryToolDefinition definition = definitions.get(toolId.trim());
        if (definition == null) {
            throw new HarnessException(ErrorCode.TOOL_NOT_REGISTERED, "记忆工具未注册: " + toolId,
                    Map.<String, Object>of("toolId", toolId));
        }
        Map<String, Object> safeArgs = arguments == null ? Map.of() : arguments;
        return definition.handler().execute(safeArgs, call);
    }

    public MemoryService memoryService() {
        return memoryService;
    }

    public MemoryRetrievalService retrievalService() {
        return retrievalService;
    }

    protected void register(MemoryToolDefinition definition) {
        definitions.put(definition.toolId(), definition);
    }

    // ------------------------------------------------------------------ 工具定义

    private MemoryToolDefinition memoryAddDefinition() {
        Map<String, Object> properties = properties(
                "domain", prop("string", "业务域，如 sales、support、finance"),
                "type", prop("string", "原子记忆类型：PREFERENCE、BUDGET、STYLE 或 FACT"),
                "classification", prop("string", "记忆密级：PUBLIC、INTERNAL、CONFIDENTIAL 或 SECRET"),
                "content", prop("string", "记忆内容文本"),
                "tenantId", prop("string", "可选租户标识，提供时必须与调用上下文租户一致"),
                "sessionId", prop("string", "可选会话标识，未提供时取调用上下文会话"),
                "confidence", prop("number", "可选置信度，取值 0 到 1，默认 0.8"),
                "metadata", prop("object", "可选扩展元数据键值表"));
        return new MemoryToolDefinition(
                TOOL_MEMORY_ADD,
                "显式记忆写入",
                "显式写入当前租户业务域下的 L2 原子记忆，强制校验租户、业务域、记忆类型、密级与内容",
                schema(properties, List.of("domain", "type", "classification", "content")),
                MemoryRiskLevel.L1,
                "tenant",
                guardrails("write", "reversible", "tenant", "internal", "false", "auto", "full", "false", "false"),
                this::handleMemoryAdd);
    }

    private MemoryToolDefinition memorySearchDefinition() {
        Map<String, Object> properties = properties(
                "query", prop("string", "记忆检索查询词"),
                "classification", prop("string", "请求方可访问的最高密级：PUBLIC、INTERNAL、CONFIDENTIAL 或 SECRET，默认 INTERNAL"),
                "topK", prop("integer", "返回记忆条数上限，取值 1 到 20，默认 5"),
                "domain", prop("string", "可选业务域过滤"),
                "type", prop("string", "可选原子记忆类型过滤：PREFERENCE、BUDGET、STYLE 或 FACT"),
                "tenantId", prop("string", "可选租户标识，提供时必须与调用上下文租户一致"));
        return new MemoryToolDefinition(
                TOOL_MEMORY_SEARCH,
                "记忆主动召回",
                "按查询词经 BM25 与 KNN 混合检索当前租户 L2 原子记忆，强制租户隔离与密级上限过滤",
                schema(properties, List.of("query")),
                MemoryRiskLevel.L0,
                "tenant",
                guardrails("none", "read_only", "tenant", "internal", "false", "auto", "full", "true", "false"),
                this::handleMemorySearch);
    }

    // ------------------------------------------------------------------ 工具处理

    private Object handleMemoryAdd(Map<String, Object> args, MemoryToolCall call) {
        String requestedTenant = stringArg(args, "tenantId");
        if (requestedTenant != null && !requestedTenant.equals(call.tenantId())) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                    "memory_add 租户校验失败：请求租户与调用上下文不一致",
                    Map.<String, Object>of("field", "tenantId",
                            "contextTenantId", call.tenantId(), "requestedTenantId", requestedTenant));
        }
        String domain = stringArg(args, "domain");
        if (domain == null) {
            throw validation("domain", "memory_add 缺少业务域");
        }
        String content = stringArg(args, "content");
        if (content == null) {
            throw validation("content", "memory_add 缺少记忆内容");
        }
        Object rawType = args.get("type");
        if (rawType == null || (rawType instanceof String text && text.isBlank())) {
            throw validation("type", "memory_add 缺少记忆类型");
        }
        Object rawClassification = args.get("classification");
        if (rawClassification == null || (rawClassification instanceof String text && text.isBlank())) {
            throw validation("classification", "memory_add 缺少记忆密级");
        }
        String sessionId = firstNonBlank(stringArg(args, "sessionId"), call.sessionId());
        double confidence = doubleArg(args, "confidence", 0.8d);
        Map<String, Object> metadata = mapArg(args, "metadata");

        MemoryWriteRequest request = MemoryWriteRequest.builder()
                .tenantId(call.tenantId())
                .sessionId(sessionId)
                .domain(domain)
                .type(rawType)
                .classification(rawClassification)
                .content(content)
                .confidence(confidence)
                .source("memory_add")
                .metadata(metadata)
                .build();
        MemoryRecord saved = memoryService.saveAtomic(request);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("memoryId", saved.memoryId());
        response.put("tenantId", saved.tenantId());
        putIfNotNull(response, "sessionId", saved.sessionId());
        response.put("domain", saved.domain());
        response.put("layer", saved.layer().name());
        response.put("type", saved.type().name());
        response.put("classification", saved.classification().name());
        response.put("content", saved.content());
        response.put("confidence", saved.confidence());
        response.put("status", saved.status().name());
        response.put("source", saved.source());
        response.put("createdAt", saved.createdAt());
        return Collections.unmodifiableMap(response);
    }

    private Object handleMemorySearch(Map<String, Object> args, MemoryToolCall call) {
        if (retrievalService == null) {
            throw new HarnessException(ErrorCode.TOOL_NOT_REGISTERED, "记忆工具未注册: " + TOOL_MEMORY_SEARCH,
                    Map.<String, Object>of("toolId", TOOL_MEMORY_SEARCH));
        }
        String requestedTenant = stringArg(args, "tenantId");
        if (requestedTenant != null && !requestedTenant.equals(call.tenantId())) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                    "memory_search 租户校验失败：请求租户与调用上下文不一致",
                    Map.<String, Object>of("field", "tenantId",
                            "contextTenantId", call.tenantId(), "requestedTenantId", requestedTenant));
        }
        String queryText = stringArg(args, "query");
        if (queryText == null) {
            throw validation("query", "memory_search 缺少查询词");
        }
        MemoryClassification classification = MemoryClassification.INTERNAL;
        Object rawClassification = args.get("classification");
        if (rawClassification != null && !(rawClassification instanceof String text && text.isBlank())) {
            classification = MemoryClassification.parse(rawClassification, MemoryClassification.INTERNAL);
        }
        int topK = intArg(args, "topK", MemorySearchRequest.DEFAULT_TOP_K);
        if (topK < 1 || topK > MemorySearchRequest.MAX_TOP_K) {
            throw validation("topK", "memory_search 返回条数上限需在 1 到 20 之间");
        }
        String domain = stringArg(args, "domain");
        MemoryType type = null;
        Object rawType = args.get("type");
        if (rawType != null && !(rawType instanceof String text && text.isBlank())) {
            type = MemoryType.parseStrict(rawType, "type");
            if (!type.atomic()) {
                throw validation("type", "memory_search 仅支持检索 L2 原子记忆类型: " + type);
            }
        }
        MemorySearchRequest searchRequest = MemorySearchRequest.builder()
                .tenantId(call.tenantId())
                .query(queryText)
                .maxClassification(classification)
                .topK(topK)
                .layer(MemoryLayer.L2)
                .type(type)
                .domain(domain)
                .build();
        List<MemorySearchHit> hits = retrievalService.search(searchRequest);
        List<Map<String, Object>> memories = new ArrayList<>();
        for (MemorySearchHit hit : hits) {
            MemoryRecord record = hit.memory();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("memoryId", record.memoryId());
            item.put("tenantId", record.tenantId());
            putIfNotNull(item, "sessionId", record.sessionId());
            item.put("domain", record.domain());
            item.put("layer", record.layer().name());
            item.put("type", record.type().name());
            item.put("classification", record.classification().name());
            item.put("content", record.content());
            item.put("confidence", record.confidence());
            item.put("source", record.source());
            item.put("score", hit.hybridScore());
            item.put("bm25Score", hit.bm25Score());
            item.put("bm25Rank", hit.bm25Rank());
            item.put("knnScore", hit.knnScore());
            item.put("knnRank", hit.knnRank());
            memories.add(Collections.unmodifiableMap(item));
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("tenantId", call.tenantId());
        response.put("query", queryText);
        response.put("classification", classification.name());
        response.put("count", memories.size());
        response.put("memories", Collections.unmodifiableList(memories));
        return Collections.unmodifiableMap(response);
    }

    // ------------------------------------------------------------------ 参数与结构辅助

    private static Map<String, Object> prop(String type, String description) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", type);
        property.put("description", description);
        return Collections.unmodifiableMap(property);
    }

    private static Map<String, Object> properties(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            map.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return map;
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Collections.unmodifiableMap(properties));
        schema.put("required", List.copyOf(required));
        return Collections.unmodifiableMap(schema);
    }

    private static Map<String, String> guardrails(String sideEffect, String reversibility, String blastRadius,
                                                  String dataClass, String requiresTicket, String approvalMode,
                                                  String auditLevel, String idempotent, String networkAccess) {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("side_effect", sideEffect);
        map.put("reversibility", reversibility);
        map.put("blast_radius", blastRadius);
        map.put("data_class", dataClass);
        map.put("requires_ticket", requiresTicket);
        map.put("approval_mode", approvalMode);
        map.put("audit_level", auditLevel);
        map.put("idempotent", idempotent);
        map.put("network_access", networkAccess);
        return Collections.unmodifiableMap(map);
    }

    private static String stringArg(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static int intArg(Map<String, Object> args, String key, int defaultValue) {
        Object value = args.get(key);
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException ex) {
            throw validation(key, "参数必须为整数: " + key);
        }
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        if (second != null && !second.isBlank()) {
            return second.trim();
        }
        return null;
    }

    private static double doubleArg(Map<String, Object> args, String key, double defaultValue) {
        Object value = args.get(key);
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException ex) {
            throw validation(key, "参数必须为数值: " + key);
        }
    }

    private static Map<String, Object> mapArg(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw validation(key, "参数必须为键值对象: " + key);
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        map.forEach((entryKey, entryValue) -> {
            if (entryKey != null && entryValue != null) {
                copy.put(String.valueOf(entryKey), entryValue);
            }
        });
        return Collections.unmodifiableMap(copy);
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
