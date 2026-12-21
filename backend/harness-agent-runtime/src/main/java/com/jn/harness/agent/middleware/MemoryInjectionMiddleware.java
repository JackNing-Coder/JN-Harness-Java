package com.jn.harness.agent.middleware;

import com.jn.harness.agent.model.AgentMessage;
import com.jn.harness.agent.model.ModelRequest;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.model.MemorySearchHit;
import com.jn.harness.memory.model.MemorySearchRequest;
import com.jn.harness.memory.service.MemoryRetrievalService;
import com.jn.harness.memory.service.MemoryService;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 执行前记忆注入中间件：
 * onSystemPrompt 阶段按当前执行租户查询 L3 画像（按密级上限过滤）并追加到系统提示词；
 * onModelCall 阶段以最新用户消息为查询词，经 BM25+KNN 混合检索 L2 原子记忆，
 * 按租户与密级上限过滤后以 system 消息追加到上下文前部。
 * Agent Loop 每轮均由执行状态重建模型请求，注入结果不写回状态，因此不会跨轮重复累积。
 */
public class MemoryInjectionMiddleware implements AgentMiddleware {

    public static final String PROFILE_HEADER = "【租户画像】";
    public static final String MEMORY_HEADER = "【相关记忆】";
    public static final MemoryClassification DEFAULT_MAX_CLASSIFICATION = MemoryClassification.INTERNAL;
    public static final int DEFAULT_TOP_K = 5;
    public static final int DEFAULT_MAX_PROFILE_CHARS = 1200;
    public static final int DEFAULT_MAX_MEMORY_CONTEXT_CHARS = 1600;

    private final MemoryService memoryService;
    private final MemoryRetrievalService retrievalService;
    private final MemoryClassification maxClassification;
    private final int topK;
    private final int maxProfileChars;
    private final int maxMemoryContextChars;

    public MemoryInjectionMiddleware(MemoryService memoryService, MemoryRetrievalService retrievalService) {
        this(memoryService, retrievalService, DEFAULT_MAX_CLASSIFICATION, DEFAULT_TOP_K);
    }

    public MemoryInjectionMiddleware(MemoryService memoryService, MemoryRetrievalService retrievalService,
                                     MemoryClassification maxClassification, int topK) {
        this(memoryService, retrievalService, maxClassification, topK,
                DEFAULT_MAX_PROFILE_CHARS, DEFAULT_MAX_MEMORY_CONTEXT_CHARS);
    }

    public MemoryInjectionMiddleware(MemoryService memoryService, MemoryRetrievalService retrievalService,
                                     MemoryClassification maxClassification, int topK,
                                     int maxProfileChars, int maxMemoryContextChars) {
        if (memoryService == null) {
            throw new IllegalArgumentException("记忆注入中间件缺少记忆服务");
        }
        if (retrievalService == null) {
            throw new IllegalArgumentException("记忆注入中间件缺少记忆检索服务");
        }
        this.memoryService = memoryService;
        this.retrievalService = retrievalService;
        this.maxClassification = maxClassification == null ? DEFAULT_MAX_CLASSIFICATION : maxClassification;
        int requestedTopK = topK <= 0 ? DEFAULT_TOP_K : topK;
        this.topK = Math.min(requestedTopK, MemorySearchRequest.MAX_TOP_K);
        this.maxProfileChars = maxProfileChars <= 0 ? DEFAULT_MAX_PROFILE_CHARS : maxProfileChars;
        this.maxMemoryContextChars = maxMemoryContextChars <= 0
                ? DEFAULT_MAX_MEMORY_CONTEXT_CHARS : maxMemoryContextChars;
    }

    public MemoryService memoryService() {
        return memoryService;
    }

    public MemoryRetrievalService retrievalService() {
        return retrievalService;
    }

    public MemoryClassification maxClassification() {
        return maxClassification;
    }

    public int topK() {
        return topK;
    }

