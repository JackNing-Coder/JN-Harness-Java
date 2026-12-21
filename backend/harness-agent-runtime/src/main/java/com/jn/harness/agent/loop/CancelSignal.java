package com.jn.harness.agent.loop;

import java.util.concurrent.atomic.AtomicBoolean;

/** 执行取消信号：可在模型或工具调用期间由外部线程置位，执行循环据此尽快终止。 */
public class CancelSignal {

    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    public void cancel() {
        cancelled.set(true);
    }

    public boolean isCancelled() {
        return cancelled.get();
    }
}
