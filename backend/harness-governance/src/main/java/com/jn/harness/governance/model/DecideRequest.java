package com.jn.harness.governance.model;

import com.jn.harness.common.trace.TraceContext;

/** 判定请求：主体 + 客体 + 上下文（动作由工具风险等级推导），并携带 trace 与执行标识用于凭据绑定。 */
public record DecideRequest(
        Subject subject,
        ToolObject object,
        DecisionContext context,
        String traceId,
        String executionId) {

    public DecideRequest {
        context = context == null ? DecisionContext.standard() : context;
        traceId = traceId == null || traceId.isBlank() ? TraceContext.currentOrNew() : traceId;
    }

    public static DecideRequest of(Subject subject, ToolObject object) {
        return new DecideRequest(subject, object, DecisionContext.standard(), null, null);
    }

    public static DecideRequest of(Subject subject, ToolObject object, String traceId, String executionId) {
        return new DecideRequest(subject, object, DecisionContext.standard(), traceId, executionId);
    }

    public DecideRequest withContext(DecisionContext newContext) {
        return new DecideRequest(subject, object, newContext, traceId, executionId);
    }
}
