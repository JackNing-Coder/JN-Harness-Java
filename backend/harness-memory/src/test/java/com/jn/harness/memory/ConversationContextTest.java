package com.jn.harness.memory;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.infra.local.LocalCache;
import com.jn.harness.memory.local.LocalConversationSummarizer;
import com.jn.harness.memory.model.ConversationContext;
import com.jn.harness.memory.model.ConversationMessage;
import com.jn.harness.memory.model.ConversationPolicy;
import com.jn.harness.memory.service.ConversationContextService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 6（6.5）长对话上下文缓存与摘要压缩测试：
 * 覆盖阈值内缓存最近消息、消息条数超限压缩摘要并保留最近轮次、字符预算超限压缩后会话可继续处理、
 * 按会话/租户清理缓存互不影响与非法参数拒绝。
 */
class ConversationContextTest {

    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";
    private static final Instant NOW = Instant.parse("2026-03-10T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void cachesRecentMessagesWithoutCompressionWithinThreshold() {
        LocalCache cache = new LocalCache();
        ConversationContextService service = new ConversationContextService(cache,
                new LocalConversationSummarizer(), FIXED_CLOCK, ConversationPolicy.of(4, 800, 2, 200));

        ConversationContext first = service.append(TENANT_A, "s-1", "user", "客户想了解2026Q1收入增长情况");
        assertFalse(first.compressed());
        assertNull(first.summary());
        assertEquals(1, first.recentMessages().size());
        assertEquals(NOW, first.updatedAt());
        assertEquals(NOW, first.recentMessages().get(0).timestamp());
        assertEquals("user", first.recentMessages().get(0).role());

        service.append(TENANT_A, "s-1", "assistant", "我们可以提供季度汇总报告");
        service.append(TENANT_A, "s-1", ConversationMessage.user("报告需要突出利润变化"));
        ConversationContext fourth = service.append(TENANT_A, "s-1", ConversationMessage.assistant("已生成报告初稿"));

        assertEquals(4, fourth.recentMessages().size());
        assertFalse(fourth.compressed());
        assertNull(fourth.summary());
        assertEquals(0, fourth.summarizedMessageCount());
        assertEquals(4, fourth.totalMessageCount());
        int expectedChars = fourth.recentMessages().stream().mapToInt(ConversationMessage::charCount).sum();
        assertEquals(expectedChars, fourth.contextChars());
        assertEquals("assistant", fourth.recentMessages().get(3).role());
        assertFalse(fourth.render().contains("[历史摘要]"));
        assertTrue(fourth.render().contains("客户想了解2026Q1收入增长情况"));

        // 持久化在缓存键 memory:conversation:<tenant>:<session> 下，可重新加载
        String key = ConversationContextService.cacheKey(TENANT_A, "s-1");
        assertTrue(key.startsWith("memory:conversation:"));
        assertTrue(cache.get(key).isPresent());
        ConversationContext loaded = service.load(TENANT_A, "s-1");
        assertEquals(4, loaded.recentMessages().size());
        assertFalse(loaded.compressed());
        assertEquals(fourth.totalMessageCount(), loaded.totalMessageCount());
        assertEquals(fourth.contextChars(), loaded.contextChars());
        assertTrue(service.load(TENANT_A, "unknown-session").recentMessages().isEmpty());
    }

