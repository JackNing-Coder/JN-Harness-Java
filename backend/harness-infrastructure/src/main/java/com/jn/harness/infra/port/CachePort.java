package com.jn.harness.infra.port;

import java.time.Duration;
import java.util.Optional;

/** 带过期时间的缓存端口。 */
public interface CachePort {

    Optional<String> get(String key);

    void put(String key, String value, Duration ttl);

    boolean evict(String key);

    long evictByPrefix(String prefix);
}
