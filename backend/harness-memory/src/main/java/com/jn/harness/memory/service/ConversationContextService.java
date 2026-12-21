package com.jn.harness.memory.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.infra.port.CachePort;
import com.jn.harness.memory.local.LocalConversationSummarizer;
import com.jn.harness.memory.model.ConversationContext;
import com.jn.harness.memory.model.ConversationMessage;
import com.jn.harness.memory.model.ConversationPolicy;
import com.jn.harness.memory.port.ConversationSummarizer;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 长对话上下文服务：通过缓存端口保存会话最近消息（键 memory:conversation:&lt;tenant&gt;:&lt;session&gt;），
 * 当消息条数或字符预算超出策略阈值时，调用摘要端口把较早消息压缩为摘要并覆盖原历史，
 * 保留最近轮次原文，压缩后会话可继续追加消息。
 */
public class ConversationContextService {

    public static final String CACHE_PREFIX = "memory:conversation:";

    private final CachePort cache;
    private final ConversationSummarizer summarizer;
    private final Clock clock;
    private final ConversationPolicy policy;

    public ConversationContextService(CachePort cache) {
        this(cache, new LocalConversationSummarizer(), Clock.systemUTC(), ConversationPolicy.defaults());
    }

    public ConversationContextService(CachePort cache, ConversationPolicy policy) {
        this(cache, new LocalConversationSummarizer(), Clock.systemUTC(), policy);
    }

