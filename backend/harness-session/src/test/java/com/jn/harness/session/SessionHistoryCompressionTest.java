package com.jn.harness.session;

import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.infra.local.LocalQueueStore;
import com.jn.harness.session.model.CommandExecutionResult;
import com.jn.harness.session.model.CommandStatus;
import com.jn.harness.session.model.HistoryCompressionOptions;
import com.jn.harness.session.model.PreparedSessionHistory;
import com.jn.harness.session.model.SessionCommandRequest;
import com.jn.harness.session.model.SessionHistoryMessage;
import com.jn.harness.session.model.SessionSchedulerOptions;
import com.jn.harness.session.queue.SessionCommandQueue;
import com.jn.harness.session.service.DeterministicHistorySummarizer;
import com.jn.harness.session.service.SessionCommandHandler;
import com.jn.harness.session.service.SessionHistoryService;
import com.jn.harness.session.service.SessionRegistry;
import com.jn.harness.session.service.SessionScheduler;
import com.jn.harness.session.state.LocalSessionStateStore;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 8.4 验证：会话历史超限摘要压缩、压缩后上下文在预算内、新指令正常处理。 */
class SessionHistoryCompressionTest {

    @Test
    void compressionSummarizesEarlyRoundsAndKeepsBudget() {
        HistoryCompressionOptions options = HistoryCompressionOptions.builder()
                .maxContextTokens(160)
                .compressionTriggerTokens(100)
                .keepRecentMessages(2)
                .summaryMaxChars(80)
                .build();
        SessionHistoryService history = new SessionHistoryService(new DeterministicHistorySummarizer(), options);
        String sessionId = "s-history";

        // 多轮长对话（每轮约 45 token）
        PreparedSessionHistory first = history.prepareForCommand(sessionId,
                "第一轮：请分析本月质检指标变化原因并给出结论与证据");
        assertFalse(first.compressed());
        assertEquals(1, first.messages().size());
        history.recordAssistantMessage(sessionId,
                "第一轮回复：质检通过率下降主要来自批次 B 的设备参数漂移，已附证据编号 E-1001 与 E-1002");

        PreparedSessionHistory second = history.prepareForCommand(sessionId,
                "第二轮：请针对批次 B 给出排查步骤与责任部门建议");
        assertFalse(second.compressed(), "未超触发阈值时不压缩");
        assertEquals(3, second.messages().size());
        history.recordAssistantMessage(sessionId,
                "第二轮回复：建议先核查设备校准记录，再复核工艺参数，责任部门为质量工程部与生产制造部");

        // 第三轮触发压缩：早期轮次合并为摘要，保留最近 2 条（上轮回复 + 新指令）
        PreparedSessionHistory third = history.prepareForCommand(sessionId,
                "第三轮：请输出最终改进建议");
        assertTrue(third.compressed(), "超过触发阈值应压缩早期轮次");
        assertFalse(third.summary().isBlank());
        assertTrue(third.messages().get(0).role().equals(SessionHistoryMessage.ROLE_SYSTEM),
                "压缩后上下文首条应为早期摘要系统消息");
        assertTrue(third.messages().get(0).content().contains("【早期对话摘要】"));
        assertTrue(third.messages().stream().anyMatch(m -> m.content().contains("第三轮：请输出最终改进建议")),
                "新指令必须保留在上下文中");
        assertTrue(third.estimatedTokens() <= options.maxContextTokens(),
                "压缩后估算 token 不得超过上下文预算，实际=" + third.estimatedTokens());
        assertEquals(third.tokenBudget(), options.maxContextTokens());
        assertFalse(history.summaryOf(sessionId).isBlank());
    }

    @Test
    void oversizedConversationIsShrunkWithinBudget() {
        HistoryCompressionOptions options = HistoryCompressionOptions.builder()
                .maxContextTokens(100)
                .compressionTriggerTokens(60)
                .keepRecentMessages(3)
                .summaryMaxChars(150)
                .build();
        SessionHistoryService history = new SessionHistoryService(new DeterministicHistorySummarizer(), options);
        String sessionId = "s-big";
        for (int i = 1; i <= 4; i++) {
            history.prepareForCommand(sessionId, "第" + i + "轮：" + "请继续分析系统性能瓶颈与优化空间".repeat(4));
            history.recordAssistantMessage(sessionId, "第" + i + "轮回复：" + "已定位数据库慢查询与缓存穿透问题".repeat(4));
        }
        PreparedSessionHistory prepared = history.prepareForCommand(sessionId, "最后一轮：给出优化清单");
        assertTrue(prepared.compressed());
        assertTrue(prepared.estimatedTokens() <= options.maxContextTokens(),
                "估算 token 必须在预算内，实际=" + prepared.estimatedTokens());
        assertTrue(prepared.messages().stream().anyMatch(m -> m.content().contains("最后一轮：给出优化清单")));
        assertTrue(prepared.summary().length() <= options.summaryMaxChars());
    }

