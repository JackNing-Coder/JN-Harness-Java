package com.jn.harness.app.config;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.governance.decay.DecayService;
import com.jn.harness.governance.facade.GovernanceFacade;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.trace.Tracer;
import com.jn.harness.protocol.a2a.A2AChainCoordinator;
import com.jn.harness.protocol.a2a.A2ATaskService;
import com.jn.harness.protocol.a2a.AgentCardService;
import com.jn.harness.protocol.agui.AgUiBridge;
import com.jn.harness.protocol.agui.AgUiRunService;
import com.jn.harness.protocol.mcp.McpClient;
import com.jn.harness.protocol.mcp.McpServer;
import com.jn.harness.protocol.mcp.McpToolImporter;
import com.jn.harness.protocol.sse.ProtocolEventMapper;
import com.jn.harness.protocol.sse.SsePushService;
import com.jn.harness.protocol.support.ProtocolCallGuard;
import com.jn.harness.protocol.support.ProtocolTimeoutConfig;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 协议适配层装配配置：
 * 统一协议超时配置 → 事件映射与 SSE 推送器 → MCP Server/Client 与外部工具导入器 →
 * A2A Agent Card/任务服务/链式协同以及权限衰减服务 → AG-UI 双向事件桥与异步运行服务。
 * AG-UI 事件桥同时作为工具审批拦截器注入 Agent 治理中间件链。
 */
@Configuration
public class ProtocolConfiguration {

    @Bean
    public ProtocolTimeoutConfig protocolTimeoutConfig(
            @Value("${harness.protocol.mcp-timeout-ms:5000}") long mcpTimeoutMs,
            @Value("${harness.protocol.a2a-timeout-ms:240000}") long a2aTimeoutMs,
            @Value("${harness.protocol.agui-timeout-ms:5000}") long aguiTimeoutMs,
            @Value("${harness.protocol.approval-wait-timeout-ms:30000}") long approvalWaitTimeoutMs) {
        return ProtocolTimeoutConfig.of(mcpTimeoutMs, a2aTimeoutMs, aguiTimeoutMs, approvalWaitTimeoutMs);
    }

    @Bean
    public ProtocolEventMapper protocolEventMapper() {
        return new ProtocolEventMapper();
    }

    @Bean(destroyMethod = "close")
    public SsePushService ssePushService(ExecutionEventStream executionEventStream,
                                         ProtocolEventMapper protocolEventMapper) {
        return new SsePushService(executionEventStream, protocolEventMapper);
    }

    @Bean(destroyMethod = "close")
    public ProtocolCallGuard mcpServerCallGuard() {
        return new ProtocolCallGuard("mcp-server");
    }

    @Bean(destroyMethod = "close")
    public ProtocolCallGuard mcpClientCallGuard() {
        return new ProtocolCallGuard("mcp-client");
    }

    @Bean(destroyMethod = "close")
    public ProtocolCallGuard a2aCallGuard() {
        return new ProtocolCallGuard("a2a");
    }

    @Bean
    public McpServer mcpServer(AgentToolRegistry agentToolRegistry,
                               @Qualifier("mcpServerCallGuard") ProtocolCallGuard callGuard,
                               ProtocolTimeoutConfig protocolTimeoutConfig, Tracer tracer) {
        return new McpServer(agentToolRegistry, callGuard, protocolTimeoutConfig.mcpTimeout(), tracer);
    }

    @Bean
    public McpClient mcpClient(@Qualifier("mcpClientCallGuard") ProtocolCallGuard callGuard,
                               ProtocolTimeoutConfig protocolTimeoutConfig) {
        return new McpClient(callGuard, protocolTimeoutConfig.mcpTimeout());
    }

    @Bean
    public McpToolImporter mcpToolImporter(McpClient mcpClient, AgentToolRegistry agentToolRegistry,
                                           ExecutionEventStream executionEventStream,
                                           AuditService auditService,
                                           ProtocolTimeoutConfig protocolTimeoutConfig, Tracer tracer) {
        return new McpToolImporter(mcpClient, agentToolRegistry, executionEventStream, auditService,
                protocolTimeoutConfig.mcpTimeout(), tracer);
    }

    @Bean
    public DecayService decayService() {
        return new DecayService();
    }

    @Bean
    public AgentCardService agentCardService(AgentCatalog agentCatalog) {
        return new AgentCardService(agentCatalog);
    }

    @Bean
    public A2ATaskService a2aTaskService(AgentRuntimeService agentRuntimeService, DecayService decayService,
                                         @Qualifier("a2aCallGuard") ProtocolCallGuard callGuard,
                                         ProtocolTimeoutConfig protocolTimeoutConfig, Tracer tracer) {
        return new A2ATaskService(agentRuntimeService, decayService, callGuard,
                protocolTimeoutConfig.a2aTimeout(), tracer);
    }

    @Bean
    public A2AChainCoordinator a2aChainCoordinator(A2ATaskService a2aTaskService) {
        return new A2AChainCoordinator(a2aTaskService);
    }

    @Bean
    public AgUiBridge agUiBridge(ExecutionEventStream executionEventStream, GovernanceFacade governanceFacade,
                                 ProtocolTimeoutConfig protocolTimeoutConfig) {
        return new AgUiBridge(executionEventStream, governanceFacade, protocolTimeoutConfig);
    }

    @Bean(destroyMethod = "close")
    public AgUiRunService agUiRunService(AgentRuntimeService agentRuntimeService, AgUiBridge agUiBridge) {
        return new AgUiRunService(agentRuntimeService, agUiBridge);
    }
}
