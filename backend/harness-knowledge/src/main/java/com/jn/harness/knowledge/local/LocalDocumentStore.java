package com.jn.harness.knowledge.local;

import com.jn.harness.infra.local.LocalObjectStore;
import com.jn.harness.infra.port.ObjectStorePort;
import com.jn.harness.knowledge.model.StoredDocument;
import com.jn.harness.knowledge.port.DocumentStorePort;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 本地文件对象存储适配：复用基础设施对象存储端口，按租户前缀隔离原始文档与报告。 */
public class LocalDocumentStore implements DocumentStorePort {

    public static final String DEFAULT_BUCKET = "harness-knowledge";

    private final ObjectStorePort delegate;
    private final String bucket;

    public LocalDocumentStore(Path baseDir) {
        this(new LocalObjectStore(baseDir), DEFAULT_BUCKET);
    }

    public LocalDocumentStore(ObjectStorePort delegate) {
        this(delegate, DEFAULT_BUCKET);
    }

    public LocalDocumentStore(ObjectStorePort delegate, String bucket) {
        if (delegate == null) {
            throw new IllegalArgumentException("对象存储端口不能为空");
        }
        if (bucket == null || bucket.isBlank() || bucket.contains("..") || bucket.contains("/")
                || bucket.contains("\\")) {
            throw new IllegalArgumentException("非法 bucket 名称: " + bucket);
        }
        this.delegate = delegate;
        this.bucket = bucket;
    }

    @Override
    public StoredDocument put(String tenantId, String key, byte[] content, String contentType) {
        String fullKey = fullKey(tenantId, key);
        byte[] data = content == null ? new byte[0] : content;
        String effectiveType = contentType == null ? "application/octet-stream" : contentType;
        delegate.put(bucket, fullKey, data, effectiveType);
        return new StoredDocument(bucket, key, bucket + "/" + fullKey, effectiveType, data.length);
    }

    @Override
    public Optional<byte[]> get(String tenantId, String key) {
        return delegate.get(bucket, fullKey(tenantId, key));
    }

    @Override
    public boolean exists(String tenantId, String key) {
        return delegate.exists(bucket, fullKey(tenantId, key));
    }

    @Override
    public boolean delete(String tenantId, String key) {
        return delegate.delete(bucket, fullKey(tenantId, key));
    }

    @Override
    public List<String> list(String tenantId, String prefix) {
        requireTenant(tenantId);
        String effectivePrefix = prefix == null ? "" : prefix;
        validateKey(effectivePrefix, true);
        String tenantPrefix = tenantId + "/";
        List<String> keys = new ArrayList<>();
        for (String fullKey : delegate.list(bucket, tenantPrefix + effectivePrefix)) {
            if (fullKey.startsWith(tenantPrefix)) {
                keys.add(fullKey.substring(tenantPrefix.length()));
            }
        }
        keys.sort(String::compareTo);
        return List.copyOf(keys);
    }

    private static String fullKey(String tenantId, String key) {
        requireTenant(tenantId);
        validateKey(key, false);
        return tenantId + "/" + key;
    }

    private static void requireTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank() || tenantId.contains("..")
                || tenantId.contains("/") || tenantId.contains("\\")) {
            throw new IllegalArgumentException("非法租户标识: " + tenantId);
        }
    }

    private static void validateKey(String key, boolean allowEmpty) {
        if (key == null || (key.isEmpty() && allowEmpty)) {
            return;
        }
        if (key.isBlank() || key.contains("..") || key.contains("\\") || key.startsWith("/")
                || key.contains("//")) {
            throw new IllegalArgumentException("非法对象键: " + key);
        }
    }
}
