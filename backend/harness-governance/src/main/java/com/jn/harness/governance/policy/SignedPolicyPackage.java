package com.jn.harness.governance.policy;

/** 经过签名的策略包：payload 为规范化 JSON 文档，signature 为 HMAC-SHA256 签名。 */
public record SignedPolicyPackage(long version, String payload, String signature) {
}
