package com.jn.harness.memory.port;

import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryRecord;

import java.util.List;
import java.util.Optional;

/**
 * 分层记忆存储端口：prod 可适配 MySQL 分表 / 向量库，local 使用内存四层存储实现。
 * 读写均以租户为强隔离维度，记录标识全局唯一。
 */
public interface MemoryStorePort {

    /** 写入或覆盖一条记忆记录。 */
    void save(MemoryRecord record);

    /** 按记录标识查找。 */
    Optional<MemoryRecord> findById(String memoryId);

    /** 按记录标识删除，返回是否实际删除。 */
    boolean delete(String memoryId);

    /** 按条件查询，结果按创建时间升序、记录标识升序排列。 */
    List<MemoryRecord> query(MemoryQuery query);

    /** 按条件计数。 */
    long count(MemoryQuery query);
}
