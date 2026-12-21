package com.jn.harness.app.console.web;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.ProtocolA2AChainDto;
import com.jn.harness.app.console.dto.ProtocolA2ATaskDto;
import com.jn.harness.app.console.dto.ProtocolAgUiApprovalDto;
import com.jn.harness.app.console.dto.ProtocolAgUiRunDto;
import com.jn.harness.app.console.dto.ProtocolDemoA2AChainRequest;
import com.jn.harness.app.console.dto.ProtocolDemoApprovalRequest;
import com.jn.harness.app.console.dto.ProtocolOverviewDto;
import com.jn.harness.app.console.dto.ProtocolSseConnectionsDto;
import com.jn.harness.app.console.service.ConsoleProtocolService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 协议适配控制台 API：协议总览、A2A 任务与链查询、A2A 链式协同演示、AG-UI 运行列表与审批演示、
 * SSE 连接统计。具体路径声明在含路径参数的通用路径之前。
 */
@RestController
@RequestMapping("/api/console/protocol")
public class ConsoleProtocolController {

    private final ConsoleProtocolService service;

    public ConsoleProtocolController(ConsoleProtocolService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    public ProtocolOverviewDto overview(HttpServletRequest http) {
        return service.overview(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/a2a/tasks")
    public ConsoleListDto<ProtocolA2ATaskDto> a2aTasks(HttpServletRequest http) {
        return service.a2aTasks(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/a2a/chains")
    public ConsoleListDto<ProtocolA2AChainDto> a2aChains(HttpServletRequest http) {
        return service.a2aChains(ConsoleRequestContext.resolve(http));
    }

    @PostMapping("/demo/a2a-chain")
    public ProtocolA2AChainDto triggerDemoA2AChain(
            HttpServletRequest http,
            @RequestBody(required = false) ProtocolDemoA2AChainRequest request) {
        return service.triggerDemoA2AChain(ConsoleRequestContext.resolve(http), request);
    }

    @PostMapping("/demo/agui-approval")
    public ProtocolAgUiApprovalDto startDemoAgUiApproval(
            HttpServletRequest http,
            @RequestBody(required = false) ProtocolDemoApprovalRequest request) {
        return service.startDemoAgUiApproval(ConsoleRequestContext.resolve(http), request);
    }

    @GetMapping("/agui/runs")
    public ConsoleListDto<ProtocolAgUiRunDto> aguiRuns(HttpServletRequest http) {
        return service.aguiRuns(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/sse/connections")
    public ProtocolSseConnectionsDto sseConnections(HttpServletRequest http) {
        return service.sseConnections(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/a2a/chains/{chainId}")
    public ProtocolA2AChainDto a2aChain(HttpServletRequest http, @PathVariable String chainId) {
        return service.a2aChain(ConsoleRequestContext.resolve(http), chainId);
    }
}
