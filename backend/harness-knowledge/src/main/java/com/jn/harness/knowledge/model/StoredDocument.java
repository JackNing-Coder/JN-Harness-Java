package com.jn.harness.knowledge.model;

/** 对象存储中的已保存文档元信息：桶、对象键、可访问位置、内容类型与字节大小。 */
public record StoredDocument(
        String bucket,
        String key,
        String location,
        String contentType,
        int sizeBytes) {
}
