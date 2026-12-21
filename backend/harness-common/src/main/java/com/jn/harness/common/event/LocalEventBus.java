package com.jn.harness.common.event;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** 进程内同步事件总线实现，订阅者异常被捕获隔离。 */
public class LocalEventBus implements EventBus {

    private static final Logger log = LoggerFactory.getLogger(LocalEventBus.class);

    private record Subscription(String type, Consumer<DomainEvent> listener) {
        boolean matches(DomainEvent event) {
            return type == null || type.equals(event.type());
        }
    }

    private final List<Subscription> subscriptions = new CopyOnWriteArrayList<>();

    @Override
    public void publish(DomainEvent event) {
        for (Subscription s : subscriptions) {
            if (!s.matches(event)) {
                continue;
            }
            try {
                s.listener().accept(event);
            } catch (RuntimeException ex) {
                log.warn("事件订阅者处理失败 type={} listener={} error={}", event.type(), s.type(), ex.getMessage());
            }
        }
    }

    @Override
    public void subscribe(String type, Consumer<DomainEvent> listener) {
        subscriptions.add(new Subscription(type, listener));
    }

    @Override
    public void subscribeAll(Consumer<DomainEvent> listener) {
        subscriptions.add(new Subscription(null, listener));
    }
}
