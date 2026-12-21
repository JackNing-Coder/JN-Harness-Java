package com.jn.harness.app.console.web;

import com.jn.harness.app.console.dto.ConsoleOverviewDto;
import com.jn.harness.app.console.service.ConsoleOverviewService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 控制台概览 API：返回当前 profile、演示租户、服务令牌开关、演示数据初始化状态
 * 与八大能力域的关键实体计数摘要。
 */
@RestController
@RequestMapping("/api/console")
public class ConsoleOverviewController {

    private final ConsoleOverviewService service;

    public ConsoleOverviewController(ConsoleOverviewService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    public ConsoleOverviewDto overview(HttpServletRequest http) {
        return service.overview(ConsoleRequestContext.resolve(http));
    }
}
