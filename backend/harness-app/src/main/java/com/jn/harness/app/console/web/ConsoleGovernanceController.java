package com.jn.harness.app.console.web;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.GovernanceApprovalConsumeRequest;
import com.jn.harness.app.console.dto.GovernanceApprovalCreateRequest;
import com.jn.harness.app.console.dto.GovernanceApprovalDecisionRequest;
import com.jn.harness.app.console.dto.GovernanceApprovalDto;
import com.jn.harness.app.console.dto.GovernanceCredentialConsumeRequest;
import com.jn.harness.app.console.dto.GovernanceCredentialConsumedDto;
import com.jn.harness.app.console.dto.GovernanceCredentialIssueRequest;
import com.jn.harness.app.console.dto.GovernanceCredentialMetadataDto;
import com.jn.harness.app.console.dto.GovernanceDecideRequest;
import com.jn.harness.app.console.dto.GovernanceDecideResponse;
import com.jn.harness.app.console.dto.GovernanceDecisionDto;
import com.jn.harness.app.console.dto.GovernanceIssuedCredentialDto;
import com.jn.harness.app.console.dto.GovernanceOverviewDto;
import com.jn.harness.app.console.dto.GovernancePolicyDto;
import com.jn.harness.app.console.dto.GovernanceToolDto;
import com.jn.harness.app.console.service.ConsoleGovernanceService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工具治理控制台 API：概览、工具注册表、策略包、判定模拟与日志、一次性凭据与人工审批。
 * 具体路径声明在含路径参数的通用路径之前。
 */
@RestController
@RequestMapping("/api/console/governance")
public class ConsoleGovernanceController {

    private final ConsoleGovernanceService service;

    public ConsoleGovernanceController(ConsoleGovernanceService service) {
        this.service = service;
    }

    @GetMapping("/overview")
    public GovernanceOverviewDto overview(HttpServletRequest http) {
        return service.overview(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/tools")
    public ConsoleListDto<GovernanceToolDto> tools(HttpServletRequest http) {
        return service.tools(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/policies")
    public GovernancePolicyDto policies(HttpServletRequest http) {
        return service.policies(ConsoleRequestContext.resolve(http));
    }

    @PostMapping("/decide")
    public GovernanceDecideResponse decide(HttpServletRequest http,
                                           @RequestBody(required = false) GovernanceDecideRequest request) {
        return service.decide(ConsoleRequestContext.resolve(http), request);
    }

    @GetMapping("/decisions")
    public ConsoleListDto<GovernanceDecisionDto> decisions(HttpServletRequest http) {
        return service.decisions(ConsoleRequestContext.resolve(http));
    }

    @GetMapping("/decisions/{decisionId}")
    public GovernanceDecisionDto decision(HttpServletRequest http, @PathVariable String decisionId) {
        return service.decision(ConsoleRequestContext.resolve(http), decisionId);
    }

    @GetMapping("/credentials")
    public ConsoleListDto<GovernanceCredentialMetadataDto> credentials(HttpServletRequest http) {
        return service.credentials(ConsoleRequestContext.resolve(http));
    }

    @PostMapping("/credentials/consume")
    public GovernanceCredentialConsumedDto consumeCredential(HttpServletRequest http,
                                                             @RequestBody(required = false) GovernanceCredentialConsumeRequest request) {
        return service.consumeCredential(ConsoleRequestContext.resolve(http), request);
    }

    @PostMapping("/credentials")
    public GovernanceIssuedCredentialDto issueCredential(HttpServletRequest http,
                                                         @RequestBody(required = false) GovernanceCredentialIssueRequest request) {
        return service.issueCredential(ConsoleRequestContext.resolve(http), request);
    }

    @GetMapping("/approvals")
    public ConsoleListDto<GovernanceApprovalDto> approvals(HttpServletRequest http) {
        return service.approvals(ConsoleRequestContext.resolve(http));
    }

    @PostMapping("/approvals")
    public GovernanceApprovalDto createApproval(HttpServletRequest http,
                                                @RequestBody(required = false) GovernanceApprovalCreateRequest request) {
        return service.createApproval(ConsoleRequestContext.resolve(http), request);
    }

    @PostMapping("/approvals/{taskId}/approve")
    public GovernanceApprovalDto approveApproval(HttpServletRequest http, @PathVariable String taskId,
                                                 @RequestBody(required = false) GovernanceApprovalDecisionRequest request) {
        return service.approveApproval(ConsoleRequestContext.resolve(http), taskId, request);
    }

    @PostMapping("/approvals/{taskId}/reject")
    public GovernanceApprovalDto rejectApproval(HttpServletRequest http, @PathVariable String taskId,
                                                @RequestBody(required = false) GovernanceApprovalDecisionRequest request) {
        return service.rejectApproval(ConsoleRequestContext.resolve(http), taskId, request);
    }

    @PostMapping("/approvals/{taskId}/consume")
    public GovernanceApprovalDto consumeApproval(HttpServletRequest http, @PathVariable String taskId,
                                                 @RequestBody(required = false) GovernanceApprovalConsumeRequest request) {
        return service.consumeApproval(ConsoleRequestContext.resolve(http), taskId, request);
    }

    @GetMapping("/approvals/{taskId}")
    public GovernanceApprovalDto approval(HttpServletRequest http, @PathVariable String taskId) {
        return service.approval(ConsoleRequestContext.resolve(http), taskId);
    }
}
