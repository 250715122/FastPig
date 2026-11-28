package com.gt.kb.model;

/**
 * 索引里一条文档的向量快照，供近重复检查复用，避免重新 embedding。
 *
 * docId 是索引文档 ID：知识块 {@code ku_xxx}、二次切分段 {@code ku_xxx#p2} 或笔记名文档 {@code key#note}；
 * blockId 来自文档的所属块字段，笔记名文档为空。
 */
public record BlockVector(String docId, String blockId, String noteKey, float[] vector) {

    public BlockVector {
        docId = docId == null ? "" : docId;
        blockId = blockId == null ? "" : blockId;
        noteKey = noteKey == null ? "" : noteKey;
    }

    public boolean isBlockDoc() {
        return !blockId.isEmpty();
    }
}