package com.jn.harness.governance.policy;

import com.jn.harness.common.util.HashUtils;

import java.nio.charset.StandardCharsets;

/** 策略包 HMAC-SHA256 签名与验签。 */
public final class PolicySigner {

    private PolicySigner() {
    }

    public static String sign(String payload, String secret) {
        return HashUtils.hmacSha256Base64(payload, secret.getBytes(StandardCharsets.UTF_8));
    }

    public static boolean verify(String payload, String signature, String secret) {
        if (payload == null || signature == null || secret == null) {
            return false;
        }
        return HashUtils.constantTimeEquals(sign(payload, secret), signature);
    }
}
