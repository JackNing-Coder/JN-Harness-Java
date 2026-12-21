package com.jn.harness.app.console.web;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.SessionCommandSubmitRequest;
import com.jn.harness.app.console.dto.SessionCommandSubmittedDto;
import com.jn.harness.app.console.dto.SessionCreateRequest;
import com.jn.harness.app.console.dto.SessionDetailDto;
import com.jn.harness.app.console.dto.SessionExecutionDto;
import com.jn.harness.app.console.dto.SessionForceEndDto;
import com.jn.harness.app.console.dto.SessionForceEndRequest;
import com.jn.harness.app.console.dto.SessionHeartbeatLossDto;
import com.jn.harness.app.console.dto.SessionHeartbeatRequest;
import com.jn.harness.app.console.dto.SessionRecoverDto;
import com.jn.harness.app.console.dto.SessionSummaryDto;
import com.jn.harness.app.console.service.ConsoleSessionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 会话调度控制台 API：会话列表、演示会话创建、会话详情（当前状态/流转历史/队列与租约/关联执行/恢复事件）、
 * 命令提交、心跳上报、心跳丢失模拟、恢复与强制结束。具体路径声明在含路径参数的通用路径之前。
 */
@RestController
@RequestMapping("/api/console/sessions")
public class ConsoleSessionController {

    private final ConsoleSessionService service;

    public ConsoleSessionController(ConsoleSessionService service) {
        this.service = service;
    }

    @GetMapping
    public ConsoleListDto<SessionSummaryDto> list(HttpServletRequest http) {
        return service.list(ConsoleRequestContext.resolve(http));
    }

    @PostMapping
    public SessionDetailDto create(HttpServletRequest http,
                                   @RequestBody(required = false) SessionCreateRequest request) {
        return service.create(ConsoleRequestContext.resolve(http), request);
    }

    @PostMapping("/{sessionId}/commands")
    public SessionCommandSubmittedDto submitCommand(HttpServletRequest http, @PathVariable String sessionId,
                                                    @RequestBody(required = false) SessionCommandSubmitRequest request) {
        return service.submitCommand(ConsoleRequestContext.resolve(http), sessionId, request);
    }

    @PostMapping("/{sessionId}/heartbeat")
    public SessionExecutionDto heartbeat(HttpServletRequest http, @PathVariable String sessionId,
                                         @RequestBody(required = false) SessionHeartbeatRequest request) {
        return service.heartbeat(ConsoleRequestContext.resolve(http), sessionId, request);
    }

    @PostMapping("/{sessionId}/simulate-heartbeat-loss")
    public SessionHeartbeatLossDto simulateHeartbeatLoss(HttpServletRequest http, @PathVariable String sessionId) {
        return service.simulateHeartbeatLoss(ConsoleRequestContext.resolve(http), sessionId);
    }

    @PostMapping("/{sessionId}/recover")
    public SessionRecoverDto recover(HttpServletRequest http, @PathVariable String sessionId) {
        return service.recover(ConsoleRequestContext.resolve(http), sessionId);
    }

    @PostMapping("/{sessionId}/force-end")
    public SessionForceEndDto forceEnd(HttpServletRequest http, @PathVariable String sessionId,
                                       @RequestBody(required = false) SessionForceEndRequest request) {
        return service.forceEnd(ConsoleRequestContext.resolve(http), sessionId, request);
    }

    @GetMapping("/{sessionId}")
    public SessionDetailDto detail(HttpServletRequest http, @PathVariable String sessionId) {
        return service.detail(ConsoleRequestContext.resolve(http), sessionId);
    }
}
