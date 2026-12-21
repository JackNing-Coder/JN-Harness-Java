package com.jn.harness.llm.routing;

/** 模型提供方类型及其 OpenAI 兼容默认端点。 */
public enum ModelProvider {

    DEEPSEEK("https://api.deepseek.com/v1"),
    QWEN("https://dashscope.aliyuncs.com/compatible-mode/v1"),
    SGLANG_TRITON("http://localhost:8000/v1"),
    LOCAL_STUB("stub://local");

    private final String defaultBaseUrl;

    ModelProvider(String defaultBaseUrl) {
        this.defaultBaseUrl = defaultBaseUrl;
    }

    public String defaultBaseUrl() {
        return defaultBaseUrl;
    }
}
