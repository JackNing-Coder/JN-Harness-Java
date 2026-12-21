package com.jn.harness.knowledge.port;

import com.jn.harness.knowledge.model.StoredDocument;

import java.util.List;
import java.util.Optional;

/** 知识对象存储端口：按租户隔离保存原文与报告等二进制内容（local: 本地文件对象存储）。 */
public interface DocumentStorePort {

    StoredDocument put(String tenantId, String key, byte[] content, String contentType);

    Optional<byte[]> get(String tenantId, String key);

    boolean exists(String tenantId, String key);

    boolean delete(String tenantId, String key);

    /** 列出指定租户前缀下的对象键（不含租户前缀，按字典序排序）。 */
    List<String> list(String tenantId, String prefix);
}
