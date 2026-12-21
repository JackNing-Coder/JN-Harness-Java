package com.jn.harness.infra.port;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** 键值存储端口（prod: Redis/数据库，local: 内存）。 */
public interface KeyValueStore {

    Optional<String> get(String key);

    void put(String key, String value);

    void put(String key, String value, Duration ttl);

    boolean delete(String key);

    List<String> keys(String prefix);
}
