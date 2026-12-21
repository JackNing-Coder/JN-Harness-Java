package com.jn.harness.governance.policy;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 策略包管理：持有当前生效的签名策略快照，支持启动加载与运行时热刷新。
 * 签名校验失败时拒绝加载、保留旧策略并记录告警。
 */
public class PolicyManager {

    private static final Logger log = LoggerFactory.getLogger(PolicyManager.class);

    public static final String DEFAULT_SECRET = "jn-harness-policy-secret-v1";

    private final String secret;
    private final AtomicReference<PolicyDocument> current;
    private final List<String> alerts = new CopyOnWriteArrayList<>();

    public PolicyManager() {
        this(DEFAULT_SECRET);
    }

    public PolicyManager(String secret) {
        this(secret, DefaultPolicies.document());
    }

    public PolicyManager(String secret, PolicyDocument initial) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("策略包签名密钥不能为空");
        }
        this.secret = secret;
        this.current = new AtomicReference<>(initial == null ? DefaultPolicies.document() : initial);
    }

    public PolicyDocument current() {
        return current.get();
    }

    /** 将策略文档打包并签名，用于分发、持久化与重启恢复。 */
    public SignedPolicyPackage exportSigned() {
        return sign(current.get());
    }

    public SignedPolicyPackage sign(PolicyDocument document) {
        String payload = JsonUtils.canonicalJson(document);
        return new SignedPolicyPackage(document.version(), payload, PolicySigner.sign(payload, secret));
    }

    /**
     * 加载签名策略包：验签通过后原子热替换；验签失败或内容不可解析时保留旧策略并记录告警。
     */
    public synchronized PolicyDocument applySigned(SignedPolicyPackage pkg) {
        if (pkg == null || pkg.payload() == null || pkg.signature() == null) {
            return rejectInvalid(pkg, "策略包为空或缺少签名字段");
        }
        if (!PolicySigner.verify(pkg.payload(), pkg.signature(), secret)) {
            return rejectInvalid(pkg, "策略包签名校验失败，可能被篡改");
        }
        PolicyDocument parsed;
        try {
            parsed = JsonUtils.fromJson(pkg.payload(), PolicyDocument.class);
        } catch (RuntimeException ex) {
            return rejectInvalid(pkg, "策略包内容解析失败: " + ex.getMessage());
        }
        current.set(parsed);
        log.info("策略包热刷新成功 version={} rules={}", parsed.version(), parsed.rules().size());
        return parsed;
    }

    private PolicyDocument rejectInvalid(SignedPolicyPackage pkg, String reason) {
        String alert = "策略包加载被拒(version=" + (pkg == null ? "unknown" : pkg.version()) + "): " + reason
                + "，已保留旧策略版本 " + current.get().version();
        alerts.add(alert);
        log.warn(alert);
        throw new HarnessException(ErrorCode.VALIDATION_ERROR, alert);
    }

    public List<String> alerts() {
        return List.copyOf(alerts);
    }

    public long currentVersion() {
        return current.get().version();
    }
}
