package com.jn.harness.agent.middleware;

/** 工具审批拦截器：当工具治理判定需要人工审批时，允许外部协议层（如 AG-UI 工作台）接管审批等待与确认。 */
public interface ToolApprovalInterceptor {

    /**
     * 在工具调用需要人工审批时被调用。实现应阻塞等待外部确认或超时，并返回最终决策；
     * 返回 null 表示无法处理，由中间件回退为默认的“等待审批”失败观察。
     */
    ToolApprovalDecision onApprovalRequired(ToolApprovalRequest request);
}
