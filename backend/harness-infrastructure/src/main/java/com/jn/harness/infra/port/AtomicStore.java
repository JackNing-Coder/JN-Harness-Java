package com.jn.harness.infra.port;

import java.time.Duration;
import java.util.Optional;

/**
 * 原子操作端口：一次性凭据核销、滑动窗口计数、幂等占位与租约均依赖此端口的原子语义。
 * prod 可使用 Redis SET NX / INCR / Lua，local 使用并发安全内存实现。
 */
public interface AtomicStore {

    /** 键不存在（或已过期）时写入并返回 true，否则返回 false。 */
    boolean setIfAbsent(String key, Duration ttl);

    /** 原子递增计数，首次创建或过期后重置为 delta，并设置 TTL。 */
    long increment(String key, long delta, Duration ttl);

    long getCounter(String key);

    boolean delete(String key);

    /** 仅当持有者与当前租约一致时释放并返回 true。 */
    boolean release(String key, String owner);

    /** 读取计数器或租约当前值（不存在返回 empty）。 */
    Optional<String> getValue(String key);

    /** 设置带 TTL 的值（覆盖），用于租约持有者记录。 */
    void putValue(String key, String value, Duration ttl);
}
