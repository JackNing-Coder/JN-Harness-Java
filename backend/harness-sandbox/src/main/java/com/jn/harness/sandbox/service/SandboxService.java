package com.jn.harness.sandbox.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.sandbox.model.SandboxAuditRecord;
import com.jn.harness.sandbox.model.SandboxRequest;
import com.jn.harness.sandbox.model.SandboxResult;
import com.jn.harness.sandbox.port.SandboxPort;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 沙箱执行服务：委托沙箱端口执行并输出审计记录（代码摘要、资源消耗、退出结果与越权信息），
 * 有 AuditService 时同步追加 SANDBOX_EXECUTION 审计链路记录。
 */
public class SandboxService {

    public static final String AUDIT_CATEGORY = "SANDBOX_EXECUTION";

    private final SandboxPort port;
    private final AuditService auditService;
    private final List<SandboxAuditRecord> auditRecords = new CopyOnWriteArrayList<>();

    public SandboxService(SandboxPort port) {
        this(port, null);
    }

    public SandboxService(SandboxPort port, AuditService auditService) {
        if (port == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "沙箱服务缺少执行端口",
                    Map.<String, Object>of("field", "port"));
        }
        this.port = port;
        this.auditService = auditService;
    }

    public SandboxResult execute(SandboxRequest request) {
        if (request == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "沙箱执行请求不能为空",
                    Map.<String, Object>of("field", "request"));
        }
        SandboxResult result = port.execute(request);
        SandboxAuditRecord record = result.audit();
        if (record == null) {
            throw new HarnessException(ErrorCode.INTERNAL_ERROR, "沙箱执行缺少审计记录",
                    Map.<String, Object>of("field", "audit"));
        }
        auditRecords.add(record);
        if (auditService != null) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("sandboxId", record.sandboxId());
            detail.put("mode", record.mode());
            detail.put("language", record.language());
            detail.put("codeDigest", record.codeDigest());
            detail.put("codeLength", record.codeLength());
            detail.put("durationMillis", record.durationMillis());
            detail.put("memoryLimitMb", record.memoryLimitMb());
            detail.put("cpuLimit", record.cpuLimit());
            detail.put("timeoutMillis", record.timeoutMillis());
            detail.put("exitCode", record.exitCode());
            detail.put("status", record.status().name());
            detail.put("timedOut", record.timedOut());
            detail.put("resourceExceeded", record.resourceExceeded());
            detail.put("violations", record.violations().stream()
                    .map(v -> v.type() + ": " + v.detail()).toList());
            detail.put("stdoutBytes", record.stdoutBytes());
            detail.put("stderrBytes", record.stderrBytes());
            detail.put("startedAt", record.startedAt() == null ? "" : record.startedAt().toString());
            detail.put("finishedAt", record.finishedAt() == null ? "" : record.finishedAt().toString());
            auditService.appendSimple(record.executionId(), record.tenantId(), record.userId(),
                    record.agentId(), AUDIT_CATEGORY,
                    "沙箱执行结束: " + record.status().name() + "（退出码 " + record.exitCode() + "）", detail);
        }
        return result;
    }

    public SandboxPort port() {
        return port;
    }

    public List<SandboxAuditRecord> auditRecords() {
        return List.copyOf(auditRecords);
    }
}
