package com.jn.harness.app.console.web;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.ModelConfigDto;
import com.jn.harness.app.console.dto.ModelConfigRequest;
import com.jn.harness.app.console.dto.ModelConfigTestResultDto;
import com.jn.harness.app.console.service.ConsoleModelConfigService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户自定义大模型配置控制台 API：当前租户配置的 CRUD、启停与测试连接。
 * 列表与测试响应仅回显掩码 API Key，变更写 CONSOLE_ACTION 审计。
 */
@RestController
@RequestMapping("/api/console/llm/model-configs")
public class ConsoleModelConfigController {

    private final ConsoleModelConfigService service;

    public ConsoleModelConfigController(ConsoleModelConfigService service) {
        this.service = service;
    }

    @GetMapping
    public ConsoleListDto<ModelConfigDto> list(HttpServletRequest http) {
        return service.list(ConsoleRequestContext.resolve(http));
    }

    @PostMapping
    public ModelConfigDto create(HttpServletRequest http,
                                 @RequestBody(required = false) ModelConfigRequest request) {
        return service.create(ConsoleRequestContext.resolve(http), request);
    }

    @PutMapping("/{configId}")
    public ModelConfigDto update(HttpServletRequest http, @PathVariable String configId,
                                 @RequestBody(required = false) ModelConfigRequest request) {
        return service.update(ConsoleRequestContext.resolve(http), configId, request);
    }

    @DeleteMapping("/{configId}")
    public ModelConfigDto delete(HttpServletRequest http, @PathVariable String configId) {
        return service.delete(ConsoleRequestContext.resolve(http), configId);
    }

    @PostMapping("/{configId}/enable")
    public ModelConfigDto enable(HttpServletRequest http, @PathVariable String configId) {
        return service.enable(ConsoleRequestContext.resolve(http), configId);
    }

    @PostMapping("/{configId}/disable")
    public ModelConfigDto disable(HttpServletRequest http, @PathVariable String configId) {
        return service.disable(ConsoleRequestContext.resolve(http), configId);
    }

    @PostMapping("/{configId}/test")
    public ModelConfigTestResultDto test(HttpServletRequest http, @PathVariable String configId) {
        return service.test(ConsoleRequestContext.resolve(http), configId);
    }
}
