package com.jn.harness.session.queue;

import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.infra.port.AtomicStore;
import com.jn.harness.infra.port.QueueItem;
import com.jn.harness.infra.port.QueueStore;
import com.jn.harness.session.model.QueuedCommand;
import com.jn.harness.session.model.SessionCommand;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 会话命令 FIFO 队列：底层复用持久化 QueueStore，队列项以 JSON 负载存储；
 * 通过 AtomicStore 租约保证同一会话同一时刻仅一个消费者，防止重复消费。
 */
public class SessionCommandQueue {

    private final QueueStore queueStore;
    private final AtomicStore atomicStore;
    private final Duration leaseTtl;

    public SessionCommandQueue(QueueStore queueStore, AtomicStore atomicStore, Duration leaseTtl) {
        if (queueStore == null || atomicStore == null) {
            throw new IllegalArgumentException("会话命令队列缺少基础设施依赖");
        }
        if (leaseTtl == null || leaseTtl.isZero() || leaseTtl.isNegative()) {
            throw new IllegalArgumentException("会话租约时间必须为正");
        }
        this.queueStore = queueStore;
        this.atomicStore = atomicStore;
        this.leaseTtl = leaseTtl;
    }

    public static String queueKey(String sessionId) {
        return "session:" + sessionId + ":queue";
    }

    public static String leaseKey(String sessionId) {
        return "session:" + sessionId + ":lease";
    }

    /** 追加命令到队尾，返回带序号的队列条目。 */
    public QueuedCommand enqueue(SessionCommand command) {
        String payload = encode(command);
        long seq = queueStore.append(queueKey(command.sessionId()), payload);
        return new QueuedCommand(seq, command);
    }

    /** 按序号升序返回全部队列条目。 */
    public List<QueuedCommand> list(String sessionId) {
        List<QueueItem> items = queueStore.list(queueKey(sessionId));
        List<QueuedCommand> result = new ArrayList<>(items.size());
        for (QueueItem item : items) {
            result.add(new QueuedCommand(item.seq(), decode(item.payload())));
        }
        return result;
    }

    /** 取队头条目（FIFO 的最小序号项）。 */
    public Optional<QueuedCommand> head(String sessionId) {
        List<QueueItem> items = queueStore.list(queueKey(sessionId));
        if (items.isEmpty()) {
            return Optional.empty();
        }
        QueueItem first = items.get(0);
        return Optional.of(new QueuedCommand(first.seq(), decode(first.payload())));
    }

    public int size(String sessionId) {
        return queueStore.list(queueKey(sessionId)).size();
    }

    public boolean remove(String sessionId, long seq) {
        return queueStore.remove(queueKey(sessionId), seq);
    }

    public void clear(String sessionId) {
        queueStore.clear(queueKey(sessionId));
    }

    // ------------------------------------------------------------------ 租约

    /** 尝试获取会话消费租约：当前持有者相同可续约，否则仅在无租约时占领。 */
    public boolean acquireLease(String sessionId, String owner) {
        if (owner == null || owner.isBlank()) {
            return false;
        }
        String key = leaseKey(sessionId);
        Optional<String> current = atomicStore.getValue(key);
        if (current.isPresent()) {
            if (owner.equals(current.get())) {
                atomicStore.putValue(key, owner, leaseTtl);
                return true;
            }
            return false;
        }
        if (atomicStore.setIfAbsent(key, leaseTtl)) {
            atomicStore.putValue(key, owner, leaseTtl);
            return true;
        }
        return false;
    }

    /** 仅持有者可续约。 */
    public boolean renewLease(String sessionId, String owner) {
        if (owner == null || owner.isBlank()) {
            return false;
        }
        String key = leaseKey(sessionId);
        Optional<String> current = atomicStore.getValue(key);
        if (current.isPresent() && owner.equals(current.get())) {
            atomicStore.putValue(key, owner, leaseTtl);
            return true;
        }
        return false;
    }

    /** 仅持有者可释放租约。 */
    public boolean releaseLease(String sessionId, String owner) {
        if (owner == null || owner.isBlank()) {
            return false;
        }
        return atomicStore.release(leaseKey(sessionId), owner);
    }

    public Optional<String> leaseOwner(String sessionId) {
        return atomicStore.getValue(leaseKey(sessionId));
    }

    // ------------------------------------------------------------------ 编码

    private static String encode(SessionCommand command) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("commandId", command.commandId());
        payload.put("sessionId", command.sessionId());
        payload.put("tenantId", command.tenantId());
        payload.put("userId", command.userId());
        payload.put("agentId", command.agentId());
        payload.put("input", command.input());
        payload.put("traceId", command.traceId());
        payload.put("enqueuedAt", command.enqueuedAt() == null ? null : command.enqueuedAt().toString());
        payload.put("attempts", command.attempts());
        return JsonUtils.toJson(payload);
    }

    private static SessionCommand decode(String payload) {
        Map<String, Object> map = JsonUtils.toMap(payload);
        String enqueuedAt = map.get("enqueuedAt") == null ? null : String.valueOf(map.get("enqueuedAt"));
        int attempts = map.get("attempts") instanceof Number n ? n.intValue() : 1;
        return new SessionCommand(
                str(map.get("commandId")),
                str(map.get("sessionId")),
                str(map.get("tenantId")),
                str(map.get("userId")),
                str(map.get("agentId")),
                str(map.get("input")),
                str(map.get("traceId")),
                enqueuedAt == null || enqueuedAt.isBlank() ? null : Instant.parse(enqueuedAt),
                attempts);
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
