package com.jn.harness.evaluation.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.evaluation.model.EvalTask;
import com.jn.harness.infra.port.QueueItem;
import com.jn.harness.infra.port.QueueStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 评测任务异步分发器：任务标识写入本地队列，由后台工作线程按 FIFO 顺序取出并执行评测，
 * 执行状态与结果保存在评测任务服务中供轮询查询。
 */
public class EvaluationTaskDispatcher implements AutoCloseable {

    public static final String QUEUE_KEY = "evaluation-tasks";

    private static final Logger log = LoggerFactory.getLogger(EvaluationTaskDispatcher.class);
    private static final long DEFAULT_POLL_MILLIS = 10L;

    private final QueueStore queueStore;
    private final EvaluationTaskService taskService;
    private final long pollIntervalMillis;
    private final Thread worker;
    private final AtomicLong processedCount = new AtomicLong();
    private volatile boolean running = true;
    private volatile String activeTaskId;

    public EvaluationTaskDispatcher(QueueStore queueStore, EvaluationTaskService taskService) {
        this(queueStore, taskService, DEFAULT_POLL_MILLIS);
    }

    public EvaluationTaskDispatcher(QueueStore queueStore, EvaluationTaskService taskService,
                                    long pollIntervalMillis) {
        if (queueStore == null || taskService == null) {
            throw new IllegalArgumentException("queueStore 与 taskService 不能为空");
        }
        this.queueStore = queueStore;
        this.taskService = taskService;
        this.pollIntervalMillis = pollIntervalMillis <= 0 ? DEFAULT_POLL_MILLIS : pollIntervalMillis;
        this.worker = new Thread(this::loop, "eval-task-dispatcher");
        this.worker.setDaemon(true);
        this.worker.start();
    }

    /** 提交评测任务到队列，返回队列序号。 */
    public long submit(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "评测任务缺少任务标识",
                    Map.<String, Object>of("field", "taskId"));
        }
        return queueStore.append(QUEUE_KEY, taskId);
    }

    /** 轮询等待指定任务到达终态（COMPLETED/FAILED），超时抛 TIMEOUT。 */
    public EvalTask awaitTask(String tenantId, String taskId, Duration timeout) {
        Duration effective = timeout == null ? Duration.ofSeconds(30) : timeout;
        long deadline = System.nanoTime() + effective.toNanos();
        while (System.nanoTime() < deadline) {
            EvalTask task = taskService.findTask(tenantId, taskId);
            if (task.status().terminal()) {
                return task;
            }
            sleepQuietly(DEFAULT_POLL_MILLIS);
        }
        throw new HarnessException(ErrorCode.TIMEOUT, "等待评测任务完成超时",
                Map.<String, Object>of("taskId", taskId));
    }

    /** 等待队列清空且当前执行中的任务处理完毕，超时抛 TIMEOUT。 */
    public void awaitIdle(Duration timeout) {
        Duration effective = timeout == null ? Duration.ofSeconds(30) : timeout;
        long deadline = System.nanoTime() + effective.toNanos();
        while (System.nanoTime() < deadline) {
            if (activeTaskId == null && queueStore.list(QUEUE_KEY).isEmpty()) {
                return;
            }
            sleepQuietly(DEFAULT_POLL_MILLIS);
        }
        throw new HarnessException(ErrorCode.TIMEOUT, "等待评测队列空闲超时",
                Map.<String, Object>of("queueKey", QUEUE_KEY));
    }

    public long processedCount() {
        return processedCount.get();
    }

    private void loop() {
        while (running) {
            try {
                List<QueueItem> items = queueStore.list(QUEUE_KEY);
                if (items.isEmpty()) {
                    sleepQuietly(pollIntervalMillis);
                    continue;
                }
                for (QueueItem item : items) {
                    if (!running) {
                        return;
                    }
                    activeTaskId = item.payload();
                    queueStore.remove(QUEUE_KEY, item.seq());
                    try {
                        taskService.executeTask(item.payload());
                    } catch (RuntimeException ex) {
                        log.warn("评测任务异步执行异常 taskId={} error={}", item.payload(), ex.getMessage());
                    } finally {
                        activeTaskId = null;
                        processedCount.incrementAndGet();
                    }
                }
            } catch (RuntimeException ex) {
                log.warn("评测任务队列读取失败 error={}", ex.getMessage());
                sleepQuietly(pollIntervalMillis);
            }
        }
    }

    @Override
    public void close() {
        running = false;
        worker.interrupt();
        try {
            worker.join(2000L);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
