package com.jn.harness.sandbox.policy;

import com.jn.harness.sandbox.model.SandboxViolation;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 沙箱策略检查器：执行前静态扫描待执行代码，识别网络访问、受限路径、进程执行与敏感信息访问，
 * 命中即阻止代码进入执行阶段。local 与 docker 适配共用同一策略检查。
 */
public class SandboxPolicyInspector {

    private static final Pattern STRING_LITERAL = Pattern.compile("\"([^\"\\r\\n]*)\"");

    private static final List<Rule> RULES = List.of(
            new Rule(SandboxViolation.TYPE_NETWORK_ACCESS, "禁止网络访问：命中网络调用",
                    Pattern.compile("\\bjava\\s*\\.\\s*net\\s*\\.|\\bnew\\s+Socket\\s*\\(|\\bSocket\\s*\\(|"
                            + "\\bServerSocket\\b|\\bDatagramSocket\\b|\\bHttpClient\\b|\\bHttpURLConnection\\b|"
                            + "\\bURLConnection\\b|\\bInetAddress\\b|\\bnew\\s+URL\\s*\\(")),
            new Rule(SandboxViolation.TYPE_PROCESS_EXECUTION, "禁止启动外部进程：命中进程执行调用",
                    Pattern.compile("Runtime\\s*\\.\\s*getRuntime\\s*\\(\\s*\\)\\s*\\.\\s*exec\\b|"
                            + "\\bProcessBuilder\\b|\\bProcessHandle\\b")),
            new Rule(SandboxViolation.TYPE_SENSITIVE_ACCESS, "禁止读取宿主敏感信息：命中系统属性或环境变量访问",
                    Pattern.compile("System\\s*\\.\\s*getenv\\b|System\\s*\\.\\s*getProperties\\b|"
                            + "System\\s*\\.\\s*getProperty\\b")));

    private record Rule(String type, String detailPrefix, Pattern pattern) {
    }

    /** 扫描代码并返回越权清单（去重且保持发现顺序，空清单表示通过策略检查）。 */
    public List<SandboxViolation> inspect(String code) {
        List<SandboxViolation> violations = new ArrayList<>();
        if (code == null || code.isBlank()) {
            return violations;
        }
        for (Rule rule : RULES) {
            if (rule.pattern().matcher(code).find()) {
                add(violations, new SandboxViolation(rule.type(), rule.detailPrefix()));
            }
        }
        Matcher literals = STRING_LITERAL.matcher(code);
        while (literals.find()) {
            String literal = literals.group(1);
            if (isRestrictedPathLiteral(literal)) {
                add(violations, new SandboxViolation(SandboxViolation.TYPE_RESTRICTED_PATH,
                        "禁止访问受限目录：命中路径字面量 " + literal));
            }
        }
        return violations;
    }

    private static boolean isRestrictedPathLiteral(String literal) {
        if (literal == null || literal.isEmpty()) {
            return false;
        }
        if (literal.startsWith("/")) {
            return true;
        }
        if (literal.matches("^[A-Za-z]:\\\\.*")) {
            return true;
        }
        if (literal.startsWith("~/") || literal.startsWith("~\\")) {
            return true;
        }
        if (literal.startsWith("\\\\")) {
            return true;
        }
        return literal.equals("..") || literal.contains("../") || literal.contains("..\\");
    }

    private static void add(List<SandboxViolation> violations, SandboxViolation violation) {
        boolean exists = violations.stream().anyMatch(v -> v.type().equals(violation.type())
                && v.detail().equals(violation.detail()));
        if (!exists) {
            violations.add(violation);
        }
    }
}
