package com.jn.harness.app.config;

import com.jn.harness.agent.middleware.MemoryInjectionMiddleware;
import com.jn.harness.agent.tools.AgentTool;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.governance.model.Guardrails;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.infra.local.LocalCache;
import com.jn.harness.infra.port.CachePort;
import com.jn.harness.memory.local.HashedMemoryEmbedder;
import com.jn.harness.memory.local.LocalMemoryStore;
import com.jn.harness.memory.port.MemoryEmbedder;
import com.jn.harness.memory.port.MemoryReflectionModel;
import com.jn.harness.memory.service.ConversationContextService;
import com.jn.harness.memory.service.DreamingPipeline;
import com.jn.harness.memory.service.L1ExpiryCleanupTask;
import com.jn.harness.memory.service.MemoryCleanupService;
import com.jn.harness.memory.service.MemoryRetrievalService;
import com.jn.harness.memory.service.MemoryService;
import com.jn.harness.memory.service.SessionIdleNoteService;
import com.jn.harness.memory.tools.MemoryToolCall;
import com.jn.harness.memory.tools.MemoryToolCatalog;
import com.jn.harness.memory.tools.MemoryToolDefinition;
import com.jn.harness.observability.audit.AuditService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

/**
 * 分层记忆系统装配配置：
 * 本地四层记忆存储/确定性哈希嵌入器 → 记忆服务、L1 过期清理任务、闲置日速记、夜间提炼流水线与混合检索服务 →
 * 执行前记忆注入中间件与记忆工具目录（映射为治理工具定义注册到 Agent 工具注册表）。
 */
@Configuration
public class MemoryConfiguration {

    @Bean
    public LocalMemoryStore memoryStore() {
        return new LocalMemoryStore();
    }

    @Bean
    public CachePort memoryCache() {
        return new LocalCache();
    }

    @Bean
    public AuditService auditService() {
        return new AuditService(Clock.systemUTC());
    }

    @Bean
    public MemoryService memoryService(LocalMemoryStore memoryStore) {
        return new MemoryService(memoryStore, Clock.systemUTC());
    }

    @Bean
    public ConversationContextService conversationContextService(CachePort memoryCache) {
        return new ConversationContextService(memoryCache);
    }

    @Bean
    public MemoryCleanupService memoryCleanupService(LocalMemoryStore memoryStore, CachePort memoryCache,
                                                     AuditService auditService) {
        return new MemoryCleanupService(memoryStore, memoryCache, auditService, Clock.systemUTC());
    }

    @Bean
    public MemoryEmbedder memoryEmbedder() {
        return new HashedMemoryEmbedder();
    }

    @Bean
    public MemoryRetrievalService memoryRetrievalService(MemoryService memoryService,
                                                         MemoryEmbedder memoryEmbedder) {
        return new MemoryRetrievalService(memoryService, memoryEmbedder);
    }

    @Bean
    public L1ExpiryCleanupTask l1ExpiryCleanupTask(LocalMemoryStore memoryStore) {
        return new L1ExpiryCleanupTask(memoryStore, Clock.systemUTC());
    }

    @Bean
    public SessionIdleNoteService sessionIdleNoteService(MemoryService memoryService) {
        return new SessionIdleNoteService(memoryService);
    }

    @Bean
    public MemoryReflectionModel memoryReflectionModel() {
        // local 兜底：未接入真实提炼模型时由确定性退化规则完成候选抽取与冲突判决
        return MemoryReflectionModel.unavailable();
    }

    @Bean
    public DreamingPipeline dreamingPipeline(MemoryService memoryService,
                                             MemoryReflectionModel memoryReflectionModel) {
        return new DreamingPipeline(memoryService, memoryReflectionModel);
    }

    @Bean
    public MemoryInjectionMiddleware memoryInjectionMiddleware(MemoryService memoryService,
                                                               MemoryRetrievalService memoryRetrievalService) {
        return new MemoryInjectionMiddleware(memoryService, memoryRetrievalService);
    }

    @Bean
    public MemoryToolCatalog memoryToolCatalog(MemoryService memoryService,
                                               MemoryRetrievalService memoryRetrievalService) {
        return new MemoryToolCatalog(memoryService, memoryRetrievalService);
    }

    /** 将记忆工具目录映射为治理工具定义并注册到 Agent 工具注册表，调用经治理网关执行。 */
    @Bean
    public MemoryToolRegistration memoryToolRegistration(AgentToolRegistry registry,
                                                         MemoryToolCatalog catalog) {
        List<String> registered = new ArrayList<>();
        for (MemoryToolDefinition memoryDefinition : catalog.definitions()) {
            RiskLevel riskLevel = RiskLevel.valueOf(memoryDefinition.riskLevel().name());
            ToolDefinition governanceDefinition = new ToolDefinition(
                    memoryDefinition.toolId(), memoryDefinition.name(), memoryDefinition.description(),
                    memoryDefinition.inputSchema(), riskLevel, Guardrails.of(memoryDefinition.guardrails()),
                    memoryDefinition.resourceScope(), true);
            String toolId = memoryDefinition.toolId();
            AgentTool handler = (arguments, context) -> catalog.execute(toolId, arguments,
                    new MemoryToolCall(context.tenantId(), context.userId(), context.agentId(),
                            null, context.executionId(), context.traceId()));
            registry.register(governanceDefinition, handler);
            registered.add(toolId);
        }
        return new MemoryToolRegistration(registered);
    }
}
