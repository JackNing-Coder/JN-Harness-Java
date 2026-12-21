package com.jn.harness.infra.port;

import java.util.List;
import java.util.Optional;

/** 对象存储端口（prod: MinIO，local: 本地文件系统）。 */
public interface ObjectStorePort {

    void put(String bucket, String key, byte[] content, String contentType);

    Optional<byte[]> get(String bucket, String key);

    boolean exists(String bucket, String key);

    boolean delete(String bucket, String key);

    List<String> list(String bucket, String prefix);
}
