package com.gt.kb.id;

import java.util.ArrayList;
import java.util.List;

/**
 * 块治理属性的批量读写入口：type / scope / by / src 与状态、敏感度写在同一条 ID 行上。
 *
 * 各属性的单写方法在 {@link BlockIdCodec} 里；这里只做「一次改一组」的组合，
 * 属性面板保存时不必逐项落盘，也不会出现改到一半的中间态。
 */
public final class BlockAttributes {

    private BlockAttributes() {
    }

    /** 一次性写 type/scope/by/src；传空串或空列表表示摘掉对应属性。 */
    public static String apply(String bodyMd, String blockId, String type, String scope,
                               String supersededBy, List<String> sources) {
        return BlockIdLines.patch(bodyMd, blockId, line -> BlockIdCodec.withSources(
                BlockIdCodec.withSupersededBy(
                        BlockIdCodec.withScope(BlockIdCodec.withType(line, type), scope),
                        supersededBy),
                sources));
    }

    /** 某个块 ID 行上的 type；没有 ID 行就是空（继承笔记类型）。 */
    public static String typeOf(String bodyMd, String blockId) {
        return BlockIdLines.find(bodyMd, blockId).map(BlockIdCodec::typeOf).orElse("");
    }

    /** 某个块 ID 行上的 scope；没有 ID 行就是空（不限）。 */
    public static String scopeOf(String bodyMd, String blockId) {
        return BlockIdLines.find(bodyMd, blockId).map(BlockIdCodec::scopeOf).orElse("");
    }

    /** 某个块 ID 行上的 by；没有 ID 行就是空。 */
    public static String supersededByOf(String bodyMd, String blockId) {
        return BlockIdLines.find(bodyMd, blockId).map(BlockIdCodec::supersededByOf).orElse("");
    }

    /** 某个块 ID 行上的 src 列表；没有 ID 行就是空列表。 */
    public static List<String> sourcesOf(String bodyMd, String blockId) {
        return BlockIdLines.find(bodyMd, blockId).map(BlockIdCodec::sourcesOf).orElse(List.of());
    }

    /** 这个块在正文里有没有 ID 行；没有的话属性无处可写，跨块引用也不该指向它。 */
    public static boolean hasIdLine(String bodyMd, String blockId) {
        return BlockIdLines.has(bodyMd, blockId);
    }

    /**
     * 原始块回链到它提炼出的新块：{@code ref=ku:xxx}，已有回链保留。
     * 源块没有 ID 行时原样返回——标记无处可写，调用方据此跳过保存。
     */
    public static String withBacklink(String bodyMd, String sourceBlockId, String newBlockId) {
        String ref = BlockIdCodec.normalizeRef(newBlockId);
        if (ref.isEmpty()) {
            return bodyMd;
        }
        return BlockIdLines.patch(bodyMd, sourceBlockId, line -> {
            List<String> refs = new ArrayList<>(BlockIdCodec.refsOf(line));
            if (!refs.contains(ref)) {
                refs.add(ref);
            }
            return BlockIdCodec.withRefs(line, refs);
        });
    }

    /** 某个块 ID 行上的 ref 回链列表；没有 ID 行就是空列表。 */
    public static List<String> backlinksOf(String bodyMd, String blockId) {
        return BlockIdLines.find(bodyMd, blockId).map(BlockIdCodec::refsOf).orElse(List.of());
    }
}