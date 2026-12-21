package com.jn.harness.app.console.web;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.EvaluationBaselineDto;
import com.jn.harness.app.console.dto.EvaluationChangeDto;
import com.jn.harness.app.console.dto.EvaluationDatasetCreateRequest;
import com.jn.harness.app.console.dto.EvaluationDatasetDto;
import com.jn.harness.app.console.dto.EvaluationOverviewDto;
import com.jn.harness.app.console.dto.EvaluationReportDto;
import com.jn.harness.app.console.dto.EvaluationTaskCreateRequest;
import com.jn.harness.app.console.dto.EvaluationTaskDto;
import com.jn.harness.app.console.dto.EvaluationTrendsDto;
import com.jn.harness.app.console.dto.RegressionMappingCreateRequest;
import com.jn.harness.app.console.dto.RegressionMappingDto;
import com.jn.harness.app.console.dto.RegressionTriggerRequest;
import com.jn.harness.app.console.dto.RegressionTriggerResultDto;
import com.jn.harness.app.console.service.ConsoleEvaluationService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 质量评测控制台 API：概览、数据集、任务与报告、重跑、基线、历史趋势、回归映射与变更门禁。 */
@RestController
@RequestMapping("/api/console/evaluation")
public class ConsoleEvaluationController {

    private final ConsoleEvaluationService service;

    public ConsoleEvaluationController(ConsoleEvaluationService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    public EvaluationOverviewDto overview(HttpServletRequest http) {
        return service.overview(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/datasets")
    public ConsoleListDto<EvaluationDatasetDto> datasets(HttpServletRequest http) {
        return service.datasets(ConsoleRequestContext.resolve(http));
    }

    @PostMapping("/datasets")
    public EvaluationDatasetDto createDataset(HttpServletRequest http,
                                              @RequestBody(required = false) EvaluationDatasetCreateRequest request) {
        return service.createDataset(ConsoleRequestContext.resolve(http), request);
    }

    @GetMapping("/tasks")
    public ConsoleListDto<EvaluationTaskDto> tasks(HttpServletRequest http,
                                                   @RequestParam(required = false) String layer,
                                                   @RequestParam(required = false) String datasetId,
                                                   @RequestParam(required = false) String agentId) {
        return service.tasks(ConsoleRequestContext.resolve(http), layer, datasetId, agentId);
    }

    @PostMapping("/tasks")
    public EvaluationTaskDto createTask(HttpServletRequest http,
                                        @RequestBody(required = false) EvaluationTaskCreateRequest request) {
        return service.createTask(ConsoleRequestContext.resolve(http), request);
    }

    @PostMapping("/tasks/{taskId}/rerun")
    public EvaluationTaskDto rerunTask(HttpServletRequest http, @PathVariable String taskId) {
        return service.rerunTask(ConsoleRequestContext.resolve(http), taskId);
    }

    @GetMapping("/tasks/{taskId}/report")
    public EvaluationReportDto report(HttpServletRequest http, @PathVariable String taskId) {
        return service.report(ConsoleRequestContext.resolve(http), taskId);
    }

    @GetMapping("/tasks/{taskId}")
    public EvaluationTaskDto task(HttpServletRequest http, @PathVariable String taskId) {
        return service.task(ConsoleRequestContext.resolve(http), taskId);
    }

    @GetMapping("/baselines")
    public EvaluationBaselineDto baseline(HttpServletRequest http,
                                          @RequestParam(required = false) String layer,
                                          @RequestParam(required = false) String datasetId,
                                          @RequestParam(required = false) String agentId) {
        return service.baseline(ConsoleRequestContext.resolve(http), layer, datasetId, agentId);
    }

    @GetMapping("/history/trends")
    public EvaluationTrendsDto trends(HttpServletRequest http,
                                      @RequestParam(required = false) String layer,
                                      @RequestParam(required = false) String agentId,
                                      @RequestParam(required = false) String datasetId) {
        return service.trends(ConsoleRequestContext.resolve(http), layer, agentId, datasetId);
    }

    @GetMapping("/regression/mappings")
    public ConsoleListDto<RegressionMappingDto> regressionMappings(HttpServletRequest http) {
        return service.mappings(ConsoleRequestContext.resolve(http));
    }

    @PostMapping("/regression/mappings")
    public RegressionMappingDto registerRegressionMapping(HttpServletRequest http,
                                                          @RequestBody(required = false) RegressionMappingCreateRequest request) {
        return service.registerMapping(ConsoleRequestContext.resolve(http), request);
    }

    @PostMapping("/regression/trigger")
    public RegressionTriggerResultDto triggerRegression(HttpServletRequest http,
                                                        @RequestBody(required = false) RegressionTriggerRequest request) {
        return service.triggerRegression(ConsoleRequestContext.resolve(http), request);
    }

    @GetMapping("/changes/{changeId}")
    public EvaluationChangeDto change(HttpServletRequest http, @PathVariable String changeId) {
        return service.change(ConsoleRequestContext.resolve(http), changeId);
    }
}
