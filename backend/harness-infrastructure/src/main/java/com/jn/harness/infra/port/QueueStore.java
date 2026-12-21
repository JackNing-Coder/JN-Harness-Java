package com.jn.harness.infra.port;

import java.util.List;

/**
 * 会话命令队列端口，按队列键保存有序消息。
 * local 实现可选持久化目录，重启后按原顺序恢复。
 */
public interface QueueStore {

    /** 追加消息到队尾，返回单调递增的序号。 */
    long append(String queueKey, String payload);

    /** 按序号升序返回当前队列中的全部消息。 */
    List<QueueItem> list(String queueKey);

    /** 按序号删除消息，返回是否存在被删除项。 */
    boolean remove(String queueKey, long seq);

    void clear(String queueKey);
}
