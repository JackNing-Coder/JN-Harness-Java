package com.jn.harness.app.web;

import com.jn.harness.observability.metrics.MetricsService;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * SSE 流通道封装：统一处理单连接上的帧发送、结束收尾、异常关闭与订阅句柄释放。
 * 发送、结束与完成在独立发送锁内串行执行，保证终态事件之后不再推送后续事件；
 * 订阅句柄在锁外关闭，避免与事件推送线程的频道锁形成死锁。
 */
final class SseEmitterChannel {

    private final SseEmitter emitter;
    private final MetricsService metricsService;
    private final String tenantId;
    private final Object sendLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<AutoCloseable> subscription = new AtomicReference<>();

    SseEmitterChannel(SseEmitter emitter, MetricsService metricsService, String tenantId) {
        this.emitter = emitter;
        this.metricsService = metricsService;
        this.tenantId = tenantId;
        if (metricsService != null && tenantId != null && !tenantId.isBlank()) {
            metricsService.recordSseConnection(tenantId, 1);
        }
    }

    /** 绑定连接生命周期回调：完成、超时或错误时释放订阅并停止后续推送。 */
    SseEmitterChannel bindLifecycle() {
        emitter.onCompletion(this::close);
        emitter.onTimeout(this::close);
        emitter.onError(error -> close());
        return this;
    }

    boolean send(String id, String event, String data) {
        AutoCloseable toClose = null;
        boolean sent = false;
        synchronized (sendLock) {
            if (closed.get()) {
                return false;
            }
            try {
                emitter.send(SseEmitter.event().id(id).name(event).data(data));
                sent = true;
            } catch (IOException | IllegalStateException ex) {
                if (closed.compareAndSet(false, true)) {
                    releaseConnection();
                }
                toClose = subscription.getAndSet(null);
            }
        }
        closeQuietly(toClose);
        return sent;
    }

    /** 正常结束连接：标记关闭、完成响应并释放订阅句柄。 */
    void finish() {
        AutoCloseable toClose = null;
        synchronized (sendLock) {
            if (closed.compareAndSet(false, true)) {
                releaseConnection();
                toClose = subscription.getAndSet(null);
                try {
                    emitter.complete();
                } catch (RuntimeException ignored) {
                    // 连接已由容器结束，忽略重复完成
                }
            }
        }
        closeQuietly(toClose);
    }

    /** 容器侧关闭（完成/超时/错误回调）：释放订阅，避免向已断开的连接继续推送。 */
    void close() {
        if (closed.compareAndSet(false, true)) {
            releaseConnection();
            closeQuietly(subscription.getAndSet(null));
        }
    }

    private void releaseConnection() {
        if (metricsService != null && tenantId != null && !tenantId.isBlank()) {
            metricsService.recordSseConnection(tenantId, -1);
        }
    }

    /** 绑定事件订阅句柄；若连接已结束则立即关闭该句柄。 */
    void attach(AutoCloseable handle) {
        if (handle == null) {
            return;
        }
        subscription.set(handle);
        if (closed.get()) {
            closeQuietly(subscription.getAndSet(null));
        }
    }

    private static void closeQuietly(AutoCloseable handle) {
        if (handle == null) {
            return;
        }
        try {
            handle.close();
        } catch (Exception ignored) {
            // 订阅关闭失败不影响连接收尾
        }
    }
}
