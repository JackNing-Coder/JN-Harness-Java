package com.jn.harness.app.config;

import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.infra.local.LocalQueueStore;
import com.jn.harness.observability.metrics.MetricsService;
import com.jn.harness.session.model.HistoryCompressionOptions;
import com.jn.harness.session.model.PreparedSessionHistory;
import com.jn.harness.session.model.SessionCommand;
import com.jn.harness.session.model.SessionSchedulerOptions;
import com.jn.harness.session.queue.SessionCommandQueue;
import com.jn.harness.session.service.DeterministicHistorySummarizer;
import com.jn.harness.session.service.SessionCommandHandler;
import com.jn.harness.session.service.SessionHistoryService;
import com.jn.harness.session.service.SessionRegistry;
import com.jn.harness.session.service.SessionScheduler;
import com.jn.harness.session.state.LocalSessionStateStore;
import com.jn.harness.session.state.SessionStateStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;

/**
 * 会话调度装配配置：
 * 会话状态存储/命令队列（本地持久化 + 租约）→ 会话注册中心与历史压缩服务 →
 * 会话调度器（FIFO 串行、心跳恢复、并发配额），命令处理对接 Agent 运行时。
 */
@Configuration
public class SessionConfiguration {

    private static final Duration LEASE_TTL = Duration.ofSeconds(30);
    private static final Duration IDLE_TTL = Duration.ofMinutes(30);

    @Bean
    public SessionStateStore sessionStateStore(Environment environment) {
        Path localDir = resolveDir(environment, "harness.storage.local-dir", "jn-harness-local");
        return new LocalSessionStateStore(localDir);
    }

    @Bean
    public SessionCommandQueue sessionCommandQueue(Environment environment) {
        Path queueDir = resolveDir(environment, "harness.storage.queue-dir", "jn-harness-local/queues");
        return new SessionCommandQueue(new LocalQueueStore(queueDir), new LocalAtomicStore(), LEASE_TTL);
    }

    @Bean
    public SessionRegistry sessionRegistry(SessionStateStore sessionStateStore) {
        return new SessionRegistry(sessionStateStore, IDLE_TTL, Clock.systemUTC());
    }

    @Bean
    public SessionHistoryService sessionHistoryService() {
        return new SessionHistoryService(new DeterministicHistorySummarizer(),
                HistoryCompressionOptions.defaults());
    }

    @Bean(destroyMethod = "close")
    public SessionScheduler sessionScheduler(SessionRegistry sessionRegistry, SessionCommandQueue sessionCommandQueue,
                                             SessionHistoryService sessionHistoryService,
                                             AgentRuntimeService agentRuntimeService,
                                             MetricsService metricsService) {
        SessionCommandHandler handler = (command, history) ->
                executeAgent(command, history, agentRuntimeService);
        return new SessionScheduler(sessionRegistry, sessionCommandQueue, sessionHistoryService, handler,
                SessionSchedulerOptions.defaults(), Clock.systemUTC(), metricsService);
    }

    /**
     * 命令处理：将压缩后的会话摘要拼接到新指令前提交 Agent 运行时执行，返回结论；
     * 执行未成功时抛出异常使命令标记失败并保留错误码。
     */
    private static String executeAgent(SessionCommand command, PreparedSessionHistory history,
                                       AgentRuntimeService agentRuntimeService) {
        String input = command.input();
        if (history != null && history.compressed()
                && history.summary() != null && !history.summary().isBlank()) {
            input = SessionHistoryService.SUMMARY_PREFIX + history.summary() + "\n" + input;
        }
        AgentRequest request = AgentRequest.builder()
                .tenantId(command.tenantId())
                .userId(command.userId())
                .agentId(command.agentId())
                .sessionId(command.sessionId())
                .executionId(command.commandId())
                .input(input)
                .traceId(command.traceId())
                .build();
        AgentResult result = agentRuntimeService.execute(request);
        if (!result.succeeded()) {
            String message = result.errorMessage() == null || result.errorMessage().isBlank()
                    ? "Agent 执行未成功: " + result.status().name() : result.errorMessage();
            throw new HarnessException(resolveErrorCode(result.errorCode()), message,
                    Map.<String, Object>of("executionId", command.commandId(),
                            "status", result.status().name()));
        }
        return result.conclusion();
    }

    private static ErrorCode resolveErrorCode(String name) {
        if (name == null || name.isBlank()) {
            return ErrorCode.INTERNAL_ERROR;
        }
        try {
            return ErrorCode.valueOf(name);
        } catch (IllegalArgumentException e) {
            return ErrorCode.INTERNAL_ERROR;
        }
    }

    private static Path resolveDir(Environment environment, String key, String fallback) {
        String configured = environment.getProperty(key);
        if (configured == null || configured.isBlank()) {
            return Path.of(System.getProperty("java.io.tmpdir"), fallback);
        }
        return Path.of(environment.resolvePlaceholders(configured.trim()));
    }
}
