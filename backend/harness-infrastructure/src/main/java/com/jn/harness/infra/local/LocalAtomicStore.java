package com.jn.harness.infra.local;

import com.jn.harness.infra.port.AtomicStore;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** 本地内存原子操作实现，所有复合操作在 ConcurrentHashMap.compute 中原子完成。 */
public class LocalAtomicStore implements AtomicStore {

    private static final class Entry {
        long counter;
        String value;
        long expireAtMillis;

        Entry(long counter, String value, long expireAtMillis) {
            this.counter = counter;
            this.value = value;
            this.expireAtMillis = expireAtMillis;
        }

        boolean expired(long now) {
            return expireAtMillis > 0 && now >= expireAtMillis;
        }
    }

    private final Map<String, Entry> store = new ConcurrentHashMap<>();

    @Override
    public boolean setIfAbsent(String key, Duration ttl) {
        long now = System.currentTimeMillis();
        AtomicBoolean result = new AtomicBoolean(false);
        store.compute(key, (k, existing) -> {
            if (existing == null || existing.expired(now)) {
                result.set(true);
                return new Entry(0, null, now + ttl.toMillis());
            }
            return existing;
        });
        return result.get();
    }

    @Override
    public long increment(String key, long delta, Duration ttl) {
        long now = System.currentTimeMillis();
        AtomicLong result = new AtomicLong();
        store.compute(key, (k, existing) -> {
            long expireAt = now + ttl.toMillis();
            if (existing == null || existing.expired(now)) {
                result.set(delta);
                return new Entry(delta, null, expireAt);
            }
            existing.counter += delta;
            existing.expireAtMillis = expireAt;
            result.set(existing.counter);
            return existing;
        });
        return result.get();
    }

    @Override
    public long getCounter(String key) {
        Entry entry = validEntry(key);
        return entry == null ? 0 : entry.counter;
    }

    @Override
    public boolean delete(String key) {
        return store.remove(key) != null;
    }

    @Override
    public boolean release(String key, String owner) {
        long now = System.currentTimeMillis();
        AtomicBoolean result = new AtomicBoolean(false);
        store.computeIfPresent(key, (k, existing) -> {
            if (!existing.expired(now) && owner != null && owner.equals(existing.value)) {
                result.set(true);
                return null;
            }
            return existing;
        });
        return result.get();
    }

    @Override
    public Optional<String> getValue(String key) {
        Entry entry = validEntry(key);
        if (entry == null || entry.value == null) {
            return Optional.empty();
        }
        return Optional.of(entry.value);
    }

    @Override
    public void putValue(String key, String value, Duration ttl) {
        long expireAt = System.currentTimeMillis() + (ttl == null ? 0 : ttl.toMillis());
        store.put(key, new Entry(0, value, expireAt));
    }

    private Entry validEntry(String key) {
        long now = System.currentTimeMillis();
        Entry entry = store.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.expired(now)) {
            store.remove(key, entry);
            return null;
        }
        return entry;
    }
}