    public ConversationContextService(CachePort cache, ConversationSummarizer summarizer, Clock clock,
                                      ConversationPolicy policy) {
        if (cache == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "长对话上下文缓存端口不能为空");
        }
        this.cache = cache;
        this.summarizer = summarizer == null ? new LocalConversationSummarizer() : summarizer;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.policy = policy == null ? ConversationPolicy.defaults() : policy;
    }

    public static String cacheKey(String tenantId, String sessionId) {
        return CACHE_PREFIX + tenantId + ":" + sessionId;
    }

    public static String tenantCachePrefix(String tenantId) {
        return CACHE_PREFIX + tenantId + ":";
    }

    public CachePort cache() {
        return cache;
    }

    public ConversationSummarizer summarizer() {
        return summarizer;
    }

    public Clock clock() {
        return clock;
    }

    public ConversationPolicy policy() {
        return policy;
    }

    /** 追加一条消息到会话上下文缓存，超阈值时自动压缩较早历史并保留最近轮次。 */
    public ConversationContext append(String tenantId, String sessionId, String role, String content) {
        return append(tenantId, sessionId, ConversationMessage.of(role, content));
    }

    public ConversationContext append(String tenantId, String sessionId, ConversationMessage message) {
        String tenant = requireText(tenantId, "tenantId", "长对话上下文缺少租户标识");
        String session = requireText(sessionId, "sessionId", "长对话上下文缺少会话标识");
        if (message == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "长对话上下文缺少待追加消息",
                    Map.<String, Object>of("field", "message"));
        }
        Instant now = clock.instant();
        ConversationMessage normalized = message.timestamp() == null ? message.withTimestamp(now) : message;
        StoredConversation state = readState(tenant, session);
        state.messages.add(normalized);
        compressIfNeeded(tenant, session, state);
        state.updatedAt = now;
        writeState(tenant, session, state);
        return toContext(tenant, session, state);
    }

    /** 读取会话当前上下文（不存在时返回空上下文）。 */
    public ConversationContext load(String tenantId, String sessionId) {
        String tenant = requireText(tenantId, "tenantId", "长对话上下文缺少租户标识");
        String session = requireText(sessionId, "sessionId", "长对话上下文缺少会话标识");
        return toContext(tenant, session, readState(tenant, session));
    }

    /** 清理指定会话的上下文缓存，返回是否实际删除。 */
    public boolean clear(String tenantId, String sessionId) {
        String tenant = requireText(tenantId, "tenantId", "长对话上下文缺少租户标识");
        String session = requireText(sessionId, "sessionId", "长对话上下文缺少会话标识");
        return cache.evict(cacheKey(tenant, session));
    }

    /** 清理指定租户的全部会话上下文缓存，返回删除条数。 */
    public long clearTenant(String tenantId) {
        String tenant = requireText(tenantId, "tenantId", "长对话上下文缺少租户标识");
        return cache.evictByPrefix(tenantCachePrefix(tenant));
    }

    // ------------------------------------------------------------------ internal

    private void compressIfNeeded(String tenantId, String sessionId, StoredConversation state) {
        if (!overBudget(state) || state.messages.size() <= 1) {
            return;
        }
        int summaryLimit = Math.min(policy.summaryMaxChars(), policy.maxChars());
        boolean compressed = false;
        while (overBudget(state) && state.messages.size() > 1) {
            int size = state.messages.size();
            int keep = Math.min(policy.keepRecentMessages(), size - 1);
            int split = size - keep;
            if (split <= 0) {
                break;
            }
            List<ConversationMessage> older = new ArrayList<>(state.messages.subList(0, split));
            String merged = safeSummarize(tenantId, sessionId, state.summary, older, summaryLimit);
            if (merged != null && !merged.isBlank()) {
                state.summary = truncate(merged.trim(), summaryLimit);
            }
            state.summarizedCount += older.size();
            state.messages = new ArrayList<>(state.messages.subList(split, size));
            compressed = true;
        }
        if (compressed) {
            fitSummaryIntoBudget(state);
        }
    }

    private String safeSummarize(String tenantId, String sessionId, String existingSummary,
                                 List<ConversationMessage> older, int summaryLimit) {
        try {
            return summarizer.summarize(tenantId, sessionId, existingSummary, List.copyOf(older), summaryLimit);
        } catch (RuntimeException ex) {
            return new LocalConversationSummarizer().summarize(tenantId, sessionId, existingSummary,
                    List.copyOf(older), summaryLimit);
        }
    }

    private void fitSummaryIntoBudget(StoredConversation state) {
        if (state.summary == null) {
            return;
        }
        int historyChars = 0;
        for (ConversationMessage message : state.messages) {
            historyChars += message.charCount();
        }
        int allowed = policy.maxChars() - historyChars;
        if (allowed <= 0) {
            state.summary = null;
        } else if (state.summary.length() > allowed) {
            state.summary = allowed == 1 ? "…" : "…" + state.summary.substring(state.summary.length() - (allowed - 1));
        }
    }

    private boolean overBudget(StoredConversation state) {
        if (state.messages.size() > policy.maxMessages()) {
            return true;
        }
        return contextChars(state) > policy.maxChars();
    }

    private static int contextChars(StoredConversation state) {
        int chars = state.summary == null ? 0 : state.summary.length();
        for (ConversationMessage message : state.messages) {
            chars += message.charCount();
        }
        return chars;
    }

    private StoredConversation readState(String tenantId, String sessionId) {
        Optional<String> cached = cache.get(cacheKey(tenantId, sessionId));
        if (cached.isEmpty()) {
            return new StoredConversation();
        }
        try {
            Map<String, Object> map = JsonUtils.toMap(cached.get());
            StoredConversation state = new StoredConversation();
            Object summary = map.get("summary");
            if (summary instanceof String text && !text.isBlank()) {
                state.summary = text.trim();
            }
            if (map.get("summarizedCount") instanceof Number number) {
                state.summarizedCount = Math.max(0, number.intValue());
            }
            if (map.get("messages") instanceof List<?> list) {
                for (Object item : list) {
                    if (!(item instanceof Map<?, ?> entry)) {
                        continue;
                    }
                    String role = asText(entry.get("role"));
                    String content = asText(entry.get("content"));
                    if (role == null || role.isBlank() || content == null || content.isBlank()) {
                        continue;
                    }
                    Instant timestamp = parseInstant(asText(entry.get("timestamp")));
                    try {
                        state.messages.add(new ConversationMessage(role, content, timestamp));
                    } catch (HarnessException ignored) {
                        // 跳过损坏的单条消息
                    }
                }
            }
            state.updatedAt = parseInstant(asText(map.get("updatedAt")));
            return state;
        } catch (RuntimeException ex) {
            // 缓存内容不可解析时按空上下文重建，避免阻塞会话继续处理
            return new StoredConversation();
        }
    }

    private void writeState(String tenantId, String sessionId, StoredConversation state) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("summary", state.summary);
        payload.put("summarizedCount", state.summarizedCount);
        payload.put("updatedAt", state.updatedAt == null ? null : state.updatedAt.toString());
        List<Map<String, Object>> messages = new ArrayList<>();
        for (ConversationMessage message : state.messages) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("role", message.role());
            item.put("content", message.content());
            item.put("timestamp", message.timestamp() == null ? null : message.timestamp().toString());
            messages.add(item);
        }
        payload.put("messages", messages);
        cache.put(cacheKey(tenantId, sessionId), JsonUtils.toJson(payload), policy.ttl());
    }

    private static ConversationContext toContext(String tenantId, String sessionId, StoredConversation state) {
        List<ConversationMessage> messages = List.copyOf(state.messages);
        int chars = state.summary == null ? 0 : state.summary.length();
        for (ConversationMessage message : messages) {
            chars += message.charCount();
        }
        return new ConversationContext(tenantId, sessionId, state.summary, messages,
                state.summarizedCount > 0, state.summarizedCount, state.summarizedCount + messages.size(),
                chars, state.updatedAt);
    }

    private static String truncate(String value, int limit) {
        if (value == null || value.length() <= limit) {
            return value;
        }
        if (limit <= 1) {
            return "…";
        }
        return "…" + value.substring(value.length() - (limit - 1));
    }

    private static String asText(Object value) {
        return value instanceof String text ? text : null;
    }

    private static Instant parseInstant(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static String requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, message,
                    Map.<String, Object>of("field", field));
        }
        return value.trim();
    }

    private static final class StoredConversation {
        private String summary;
        private int summarizedCount;
        private List<ConversationMessage> messages = new ArrayList<>();
        private Instant updatedAt;
    }
}
