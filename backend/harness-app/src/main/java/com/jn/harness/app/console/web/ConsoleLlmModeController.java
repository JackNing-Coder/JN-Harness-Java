package com.jn.harness.app.console.web;

import com.jn.harness.app.console.dto.LlmModeDto;
import com.jn.harness.app.console.dto.LlmModeRequest;
import com.jn.harness.app.console.service.ConsoleLlmModeService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 平台默认调用模式控制台 API：读取当前模式与手动切换（stub / openai-compatible）。 */
@RestController
@RequestMapping("/api/console/llm/mode")
public class ConsoleLlmModeController {

    private final ConsoleLlmModeService service;

    public ConsoleLlmModeController(ConsoleLlmModeService service) {
        this.service = service;
    }

    @GetMapping
    public LlmModeDto current(HttpServletRequest http) {
        ConsoleRequestContext.resolve(http);
        return service.current();
    }

    @PutMapping
    public LlmModeDto update(HttpServletRequest http, @RequestBody(required = false) LlmModeRequest request) {
        return service.update(ConsoleRequestContext.resolve(http), request);
    }
}
