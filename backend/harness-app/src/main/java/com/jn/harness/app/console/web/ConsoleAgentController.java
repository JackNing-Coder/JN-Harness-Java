package com.jn.harness.app.console.web;

import com.jn.harness.app.console.dto.AgentDto;
import com.jn.harness.app.console.dto.AgentEventsDto;
import com.jn.harness.app.console.dto.AgentExecutionDto;
import com.jn.harness.app.console.dto.AgentExecutionRequest;
import com.jn.harness.app.console.dto.AgentExecutionSummaryDto;
import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.service.ConsoleAgentService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Agent 控制台 API：租户 Agent 目录、执行记录列表、触发演示执行、执行详情与按序号增量事件查询。
 * 具体路径声明在含路径参数的通用路径之前。
 */
@RestController
@RequestMapping("/api/console/agents")
public class ConsoleAgentController {

    private final ConsoleAgentService service;

    public ConsoleAgentController(ConsoleAgentService service) {
        this.service = service;
    }

    @GetMapping
    public ConsoleListDto<AgentDto> list(HttpServletRequest http) {
        return service.list(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/executions")
    public ConsoleListDto<AgentExecutionSummaryDto> executions(HttpServletRequest http) {
        return service.executions(ConsoleRequestContext.resolve(http));
    }

    @PostMapping("/executions")
    public AgentExecutionDto submit(HttpServletRequest http,
                                    @RequestBody(required = false) AgentExecutionRequest request) {
        return service.submit(ConsoleRequestContext.resolve(http), request);
    }

    @GetMapping("/executions/{executionId}/events")
    public AgentEventsDto events(HttpServletRequest http, @PathVariable String executionId,
                                 @RequestParam(name = "afterSeq", required = false) Long afterSeq) {
        return service.events(ConsoleRequestContext.resolve(http), executionId, afterSeq);
    }

    @GetMapping("/executions/{executionId}")
    public AgentExecutionDto detail(HttpServletRequest http, @PathVariable String executionId) {
        return service.detail(ConsoleRequestContext.resolve(http), executionId);
    }
}
