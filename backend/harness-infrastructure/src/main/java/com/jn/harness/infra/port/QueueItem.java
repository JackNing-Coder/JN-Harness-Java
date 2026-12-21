package com.jn.harness.infra.port;

/** FIFO 队列持久化项，seq 单调递增用于保持原顺序。 */
public record QueueItem(long seq, String payload) {
}
