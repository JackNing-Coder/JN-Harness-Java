package com.jn.harness.agent.middleware;

import com.jn.harness.agent.loop.AgentState;
import com.jn.harness.agent.model.ToolCallRequest;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** 工具执行阶段上下文：中间件可标记已接管执行并向其中写入工具观察结果。 */
public final class ActingContext {

    private final AgentState state;
    private final List<ToolCallRequest> requests;
    private final List<ToolObservation> observations = new ArrayList<>();
    private boolean handled;

    public ActingContext(AgentState state, List<ToolCallRequest> requests) {
        this(state, requests, List.of());
    }

    public ActingContext(AgentState state, List<ToolCallRequest> requests,
                         Collection<ToolObservation> initialObservations) {
        this.state = state;
        this.requests = requests == null ? List.of() : List.copyOf(requests);
        if (initialObservations != null) {
            initialObservations.forEach(this::addObservation);
        }
    }

    public AgentState state() {
        return state;
    }

    public List<ToolCallRequest> requests() {
        return requests;
    }

    public List<ToolObservation> observations() {
        return List.copyOf(observations);
    }

    public boolean isHandled() {
        return handled;
    }

    public void markHandled() {
        this.handled = true;
    }

    public void addObservation(ToolObservation observation) {
        if (observation != null) {
            observations.add(observation);
        }
    }

    public void addObservations(Collection<ToolObservation> items) {
        if (items != null) {
            items.forEach(this::addObservation);
        }
    }
}
