package com.jn.harness.llm.client;

import com.jn.harness.llm.model.ModelCallRequest;
import com.jn.harness.llm.model.ModelResponse;

import java.util.function.Consumer;

/** 上游模型客户端端口：屏蔽具体供应商协议，提供对话与流式调用。 */
public interface ModelClient {

    /** 非流式对话调用。 */
    ModelResponse chat(ModelCallRequest request);

    /** 流式对话调用：逐段回调增量内容并返回完整响应；默认实现退化为一次性回调。 */
    default ModelResponse stream(ModelCallRequest request, Consumer<String> onChunk) {
        ModelResponse response = chat(request);
        if (onChunk != null && response.content() != null && !response.content().isEmpty()) {
            onChunk.accept(response.content());
        }
        return response;
    }
}
