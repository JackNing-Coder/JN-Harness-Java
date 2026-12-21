package com.jn.harness.app.config;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.sandbox.docker.DockerSandboxAdapter;
import com.jn.harness.sandbox.local.LocalProcessSandbox;
import com.jn.harness.sandbox.policy.SandboxPolicyInspector;
import com.jn.harness.sandbox.port.SandboxPort;
import com.jn.harness.sandbox.process.DefaultProcessExecutor;
import com.jn.harness.sandbox.process.ProcessExecutor;
import com.jn.harness.sandbox.service.SandboxService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;

/**
 * 沙箱执行装配配置：
 * 策略检查器与子进程执行器 → 按 harness.sandbox.mode 选择本地受限子进程沙箱（local）
 * 或 Docker 隔离容器沙箱（prod）→ 沙箱执行服务输出代码摘要、资源消耗与退出结果审计。
 */
@Configuration
public class SandboxConfiguration {

    @Bean
    public SandboxPolicyInspector sandboxPolicyInspector() {
        return new SandboxPolicyInspector();
    }

    @Bean
    public ProcessExecutor sandboxProcessExecutor() {
        return new DefaultProcessExecutor();
    }

    @Bean
    public SandboxPort sandboxPort(Environment environment, ProcessExecutor sandboxProcessExecutor,
                                   SandboxPolicyInspector sandboxPolicyInspector) {
        String mode = environment.getProperty("harness.sandbox.mode", LocalProcessSandbox.MODE).trim();
        if (DockerSandboxAdapter.MODE.equalsIgnoreCase(mode)) {
            String image = environment.getProperty("harness.sandbox.image");
            return new DockerSandboxAdapter(sandboxProcessExecutor, sandboxPolicyInspector,
                    Clock.systemUTC(), image);
        }
        if (!LocalProcessSandbox.MODE.equalsIgnoreCase(mode)) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "不支持的沙箱模式: " + mode,
                    Map.<String, Object>of("field", "harness.sandbox.mode", "mode", mode));
        }
        Path workRoot = resolveWorkRoot(environment);
        return new LocalProcessSandbox(workRoot, Clock.systemUTC(), sandboxProcessExecutor, sandboxPolicyInspector);
    }

    @Bean
    public SandboxService sandboxService(SandboxPort sandboxPort, AuditService auditService) {
        return new SandboxService(sandboxPort, auditService);
    }

    private static Path resolveWorkRoot(Environment environment) {
        String configured = environment.getProperty("harness.sandbox.work-root");
        if (configured == null || configured.isBlank()) {
            return Path.of(System.getProperty("java.io.tmpdir"), "jn-harness-sandbox");
        }
        return Path.of(environment.resolvePlaceholders(configured.trim()));
    }
}
