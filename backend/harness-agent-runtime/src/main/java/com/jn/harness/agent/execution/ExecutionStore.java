package com.jn.harness.agent.execution;

import com.jn.harness.agent.loop.AgentResult;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 执行结果存储：保存每次 Agent 执行的轨迹与结论，查询时强制租户隔离。 */
public class ExecutionStore {

    private final Map<String, AgentResult> results = new ConcurrentHashMap<>();

    public void save(AgentResult result) {
        if (result == null || result.executionId() == null || result.executionId().isBlank()) {
            return;
        }
        results.put(result.executionId(), result);
    }

    public Optional<AgentResult> find(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(results.get(executionId));
    }

    /** 按租户查询执行结果：执行所属租户不匹配时返回空，避免跨租户读取轨迹。 */
    public Optional<AgentResult> findForTenant(String tenantId, String executionId) {
        if (tenantId == null || tenantId.isBlank()) {
            return Optional.empty();
        }
        return find(executionId).filter(result -> tenantId.equals(result.tenantId()));
    }

    public List<AgentResult> listForTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return List.of();
        }
        List<AgentResult> list = new ArrayList<>();
        for (AgentResult result : results.values()) {
            if (tenantId.equals(result.tenantId())) {
                list.add(result);
            }
        }
        list.sort(Comparator.comparing(AgentResult::startedAt,
                Comparator.nullsLast(Comparator.naturalOrder())));
        return list;
    }

    public int size() {
        return results.size();
    }
}
