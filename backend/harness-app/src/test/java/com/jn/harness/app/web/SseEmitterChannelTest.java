package com.jn.harness.app.web;

import com.jn.harness.observability.metrics.MetricsService;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** F-03 回归：SSE 通道连接指标按租户 +1/-1 精准配对，重复结束或关闭不得重复扣减。 */
class SseEmitterChannelTest {

    @Test
    void connectionMetricIncrementsOnOpenAndDecrementsExactlyOnceOnClosePaths() {
        MetricsService metrics = new MetricsService();
        String tenant = "tenant-sse-metrics";
        String otherTenant = "tenant-other";

        SseEmitterChannel finished = new SseEmitterChannel(new SseEmitter(0L), metrics, tenant).bindLifecycle();
        assertEquals(1, metrics.currentSseConnections(tenant), "通道创建后连接计数应为 1");
        assertEquals(0, metrics.currentSseConnections(otherTenant), "连接计数按租户隔离");
        finished.finish();
        assertEquals(0, metrics.currentSseConnections(tenant), "正常结束后连接计数应归零");
        // 重复结束/关闭幂等，不得重复扣减进入负数
        finished.finish();
        finished.close();
        assertEquals(0, metrics.currentSseConnections(tenant), "重复关闭不应重复扣减连接计数");

        SseEmitterChannel closed = new SseEmitterChannel(new SseEmitter(0L), metrics, tenant).bindLifecycle();
        assertEquals(1, metrics.currentSseConnections(tenant));
        closed.close();
        closed.finish();
        assertEquals(0, metrics.currentSseConnections(tenant), "容器侧关闭后再次结束不得重复扣减");

        // 缺少指标或租户时不报错也不计数
        SseEmitterChannel noMetrics = new SseEmitterChannel(new SseEmitter(0L), null, tenant);
        noMetrics.finish();
        SseEmitterChannel noTenant = new SseEmitterChannel(new SseEmitter(0L), metrics, " ");
        assertEquals(0, metrics.currentSseConnections(" "));
        noTenant.finish();
        noTenant.close();
        assertEquals(0, metrics.currentSseConnections(tenant));
    }
}
