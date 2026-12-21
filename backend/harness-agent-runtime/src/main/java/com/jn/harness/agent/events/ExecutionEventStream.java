package com.jn.harness.agent.events;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 执行事件流：按执行标识分配严格递增的事件序号，持久化事件历史并支持在任务执行前
 * 按订阅注册顺序同步推送增量事件。订阅者异常与执行隔离，不影响主流程与其他订阅者。
 */
public class ExecutionEventStream {

    private final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();
    private final Map<String, List<AgentEvent>> histories = new ConcurrentHashMap<>();
    private final Map<String, CopyOnWriteArrayList<Consumer<AgentEvent>>> subscribers = new ConcurrentHashMap<>();

    /** 发布事件：补齐递增序号后写入历史，并按注册顺序通知该执行的订阅者。 */
    public AgentEvent publish(AgentEvent draft) {
        if (draft == null || draft.executionId() == null || draft.executionId().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "执行事件缺少执行标识");
        }
        if (draft.type() == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "执行事件缺少事件类型");
        }
        String executionId = draft.executionId();
        AtomicLong counter = counters.computeIfAbsent(executionId, key -> new AtomicLong(0));
        AgentEvent event = draft.withSeq(counter.incrementAndGet());
        List<AgentEvent> history = histories.computeIfAbsent(executionId,
                key -> Collections.synchronizedList(new ArrayList<>()));
        synchronized (history) {
            history.add(event);
        }
        CopyOnWriteArrayList<Consumer<AgentEvent>> listeners = subscribers.get(executionId);
        if (listeners != null) {
            for (Consumer<AgentEvent> listener : listeners) {
                try {
                    listener.accept(event);
                } catch (RuntimeException ignored) {
                    // 单个订阅者异常不得中断事件分发与 Agent 执行
                }
            }
        }
        return event;
    }

    /** 订阅指定执行的事件，返回句柄；关闭后取消订阅。 */
    public AutoCloseable subscribe(String executionId, Consumer<AgentEvent> listener) {
        if (executionId == null || executionId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "订阅事件流缺少执行标识");
        }
        if (listener == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "订阅事件流缺少订阅回调");
        }
        CopyOnWriteArrayList<Consumer<AgentEvent>> listeners =
                subscribers.computeIfAbsent(executionId, key -> new CopyOnWriteArrayList<>());
        listeners.add(listener);
        return () -> {
            CopyOnWriteArrayList<Consumer<AgentEvent>> current = subscribers.get(executionId);
            if (current != null) {
                current.remove(listener);
            }
        };
    }

    /** 返回指定执行已发布事件的不可变快照（按序号顺序）。 */
    public List<AgentEvent> history(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return List.of();
        }
        List<AgentEvent> history = histories.get(executionId);
        if (history == null) {
            return List.of();
        }
        synchronized (history) {
            return List.copyOf(history);
        }
    }

    /** 清理指定执行的事件历史、序号计数与订阅者，用于执行结束后的资源回收。 */
    public void clear(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return;
        }
        histories.remove(executionId);
        counters.remove(executionId);
        subscribers.remove(executionId);
    }
}
