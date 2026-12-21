package com.jn.harness.protocol.sse;

import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.util.JsonUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * SSE 推送器：将内部 {@link ExecutionEventStream} 事件统一映射为外部协议事件并按执行标识分频道推送；
 * 每个事件分配 "executionId:seq" 事件标识，订阅时依据 Last-Event-ID 先回放缺口再接管实时事件，
 * 通过每订阅者序号游标保证断线续传不重复、不遗漏，直至结束事件。
 */
public class SsePushService implements AutoCloseable {

    private final ExecutionEventStream source;
    private final ProtocolEventMapper mapper;
    private final Map<String, Channel> channels = new ConcurrentHashMap<>();

    public SsePushService(ExecutionEventStream source) {
        this(source, new ProtocolEventMapper());
    }

    public SsePushService(ExecutionEventStream source, ProtocolEventMapper mapper) {
        if (source == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "SSE 推送器缺少执行事件流");
        }
        this.source = source;
        this.mapper = mapper == null ? new ProtocolEventMapper() : mapper;
    }

    public ProtocolEventMapper mapper() {
        return mapper;
    }

    /**
     * 订阅指定执行的外部事件：先回放序号大于 Last-Event-ID 的历史事件，再推送后续实时事件。
     *
     * @param executionId 执行标识
     * @param lastEventId 客户端最后收到的事件标识（支持 "executionId:seq" 或纯序号，null 表示从头开始）
     * @param listener    事件回调
     * @return 关闭句柄，关闭后停止推送
     */
    public AutoCloseable subscribe(String executionId, String lastEventId, Consumer<ProtocolEvent> listener) {
        if (executionId == null || executionId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "SSE 订阅缺少执行标识");
        }
        if (listener == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "SSE 订阅缺少事件回调");
        }
        long afterSeq = ProtocolEvent.parseSeq(lastEventId, executionId);
        Channel channel = channels.computeIfAbsent(executionId, Channel::new);
        return channel.subscribe(afterSeq, listener);
    }

    /** 返回指定执行已产生的外部协议事件历史（按序号顺序）。 */
    public List<ProtocolEvent> history(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return List.of();
        }
        List<ProtocolEvent> result = new ArrayList<>();
        for (AgentEvent event : source.history(executionId)) {
            ProtocolEvent mapped = mapper.toProtocolEvent(event);
            if (mapped != null) {
                result.add(mapped);
            }
        }
        return List.copyOf(result);
    }

    /** 当前活跃订阅连接总数（含各执行频道）。 */
    public int activeSubscriberCount() {
        int count = 0;
        for (Channel channel : channels.values()) {
            count += channel.subscriberCount();
        }
        return count;
    }

    /** 格式化单个 SSE 帧：id / event / data 字段加空行结束。 */
    public static String formatFrame(ProtocolEvent event) {
        if (event == null) {
            return "";
        }
        return "id: " + event.eventId() + "\n"
                + "event: " + event.type() + "\n"
                + "data: " + JsonUtils.toJson(event.data()) + "\n\n";
    }

    public static String formatFrames(List<ProtocolEvent> events) {
        StringBuilder builder = new StringBuilder();
        if (events != null) {
            for (ProtocolEvent event : events) {
                builder.append(formatFrame(event));
            }
        }
        return builder.toString();
    }

    @Override
    public void close() {
        for (Channel channel : channels.values()) {
            channel.close();
        }
        channels.clear();
    }

    private final class Channel {

        private final String executionId;
        private final TreeMap<Long, ProtocolEvent> buffer = new TreeMap<>();
        private final List<Subscription> subscribers = new ArrayList<>();
        private AutoCloseable liveHandle;
        private boolean attached;
        private boolean closed;

        private Channel(String executionId) {
            this.executionId = executionId;
        }

        private synchronized AutoCloseable subscribe(long afterSeq, Consumer<ProtocolEvent> listener) {
            if (closed) {
                throw new HarnessException(ErrorCode.CONFLICT, "SSE 频道已关闭: " + executionId,
                        Map.of("executionId", executionId));
            }
            ensureAttached();
            Subscription subscription = new Subscription(listener, afterSeq);
            for (ProtocolEvent event : buffer.tailMap(afterSeq, false).values()) {
                if (event.seq() > subscription.cursor) {
                    subscription.cursor = event.seq();
                    deliver(subscription, event);
                }
            }
            subscribers.add(subscription);
            return () -> unsubscribe(subscription);
        }

        private void ensureAttached() {
            if (attached) {
                return;
            }
            attached = true;
            liveHandle = source.subscribe(executionId, this::onSourceEvent);
            for (AgentEvent event : source.history(executionId)) {
                ProtocolEvent mapped = mapper.toProtocolEvent(event);
                if (mapped != null) {
                    buffer.putIfAbsent(mapped.seq(), mapped);
                }
            }
        }

        private synchronized void onSourceEvent(AgentEvent agentEvent) {
            ProtocolEvent event = mapper.toProtocolEvent(agentEvent);
            if (event == null || buffer.containsKey(event.seq())) {
                return;
            }
            buffer.put(event.seq(), event);
            for (Subscription subscription : subscribers) {
                if (!subscription.active || event.seq() <= subscription.cursor) {
                    continue;
                }
                subscription.cursor = event.seq();
                deliver(subscription, event);
            }
        }

        private void deliver(Subscription subscription, ProtocolEvent event) {
            try {
                subscription.listener.accept(event);
            } catch (RuntimeException ignored) {
                // 单个订阅者异常不影响其他连接与事件分发
            }
        }

        private synchronized void unsubscribe(Subscription subscription) {
            subscription.active = false;
            subscribers.remove(subscription);
        }

        private synchronized int subscriberCount() {
            int count = 0;
            for (Subscription subscription : subscribers) {
                if (subscription.active) {
                    count++;
                }
            }
            return count;
        }

        private synchronized void close() {
            closed = true;
            for (Subscription subscription : subscribers) {
                subscription.active = false;
            }
            subscribers.clear();
            if (liveHandle != null) {
                try {
                    liveHandle.close();
                } catch (Exception ignored) {
                    // 关闭失败不影响清理
                }
                liveHandle = null;
            }
        }
    }

    private static final class Subscription {
        private final Consumer<ProtocolEvent> listener;
        private long cursor;
        private boolean active = true;

        private Subscription(Consumer<ProtocolEvent> listener, long cursor) {
            this.listener = listener;
            this.cursor = cursor;
        }
    }
}
