package com.jn.harness.app.console.web;

import com.jn.harness.app.console.dto.ConsoleDemoSeedDto;
import com.jn.harness.app.console.dto.ConsoleScenarioDto;
import com.jn.harness.app.console.service.ConsoleDemoSeedService;
import com.jn.harness.app.console.service.ConsoleScenarioService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 控制台演示 API：按租户初始化演示数据（幂等）与触发预置演示场景。
 * 具体路径声明在含路径参数的通用路径之前。
 */
@RestController
@RequestMapping("/api/console/demo")
public class ConsoleDemoController {

    private final ConsoleDemoSeedService seedService;
    private final ConsoleScenarioService scenarioService;

    public ConsoleDemoController(ConsoleDemoSeedService seedService, ConsoleScenarioService scenarioService) {
        this.seedService = seedService;
        this.scenarioService = scenarioService;
    }

    @PostMapping("/seed")
    public ConsoleDemoSeedDto seed(HttpServletRequest http) {
        return seedService.seed(ConsoleRequestContext.resolve(http));
    }

    @PostMapping("/scenarios/{scenarioId}")
    public ConsoleScenarioDto runScenario(HttpServletRequest http, @PathVariable String scenarioId) {
        return scenarioService.run(ConsoleRequestContext.resolve(http), scenarioId);
    }
}
