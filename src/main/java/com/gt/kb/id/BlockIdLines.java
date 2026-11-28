package com.gt.kb.id;

import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * 正文里块 ID 行的定位与改写：敏感标记和状态标记都写在这一行上，走同一条路径。
 *
 * 只按块 ID 找行、不看内容——二次切分段（{@code 父ID#pN}）在原文里没有自己的一行，
 * 属性一律记到所属知识块那一行。改写只动那一行，行尾符和其余各行原样保留。
 */
final class BlockIdLines {

    private BlockIdLines() {
    }

    /** 索引子块 ID 归回所属知识块；不含 {@code #} 时就是自身。 */
    static String knowledgeId(String blockId) {
        if (blockId == null) {
            return "";
        }
        int sep = blockId.indexOf('#');
        return sep < 0 ? blockId : blockId.substring(0, sep);
    }

    /** 这个块在正文里有没有 ID 行。没有的话标记无处可写，只能先保存一次补齐。 */
    static boolean has(String bodyMd, String blockId) {
        String id = knowledgeId(blockId);
        for (String line : split(bodyMd)) {
            Optional<BlockIdCodec.IdLine> parsed = BlockIdCodec.parse(line);
            if (parsed.isPresent() && parsed.get().id().equals(id)) {
                return true;
            }
        }
        return false;
    }

    /** 目标块的 ID 行；正文里没有这个块（或 ID 非法）就是空。 */
    static Optional<BlockIdCodec.IdLine> find(String bodyMd, String blockId) {
        String id = knowledgeId(blockId);
        if (bodyMd == null || bodyMd.isEmpty() || !BlockIdCodec.isValidId(id)) {
            return Optional.empty();
        }
        for (String line : split(bodyMd)) {
            Optional<BlockIdCodec.IdLine> parsed = BlockIdCodec.parse(line);
            if (parsed.isPresent() && parsed.get().id().equals(id)) {
                return parsed;
            }
        }
        return Optional.empty();
    }

    /**
     * 用 fn 改写目标块的 ID 行。
     *
     * ID 非法、正文里没有这个块，或 fn 改完和原来一模一样时都原样返回正文，
     * 调用方据此判断「没什么要落盘的」，不会把一次空改动写成一次新版本的保存。
     */
    static String patch(String bodyMd, String blockId, UnaryOperator<BlockIdCodec.IdLine> fn) {
        String id = knowledgeId(blockId);
        if (bodyMd == null || bodyMd.isEmpty() || !BlockIdCodec.isValidId(id)) {
            return bodyMd;
        }
        BlockIdAssigner.Lines lines = BlockIdAssigner.Lines.of(bodyMd);
        for (int i = 0; i < lines.text.size(); i++) {
            Optional<BlockIdCodec.IdLine> parsed = BlockIdCodec.parse(lines.text.get(i));
            if (!parsed.isPresent() || !parsed.get().id().equals(id)) {
                continue;
            }
            BlockIdCodec.IdLine next = fn.apply(parsed.get());
            if (next.equals(parsed.get())) {
                return bodyMd;
            }
            lines.set(i, BlockIdCodec.format(next));
            return lines.join();
        }
        return bodyMd;
    }

    static String[] split(String bodyMd) {
        return bodyMd == null || bodyMd.isEmpty() ? new String[0] : bodyMd.split("\r\n|\r|\n", -1);
    }
}