    @Override
    public void onSystemPrompt(SystemPromptContext context) {
        if (context == null || context.state() == null || context.state().executionContext() == null) {
            return;
        }
        String tenantId = context.state().executionContext().tenantId();
        if (tenantId == null || tenantId.isBlank()) {
            return;
        }
        try {
            String fragment = profileFragment(tenantId);
            if (fragment != null) {
                context.append(fragment);
            }
        } catch (RuntimeException ignored) {
            // 记忆读取异常不影响 Agent 主流程
        }
    }

    @Override
    public ModelRequest onModelCall(ModelRequest request) {
        if (request == null || request.tenantId() == null || request.tenantId().isBlank()) {
            return request;
        }
        if (hasInjectedMemory(request.messages())) {
            return request;
        }
        String query = latestUserContent(request.messages());
        if (query == null) {
            return request;
        }
        try {
            List<MemorySearchHit> hits = retrievalService.search(MemorySearchRequest.builder()
                    .tenantId(request.tenantId())
                    .query(query)
                    .maxClassification(maxClassification)
                    .topK(topK)
                    .layer(MemoryLayer.L2)
                    .build());
            if (hits.isEmpty()) {
                return request;
            }
            String fragment = memoryFragment(hits);
            if (fragment == null) {
                return request;
            }
            List<AgentMessage> messages = new ArrayList<>(request.messages().size() + 1);
            messages.add(AgentMessage.system(fragment));
            messages.addAll(request.messages());
            return request.withMessages(messages);
        } catch (RuntimeException ignored) {
            return request;
        }
    }

    private String profileFragment(String tenantId) {
        List<MemoryRecord> profiles = memoryService.query(MemoryQuery.builder()
                .tenantId(tenantId)
                .layer(MemoryLayer.L3)
                .maxClassification(maxClassification)
                .build());
        Instant now = memoryService.clock().instant();
        StringBuilder builder = new StringBuilder(PROFILE_HEADER);
        for (MemoryRecord record : profiles) {
            if (!record.active() || record.expiredAt(now)) {
                continue;
            }
            if (!tenantId.equals(record.tenantId())) {
                continue;
            }
            if (!record.classification().visibleTo(maxClassification)) {
                continue;
            }
            if (!appendLine(builder, "- " + record.content(), maxProfileChars)) {
                break;
            }
        }
        return builder.length() == PROFILE_HEADER.length() ? null : builder.toString();
    }

    private String memoryFragment(List<MemorySearchHit> hits) {
        StringBuilder builder = new StringBuilder(MEMORY_HEADER);
        for (MemorySearchHit hit : hits) {
            MemoryRecord record = hit.memory();
            if (!record.classification().visibleTo(maxClassification)) {
                continue;
            }
            String line = "- [" + record.type().name() + "/" + record.classification().name() + "] "
                    + record.content();
            if (!appendLine(builder, line, maxMemoryContextChars)) {
                break;
            }
        }
        return builder.length() == MEMORY_HEADER.length() ? null : builder.toString();
    }

    /** 在字符预算内追加一行，返回是否完整追加（预算耗尽返回 false）。 */
    private static boolean appendLine(StringBuilder builder, String line, int limit) {
        if (builder.length() >= limit) {
            return false;
        }
        int remaining = limit - builder.length() - 1;
        if (remaining <= 0) {
            return false;
        }
        String content = line.length() <= remaining ? line : line.substring(0, remaining);
        builder.append('\n').append(content);
        return content.length() == line.length();
    }

    private static boolean hasInjectedMemory(List<AgentMessage> messages) {
        if (messages == null) {
            return false;
        }
        for (AgentMessage message : messages) {
            if (message != null && "system".equals(message.role())
                    && message.content() != null && message.content().startsWith(MEMORY_HEADER)) {
                return true;
            }
        }
        return false;
    }

    private static String latestUserContent(List<AgentMessage> messages) {
        if (messages == null) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            AgentMessage message = messages.get(i);
            if (message != null && "user".equals(message.role())
                    && message.content() != null && !message.content().isBlank()) {
                return message.content().trim();
            }
        }
        return null;
    }
}
