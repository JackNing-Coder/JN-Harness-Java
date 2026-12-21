package com.jn.harness.agent.execution;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.loop.AgentLoop;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.event.AgentEvent;

import java.util.List;
import java.util.Optional;

/** Agent 运行时服务：对外提供执行入口、执行详情查询与事件订阅/查询能力。 */
public class AgentRuntimeService {

    private final AgentLoop loop;
    private final ExecutionStore store;

    public AgentRuntimeService(AgentLoop loop, ExecutionStore store) {
        this.loop = loop;
        this.store = store == null ? new ExecutionStore() : store;
    }

    public AgentResult execute(AgentRequest request) {
        AgentResult result = loop.execute(request);
        store.save(result);
        return result;
    }

    public Optional<AgentResult> findExecution(String executionId) {
        return store.find(executionId);
    }

    public Optional<AgentResult> findExecution(String tenantId, String executionId) {
        return store.findForTenant(tenantId, executionId);
    }

    /** 查询指定执行的事件流历史（需通过租户隔离校验）。 */
    public Optional<List<AgentEvent>> eventsForTenant(String tenantId, String executionId) {
        return store.findForTenant(tenantId, executionId).map(AgentResult::events);
    }

    /** 在任务执行前订阅指定执行的增量事件，返回取消订阅句柄。 */
    public AutoCloseable subscribe(String executionId, java.util.function.Consumer<AgentEvent> listener) {
        return loop.events().subscribe(executionId, listener);
    }

    public AgentLoop loop() {
        return loop;
    }

    public AgentCatalog catalog() {
        return loop.catalog();
    }

    public AgentToolRegistry tools() {
        return loop.tools();
    }

    public ExecutionEventStream events() {
        return loop.events();
    }

    public ExecutionStore store() {
        return store;
    }
}
