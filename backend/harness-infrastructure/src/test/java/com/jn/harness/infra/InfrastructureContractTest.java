package com.jn.harness.infra;

import com.jn.harness.infra.local.LocalAtomicStore;
import com.jn.harness.infra.local.LocalCache;
import com.jn.harness.infra.local.LocalKeyValueStore;
import com.jn.harness.infra.local.LocalObjectStore;
import com.jn.harness.infra.local.LocalQueueStore;
import com.jn.harness.infra.port.AtomicStore;
import com.jn.harness.infra.port.CachePort;
import com.jn.harness.infra.port.KeyValueStore;
import com.jn.harness.infra.port.ObjectStorePort;
import com.jn.harness.infra.port.QueueItem;
import com.jn.harness.infra.port.QueueStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InfrastructureContractTest {

    @Test
    void keyValueStore_contract() throws Exception {
        KeyValueStore store = new LocalKeyValueStore();
        store.put("k1", "v1");
        store.put("prefix:a", "a");
        store.put("prefix:b", "b");
        assertThat(store.get("k1")).contains("v1");
        assertThat(store.keys("prefix:")).containsExactly("prefix:a", "prefix:b");
        assertThat(store.delete("k1")).isTrue();
        assertThat(store.get("k1")).isEmpty();

        store.put("ttl-key", "v", Duration.ofMillis(60));
        assertThat(store.get("ttl-key")).contains("v");
        Thread.sleep(90);
        assertThat(store.get("ttl-key")).isEmpty();
        assertThat(store.keys("")).doesNotContain("ttl-key");
    }

    @Test
    void atomicStore_setIfAbsentIsAtomicUnderConcurrency() throws Exception {
        AtomicStore store = new LocalAtomicStore();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        List<Thread> workers = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (store.setIfAbsent("nonce-1", Duration.ofSeconds(30))) {
                    winners.incrementAndGet();
                }
            });
            pool.submit(t);
            workers.add(t);
            t.start();
        }
        start.countDown();
        for (Thread t : workers) {
            t.join();
        }
        pool.shutdownNow();
        assertThat(winners.get()).isEqualTo(1);
        assertThat(store.setIfAbsent("nonce-1", Duration.ofSeconds(30))).isFalse();
    }

    @Test
    void atomicStore_incrementTtlLeaseAndRelease() throws Exception {
        AtomicStore store = new LocalAtomicStore();
        assertThat(store.increment("rpm:t1", 1, Duration.ofMillis(80))).isEqualTo(1);
        assertThat(store.increment("rpm:t1", 1, Duration.ofMillis(80))).isEqualTo(2);
        assertThat(store.getCounter("rpm:t1")).isEqualTo(2);
        Thread.sleep(110);
        assertThat(store.getCounter("rpm:t1")).isZero();
        assertThat(store.increment("rpm:t1", 1, Duration.ofMillis(200))).isEqualTo(1);

        store.putValue("lease:exec-1", "owner-a", Duration.ofSeconds(5));
        assertThat(store.release("lease:exec-1", "owner-b")).isFalse();
        assertThat(store.getValue("lease:exec-1")).contains("owner-a");
        assertThat(store.release("lease:exec-1", "owner-a")).isTrue();
        assertThat(store.getValue("lease:exec-1")).isEmpty();
        assertThat(store.delete("rpm:t1")).isTrue();
    }

    @Test
    void queueStore_fifoAndPersistenceAcrossRestart(@TempDir Path dir) {
        QueueStore queue = new LocalQueueStore(dir);
        long s1 = queue.append("session-1", "cmd-A");
        long s2 = queue.append("session-1", "cmd-B");
        long s3 = queue.append("session-1", "cmd-C");
        assertThat(List.of(s1, s2, s3)).containsExactly(1L, 2L, 3L);
        assertThat(queue.list("session-1")).extracting(QueueItem::payload)
                .containsExactly("cmd-A", "cmd-B", "cmd-C");

        // 重启：重建实例后未完成命令按原顺序恢复，序号延续
        QueueStore restarted = new LocalQueueStore(dir);
        assertThat(restarted.list("session-1")).extracting(QueueItem::payload)
                .containsExactly("cmd-A", "cmd-B", "cmd-C");
        assertThat(restarted.remove("session-1", s1)).isTrue();
        long s4 = restarted.append("session-1", "cmd-D");
        assertThat(s4).isEqualTo(4L);
        QueueStore restartedAgain = new LocalQueueStore(dir);
        assertThat(restartedAgain.list("session-1")).extracting(QueueItem::payload)
                .containsExactly("cmd-B", "cmd-C", "cmd-D");
        restartedAgain.clear("session-1");
        assertThat(restartedAgain.list("session-1")).isEmpty();
    }

    @Test
    void cachePort_contract() {
        CachePort cache = new LocalCache();
        cache.put("tenant:1:a", "1", Duration.ofSeconds(30));
        cache.put("tenant:1:b", "2", Duration.ofSeconds(30));
        cache.put("tenant:2:a", "3", Duration.ofSeconds(30));
        assertThat(cache.get("tenant:1:a")).contains("1");
        assertThat(cache.evictByPrefix("tenant:1:")).isEqualTo(2);
        assertThat(cache.get("tenant:1:b")).isEmpty();
        assertThat(cache.get("tenant:2:a")).contains("3");
        assertThat(cache.evict("tenant:2:a")).isTrue();
        assertThat(cache.evict("tenant:2:a")).isFalse();
    }

    @Test
    void objectStorePort_contract(@TempDir Path dir) {
        ObjectStorePort store = new LocalObjectStore(dir);
        byte[] content = "知识原文".getBytes(StandardCharsets.UTF_8);
        store.put("kb", "tenant-a/doc-1/raw.md", content, "text/markdown");
        store.put("kb", "tenant-a/doc-2/raw.md", content, "text/markdown");
        store.put("kb", "tenant-b/doc-3/raw.md", content, "text/markdown");

        assertThat(store.exists("kb", "tenant-a/doc-1/raw.md")).isTrue();
        assertThat(store.get("kb", "tenant-a/doc-1/raw.md")).get().isEqualTo(content);
        assertThat(store.list("kb", "tenant-a/"))
                .containsExactly("tenant-a/doc-1/raw.md", "tenant-a/doc-2/raw.md");
        assertThat(store.delete("kb", "tenant-a/doc-1/raw.md")).isTrue();
        assertThat(store.exists("kb", "tenant-a/doc-1/raw.md")).isFalse();
        assertThat(store.get("kb", "missing")).isEmpty();
        assertThatThrownBy(() -> store.put("kb", "../escape.txt", content, "text/plain"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