    @Test
    void compressesHistoryIntoSummaryWhenMessageThresholdExceededAndKeepsRecentTurns() {
        LocalCache cache = new LocalCache();
        ConversationPolicy policy = ConversationPolicy.of(4, 1000, 2, 300);
        ConversationContextService service = new ConversationContextService(cache,
                new LocalConversationSummarizer(), FIXED_CLOCK, policy);

        service.append(TENANT_A, "s-1", "user", "第一轮：客户提出需要季度收入汇总报告");
        service.append(TENANT_A, "s-1", "assistant", "第二轮：已确认报告包含收入与利润分析");
        service.append(TENANT_A, "s-1", "user", "第三轮：补充客户偏好简洁结论与图表");
        ConversationContext within = service.append(TENANT_A, "s-1", "assistant", "第四轮：报告初稿已生成并等待确认");
        assertFalse(within.compressed());
        assertEquals(4, within.recentMessages().size());

        // 第 5 条超过阈值 4 → 较早 3 条压缩为摘要，保留最近 2 条原文
        ConversationContext compressed = service.append(TENANT_A, "s-1", "user", "第五轮：请基于最新数据更新报告");
        assertTrue(compressed.compressed());
        assertNotNull(compressed.summary());
        assertTrue(compressed.summary().contains("第一轮"), "摘要应覆盖较早历史: " + compressed.summary());
        assertTrue(compressed.summary().contains("第二轮"));
        assertTrue(compressed.summary().contains("第三轮"));
        assertEquals(3, compressed.summarizedMessageCount());
        assertEquals(2, compressed.recentMessages().size());
        assertEquals(5, compressed.totalMessageCount());
        assertEquals("第四轮：报告初稿已生成并等待确认", compressed.recentMessages().get(0).content());
        assertEquals("第五轮：请基于最新数据更新报告", compressed.recentMessages().get(1).content());
        assertTrue(compressed.contextChars() <= policy.maxChars());
        assertEquals(compressed.summary().length() + compressed.recentMessages().stream()
                .mapToInt(ConversationMessage::charCount).sum(), compressed.contextChars());

        // 摘要置于上下文前部，最近轮次原文在后
        String rendered = compressed.render();
        assertTrue(rendered.startsWith("[历史摘要] "));
        assertTrue(rendered.indexOf("[历史摘要]") < rendered.indexOf("第四轮"));
        assertTrue(rendered.indexOf("第四轮") < rendered.indexOf("第五轮"));

        // 重新加载结果一致
        ConversationContext loaded = service.load(TENANT_A, "s-1");
        assertTrue(loaded.compressed());
        assertEquals(compressed.summary(), loaded.summary());
        assertEquals(2, loaded.recentMessages().size());
        assertEquals(5, loaded.totalMessageCount());

        // 继续追加：未超阈值时仅在原文尾部追加，保留已有摘要
        ConversationContext continued = service.append(TENANT_A, "s-1", "assistant", "第六轮：报告已更新完成");
        assertTrue(continued.compressed());
        assertTrue(continued.recentMessages().stream().anyMatch(m -> m.content().contains("第六轮")));
        assertEquals(3, continued.recentMessages().size());
        assertEquals(6, continued.totalMessageCount());
        assertEquals("第六轮：报告已更新完成", continued.recentMessages().get(2).content());
        assertTrue(continued.contextChars() <= policy.maxChars());

        // 再次超阈值：较早原文合并进已有摘要，仅保留最近 2 条
        service.append(TENANT_A, "s-1", "user", "第七轮：客户确认结论口径");
        ConversationContext recompressed = service.append(TENANT_A, "s-1", "assistant", "第八轮：已归档最终报告");
        assertTrue(recompressed.compressed());
        assertEquals(2, recompressed.recentMessages().size());
        assertEquals(8, recompressed.totalMessageCount());
        assertEquals(6, recompressed.summarizedMessageCount());
        assertEquals("第七轮：客户确认结论口径", recompressed.recentMessages().get(0).content());
        assertEquals("第八轮：已归档最终报告", recompressed.recentMessages().get(1).content());
        assertTrue(recompressed.summary().contains("第四轮"), "二次压缩摘要应合入新增较早原文: " + recompressed.summary());
        assertTrue(recompressed.summary().contains("第六轮"));
        assertTrue(recompressed.contextChars() <= policy.maxChars());
    }

