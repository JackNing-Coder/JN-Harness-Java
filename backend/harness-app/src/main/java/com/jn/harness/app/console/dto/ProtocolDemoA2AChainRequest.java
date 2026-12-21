package com.jn.harness.app.console.dto;

/** A2A 链式协同演示触发请求：输入内容与可选预算，缺省时使用内置演示输入与默认预算。 */
public record ProtocolDemoA2AChainRequest(
        String input,
        Long budget) {
}
