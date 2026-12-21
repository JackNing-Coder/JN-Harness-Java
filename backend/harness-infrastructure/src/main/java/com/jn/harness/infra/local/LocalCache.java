package com.jn.harness.infra.local;

import com.jn.harness.infra.port.CachePort;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 本地内存缓存实现，支持 TTL 与前缀批量淘汰。 */
public class LocalCache implements CachePort {

    private record Entry(String value, long expireAtMillis) {
        boolean expired(long now) {
            return expireAtMillis > 0 && now >= expireAtMillis;
        }
    }

    private final Map<String, Entry> store = new ConcurrentHashMap<>();

    @Override
    public Optional<String> get(String key) {
        Entry entry = store.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        if (entry.expired(System.currentTimeMillis())) {
            store.remove(key, entry);
            return Optional.empty();
        }
        return Optional.of(entry.value());
    }

    @Override
    public void put(String key, String value, Duration ttl) {
        long expireAt = ttl == null ? 0 : System.currentTimeMillis() + ttl.toMillis();
        store.put(key, new Entry(value, expireAt));
    }

    @Override
    public boolean evict(String key) {
        return store.remove(key) != null;
    }

    @Override
    public long evictByPrefix(String prefix) {
        String effectivePrefix = prefix == null ? "" : prefix;
        long before = store.size();
        store.keySet().removeIf(k -> k.startsWith(effectivePrefix));
        return before - store.size();
    }
}
