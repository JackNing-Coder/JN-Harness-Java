package com.jn.harness.app.console.web;

import com.jn.harness.app.console.dto.KnowledgeGraphDto;
import com.jn.harness.app.console.dto.KnowledgeOverviewDto;
import com.jn.harness.app.console.dto.KnowledgeRetrieveRequest;
import com.jn.harness.app.console.dto.KnowledgeRetrieveResponse;
import com.jn.harness.app.console.service.ConsoleKnowledgeService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 知识控制台 API：知识概览、主题图谱聚合视图与统一检索证据。 */
@RestController
@RequestMapping("/api/console/knowledge")
public class ConsoleKnowledgeController {

    private final ConsoleKnowledgeService service;

    public ConsoleKnowledgeController(ConsoleKnowledgeService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    public KnowledgeOverviewDto overview(HttpServletRequest http) {
        return service.overview(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/graph")
    public KnowledgeGraphDto graph(HttpServletRequest http,
                                   @RequestParam(required = false) String topic,
                                   @RequestParam(required = false) Integer limit,
                                   @RequestParam(required = false) Integer depth) {
        return service.graph(ConsoleRequestContext.resolve(http), topic, limit, depth);
    }

    @PostMapping("/retrieve")
    public KnowledgeRetrieveResponse retrieve(HttpServletRequest http,
                                              @RequestBody(required = false) KnowledgeRetrieveRequest request) {
        return service.retrieve(ConsoleRequestContext.resolve(http), request);
    }
}
