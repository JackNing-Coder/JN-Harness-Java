package com.jn.harness.app.console.web;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.MemoryCleanupReportDto;
import com.jn.harness.app.console.dto.MemoryCleanupReportEntryDto;
import com.jn.harness.app.console.dto.MemoryCleanupRequest;
import com.jn.harness.app.console.dto.MemoryListDto;
import com.jn.harness.app.console.dto.MemoryRecordDto;
import com.jn.harness.app.console.service.ConsoleMemoryService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 记忆控制台 API：按层级/会话/类型/启停状态浏览四层记忆、查看单条详情、发起租户或会话级清理与查询清理报告。
 * 具体路径声明在含路径参数的通用路径之前。
 */
@RestController
@RequestMapping("/api/console/memories")
public class ConsoleMemoryController {

    private final ConsoleMemoryService service;

    public ConsoleMemoryController(ConsoleMemoryService service) {
        this.service = service;
    }

    @GetMapping
    public MemoryListDto list(HttpServletRequest http,
                              @RequestParam(required = false) String layer,
                              @RequestParam(required = false) String sessionId,
                              @RequestParam(required = false) String type,
                              @RequestParam(required = false, defaultValue = "false") boolean includeInactive) {
        return service.list(ConsoleRequestContext.resolve(http), layer, sessionId, type, includeInactive);
    }

    @PostMapping("/cleanup")
    public MemoryCleanupReportDto cleanup(HttpServletRequest http,
                                          @RequestBody(required = false) MemoryCleanupRequest request) {
        return service.cleanup(ConsoleRequestContext.resolve(http), request);
    }

    @GetMapping("/cleanup/reports")
    public ConsoleListDto<MemoryCleanupReportEntryDto> cleanupReports(HttpServletRequest http) {
        return service.cleanupReports(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/{memoryId}")
    public MemoryRecordDto detail(HttpServletRequest http, @PathVariable String memoryId) {
        return service.detail(ConsoleRequestContext.resolve(http), memoryId);
    }
}
