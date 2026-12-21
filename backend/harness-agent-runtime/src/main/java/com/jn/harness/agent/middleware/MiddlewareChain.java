package com.jn.harness.agent.middleware;

import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.AgentState;
import com.jn.harness.agent.model.ModelRequest;

import java.util.ArrayList;
import java.util.List;

/**
 * Middleware 钩子链：按注册顺序依次触发六个阶段钩子；
 * onModelCall 为变换型钩子，前一个中间件改写的请求依次传递给后续中间件。
 */
public class MiddlewareChain {

    private final List<AgentMiddleware> middlewares = new ArrayList<>();

    public MiddlewareChain() {
    }

    public MiddlewareChain(List<AgentMiddleware> initial) {
        if (initial != null) {
            initial.forEach(this::add);
        }
    }

    public MiddlewareChain add(AgentMiddleware middleware) {
        if (middleware != null) {
            middlewares.add(middleware);
        }
        return this;
    }

    public List<AgentMiddleware> middlewares() {
        return List.copyOf(middlewares);
    }

    public void onAgentStateReady(AgentState state) {
        for (AgentMiddleware middleware : middlewares) {
            middleware.onAgentStateReady(state);
        }
    }

    public void onSystemPrompt(SystemPromptContext context) {
        for (AgentMiddleware middleware : middlewares) {
            middleware.onSystemPrompt(context);
        }
    }

    public void onReasoning(ReasoningContext context) {
        for (AgentMiddleware middleware : middlewares) {
            middleware.onReasoning(context);
        }
    }

    public ModelRequest onModelCall(ModelRequest request) {
        ModelRequest current = request;
        for (AgentMiddleware middleware : middlewares) {
            ModelRequest transformed = middleware.onModelCall(current);
            if (transformed != null) {
                current = transformed;
            }
        }
        return current;
    }

    public void onActing(ActingContext context) {
        for (AgentMiddleware middleware : middlewares) {
            middleware.onActing(context);
        }
    }

    public void onAgent(AgentResult result) {
        for (AgentMiddleware middleware : middlewares) {
            middleware.onAgent(result);
        }
    }
}