    @Test
    void compressesWhenCharBudgetExceededAndSessionCanContinueProcessing() {
        LocalCache cache = new LocalCache();
        ConversationPolicy policy = ConversationPolicy.of(50, 100, 3, 60);
        ConversationContextService service = new ConversationContextService(cache,
                new LocalConversationSummarizer(), FIXED_CLOCK, policy);

        ConversationContext afterThree = null;
        for (int i = 1; i <= 3; i++) {
            afterThree = service.append(TENANT_A, "s-long", i % 2 == 1 ? "user" : "assistant",
                    "第" + i + "轮消息：客户关注季度收入增长与利润改善情况说明补充内容");
        }
        assertNotNull(afterThree);
        assertFalse(afterThree.compressed());
        assertEquals(3, afterThree.recentMessages().size());
        assertTrue(afterThree.contextChars() <= policy.maxChars());

        // 第 4 条超出字符预算 → 触发压缩并控制预算
        ConversationContext compressed = service.append(TENANT_A, "s-long", "user",
                "第4轮消息：客户关注季度收入增长与利润改善情况说明补充内容");
        assertTrue(compressed.compressed());
        assertNotNull(compressed.summary());
        assertTrue(compressed.contextChars() <= policy.maxChars(),
                "压缩后字符数应不超过预算，实际: " + compressed.contextChars());
        assertTrue(compressed.summarizedMessageCount() >= 1);
        assertEquals(4, compressed.totalMessageCount());
        assertTrue(compressed.recentMessages().get(compressed.recentMessages().size() - 1).content()
                .contains("第4轮消息"));
        assertTrue(compressed.render().indexOf("[历史摘要]") < compressed.render().indexOf("第4轮消息"));

        // 压缩后会话可继续追加处理
        ConversationContext continued = service.append(TENANT_A, "s-long", "assistant",
                "第5轮消息：已按最新预算更新报告结论");
        assertNotNull(continued);
        assertTrue(continued.compressed());
        assertTrue(continued.contextChars() <= policy.maxChars(),
                "继续处理时字符数应继续受预算约束，实际: " + continued.contextChars());
        assertEquals(5, continued.totalMessageCount());
        assertTrue(continued.recentMessages().get(continued.recentMessages().size() - 1).content()
                .contains("第5轮消息"));
        ConversationContext loaded = service.load(TENANT_A, "s-long");
        assertEquals(5, loaded.totalMessageCount());
        assertTrue(loaded.recentMessages().stream().anyMatch(m -> m.content().contains("第5轮消息")));
    }

    @Test
    void clearEvictsOnlyTargetSessionOrTenantAndRejectsInvalidArguments() {
        LocalCache cache = new LocalCache();
        ConversationContextService service = new ConversationContextService(cache,
                new LocalConversationSummarizer(), FIXED_CLOCK,
                ConversationPolicy.of(10, 1000, 2, 200));

        service.append(TENANT_A, "s-1", "user", "租户A会话1消息");
        service.append(TENANT_A, "s-2", "user", "租户A会话2消息");
        service.append(TENANT_B, "s-1", "user", "租户B会话1消息");

        assertTrue(service.clear(TENANT_A, "s-1"));
        assertFalse(service.clear(TENANT_A, "s-1"));
        assertTrue(service.load(TENANT_A, "s-1").recentMessages().isEmpty());
        assertFalse(service.load(TENANT_A, "s-2").recentMessages().isEmpty());
        assertFalse(service.load(TENANT_B, "s-1").recentMessages().isEmpty());

        service.append(TENANT_A, "s-1", "user", "租户A会话1新消息");
        assertEquals(2, service.clearTenant(TENANT_A));
        assertTrue(service.load(TENANT_A, "s-1").recentMessages().isEmpty());
        assertTrue(service.load(TENANT_A, "s-2").recentMessages().isEmpty());
        assertFalse(service.load(TENANT_B, "s-1").recentMessages().isEmpty());
        assertTrue(cache.get(ConversationContextService.cacheKey(TENANT_A, "s-2")).isEmpty());
        assertTrue(cache.get(ConversationContextService.cacheKey(TENANT_B, "s-1")).isPresent());
        assertEquals(0, service.clearTenant(TENANT_A));

        assertValidation(() -> service.append(" ", "s-1", "user", "消息"), "tenantId");
        assertValidation(() -> service.append(TENANT_A, null, "user", "消息"), "sessionId");
        assertValidation(() -> service.append(TENANT_A, "s-1", "user", "  "), "content");
        assertValidation(() -> service.append(TENANT_A, "s-1", " ", "消息"), "role");
        assertValidation(() -> ConversationPolicy.of(0, 100, 2, 50), "maxMessages");
        assertValidation(() -> ConversationPolicy.of(4, 0, 2, 50), "maxChars");
        assertValidation(() -> ConversationPolicy.of(4, 100, 0, 50), "keepRecentMessages");
        assertValidation(() -> ConversationPolicy.of(4, 100, 2, 0), "summaryMaxChars");
    }

    private static void assertValidation(Runnable action, String expectedField) {
        try {
            action.run();
            throw new AssertionError("应当抛出校验异常，字段: " + expectedField);
        } catch (HarnessException ex) {
            assertEquals(ErrorCode.VALIDATION_ERROR, ex.errorCode());
            assertTrue(String.valueOf(ex.detail("field").orElse("")).contains(expectedField),
                    "异常字段应为 " + expectedField + "，实际: " + ex.detail("field"));
        }
    }
}
