package com.jn.harness.common.event;

import java.util.function.Consumer;

/** 模块间事件总线契约，实现方负责异常隔离，单个订阅者失败不得影响发布方。 */
public interface EventBus {

    void publish(DomainEvent event);

    /** 订阅指定类型事件。 */
    void subscribe(String type, Consumer<DomainEvent> listener);

    /** 订阅全部事件。 */
    void subscribeAll(Consumer<DomainEvent> listener);
}
