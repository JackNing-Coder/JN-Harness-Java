package com.jn.harness.infra.local;

import com.jn.harness.infra.port.ObjectStorePort;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/** 本地文件系统对象存储实现。 */
public class LocalObjectStore implements ObjectStorePort {

    private final Path baseDir;

    public LocalObjectStore(Path baseDir) {
        this.baseDir = baseDir.toAbsolutePath().normalize();
        try {
            Files.createDirectories(this.baseDir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void put(String bucket, String key, byte[] content, String contentType) {
        Path target = resolve(bucket, key);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, content == null ? new byte[0] : content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public Optional<byte[]> get(String bucket, String key) {
        Path target = resolve(bucket, key);
        if (!Files.exists(target)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readAllBytes(target));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public boolean exists(String bucket, String key) {
        return Files.exists(resolve(bucket, key));
    }

    @Override
    public boolean delete(String bucket, String key) {
        try {
            return Files.deleteIfExists(resolve(bucket, key));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public List<String> list(String bucket, String prefix) {
        Path bucketDir = resolveBucket(bucket);
        if (!Files.exists(bucketDir)) {
            return List.of();
        }
        String effectivePrefix = prefix == null ? "" : prefix;
        try (Stream<Path> stream = Files.walk(bucketDir)) {
            return stream.filter(Files::isRegularFile)
                    .map(p -> bucketDir.relativize(p).toString().replace('\\', '/'))
                    .filter(key -> key.startsWith(effectivePrefix))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path resolveBucket(String bucket) {
        if (bucket == null || bucket.isBlank() || bucket.contains("..") || bucket.contains("/") || bucket.contains("\\")) {
            throw new IllegalArgumentException("非法 bucket 名称: " + bucket);
        }
        return baseDir.resolve(bucket);
    }

    private Path resolve(String bucket, String key) {
        if (key == null || key.isBlank() || key.contains("..")) {
            throw new IllegalArgumentException("非法对象 key: " + key);
        }
        Path path = resolveBucket(bucket).resolve(key).normalize();
        if (!path.startsWith(baseDir)) {
            throw new IllegalArgumentException("对象路径越界: " + key);
        }
        return path;
    }
}
