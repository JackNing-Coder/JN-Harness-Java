package com.jn.harness.app.console.web;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.LlmCacheStatsDto;
import com.jn.harness.app.console.dto.LlmChatRequest;
import com.jn.harness.app.console.dto.LlmChatResponse;
import com.jn.harness.app.console.dto.LlmIssuedKeyDto;
import com.jn.harness.app.console.dto.LlmKeyDto;
import com.jn.harness.app.console.dto.LlmKeyIssueRequest;
import com.jn.harness.app.console.dto.LlmMeteringDto;
import com.jn.harness.app.console.dto.LlmModelsDto;
import com.jn.harness.app.console.dto.LlmOverviewDto;
import com.jn.harness.app.console.dto.LlmQuotaDto;
import com.jn.harness.app.console.dto.LlmRouteExplainRequest;
import com.jn.harness.app.console.dto.LlmRouteExplanationDto;
import com.jn.harness.app.console.service.ConsoleLlmService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * LLM 网关控制台 API：概览、虚拟 Key、模型与场景路由解释、语义缓存统计、配额快照与计量查询。
 * 具体路径声明在含路径参数的通用路径之前。
 */
@RestController
@RequestMapping("/api/console/llm")
public class ConsoleLlmController {

    private final ConsoleLlmService service;

    public ConsoleLlmController(ConsoleLlmService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    public LlmOverviewDto overview(HttpServletRequest http) {
        return service.overview(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/keys")
    public ConsoleListDto<LlmKeyDto> keys(HttpServletRequest http) {
        return service.keys(ConsoleRequestContext.resolve(http));
    }

    @PostMapping("/keys")
    public LlmIssuedKeyDto issueKey(HttpServletRequest http,
                                    @RequestBody(required = false) LlmKeyIssueRequest request) {
        return service.issueKey(ConsoleRequestContext.resolve(http), request);
    }

    @PostMapping("/keys/{keyId}/disable")
    public LlmKeyDto disableKey(HttpServletRequest http, @PathVariable String keyId) {
        return service.disableKey(ConsoleRequestContext.resolve(http), keyId);
    }

    @PostMapping("/keys/{keyId}/enable")
    public LlmKeyDto enableKey(HttpServletRequest http, @PathVariable String keyId) {
        return service.enableKey(ConsoleRequestContext.resolve(http), keyId);
    }

    @GetMapping("/models")
    public LlmModelsDto models(HttpServletRequest http) {
        return service.models(ConsoleRequestContext.resolve(http));
    }

    @PostMapping("/route/explain")
    public LlmRouteExplanationDto explainRoute(HttpServletRequest http,
                                               @RequestBody(required = false) LlmRouteExplainRequest request) {
        return service.explainRoute(ConsoleRequestContext.resolve(http), request);
    }

    @PostMapping("/chat")
    public LlmChatResponse chat(HttpServletRequest http,
                                @RequestBody(required = false) LlmChatRequest request) {
        return service.chat(ConsoleRequestContext.resolve(http), request);
    }

    @GetMapping("/cache/stats")
    public LlmCacheStatsDto cacheStats(HttpServletRequest http) {
        return service.cacheStats(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/quotas")
    public LlmQuotaDto quotas(HttpServletRequest http) {
        return service.quotas(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/metering")
    public LlmMeteringDto metering(HttpServletRequest http,
                                   @RequestParam(required = false) String from,
                                   @RequestParam(required = false) String to,
                                   @RequestParam(required = false) String model,
                                   @RequestParam(required = false) Integer limit) {
        return service.metering(ConsoleRequestContext.resolve(http), from, to, model, limit);
    }
}