    @Test
    void compressedHistoryFeedsNextCommandExecution() throws Exception {
        HistoryCompressionOptions historyOptions = HistoryCompressionOptions.builder()
                .maxContextTokens(150)
                .compressionTriggerTokens(60)
                .keepRecentMessages(1)
                .summaryMaxChars(100)
                .build();
        SessionHistoryService historyService = new SessionHistoryService(
                new DeterministicHistorySummarizer(), historyOptions);
        SessionSchedulerOptions schedulerOptions = SessionSchedulerOptions.builder()
                .heartbeatInterval(Duration.ofMillis(50))
                .build();
        SessionRegistry registry = new SessionRegistry(new LocalSessionStateStore(), schedulerOptions.idleTtl(),
                Clock.systemUTC());
        SessionCommandQueue queue = new SessionCommandQueue(new LocalQueueStore(), new LocalAtomicStore(),
                schedulerOptions.leaseTtl());

        List<PreparedSessionHistory> historiesSeen = new CopyOnWriteArrayList<>();
        SessionCommandHandler handler = (command, history) -> {
            historiesSeen.add(history);
            if (command.input().startsWith("第一轮")) {
                return "第一轮回复：" + "已完成质检指标分析，通过率下降源于设备参数漂移，已收集证据 E-1001 与 E-1002".repeat(3);
            }
            return "已处理新指令：" + command.input();
        };
        try (SessionScheduler scheduler = new SessionScheduler(registry, queue, historyService, handler,
                schedulerOptions, Clock.systemUTC())) {
            CompletableFuture<CommandExecutionResult> first = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-a").sessionId("s-exec").commandId("cmd-1")
                    .input("第一轮：分析质检指标").build());
            assertEquals(CommandStatus.COMPLETED, first.get(5, TimeUnit.SECONDS).status());

            CompletableFuture<CommandExecutionResult> second = scheduler.submit(SessionCommandRequest.builder()
                    .tenantId("tenant-a").sessionId("s-exec").commandId("cmd-2")
                    .input("第二轮：输出改进建议").build());
            CommandExecutionResult result = second.get(5, TimeUnit.SECONDS);
            assertEquals(CommandStatus.COMPLETED, result.status());
            assertEquals("已处理新指令：第二轮：输出改进建议", result.output(), "压缩后新指令仍被正常处理");

            assertEquals(2, historiesSeen.size());
            PreparedSessionHistory secondHistory = historiesSeen.get(1);
            assertTrue(secondHistory.compressed(), "第二轮执行上下文应已压缩早期历史");
            assertTrue(secondHistory.summary().contains("第一轮"), "摘要应包含早期轮次信息");
            assertTrue(secondHistory.messages().stream().anyMatch(m -> m.content().contains("第二轮：输出改进建议")));
            assertTrue(secondHistory.estimatedTokens() <= historyOptions.maxContextTokens(),
                    "接入新命令执行时上下文仍在预算内，实际=" + secondHistory.estimatedTokens());
        }
    }

    @Test
    void tokenEstimationCountsNonAsciiAndAscii() {
        assertEquals(0, SessionHistoryService.estimateText(null));
        assertEquals(0, SessionHistoryService.estimateText(""));
        // 4 个 ASCII 字符 = 1 token；1 个 ASCII 字符向上取整 = 1 token
        assertEquals(1, SessionHistoryService.estimateText("abcd"));
        assertEquals(1, SessionHistoryService.estimateText("a"));
        // 3 个中文字符 = 3 token
        assertEquals(3, SessionHistoryService.estimateText("中文测"));
        // 混合：2 中文 + 4 ASCII = 3 token
        assertEquals(3, SessionHistoryService.estimateText("测试abcd"));
    }
}
