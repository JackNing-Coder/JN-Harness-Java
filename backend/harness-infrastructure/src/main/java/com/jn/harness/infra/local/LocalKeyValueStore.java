package com.jn.harness.infra.local;

import com.jn.harness.infra.port.KeyValueStore;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 本地内存键值存储实现。 */
public class LocalKeyValueStore implements KeyValueStore {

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
        return Optional.ofNullable(entry.value());
    }

    @Override
    public void put(String key, String value) {
        store.put(key, new Entry(value, 0));
    }

    @Override
    public void put(String key, String value, Duration ttl) {
        long expireAt = ttl == null ? 0 : System.currentTimeMillis() + ttl.toMillis();
        store.put(key, new Entry(value, expireAt));
    }

    @Override
    public boolean delete(String key) {
        return store.remove(key) != null;
    }

    @Override
    public List<String> keys(String prefix) {
        long now = System.currentTimeMillis();
        String effectivePrefix = prefix == null ? "" : prefix;
        return store.entrySet().stream()
                .filter(e -> {
                    if (e.getValue().expired(now)) {
                        store.remove(e.getKey(), e.getValue());
                        return false;
                    }
                    return e.getKey().startsWith(effectivePrefix);
                })
                .map(Map.Entry::getKey)
                .sorted()
                .toList();
    }
}
