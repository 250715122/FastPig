package com.gt.kb.id;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 块级敏感标记：{@code <!-- ku:7f3ka2mb sensitivity=secret -->}。
 *
 * 标了敏感的块不进向量索引。三路检索共用那一份索引，所以它同时意味着
 * 「三路都搜不到」和「不会被喂给 AI」；正文照旧留在 note.md 里，人打开笔记还能看到。
 *
 * 标记刻意写在 ID 注释行上，而不是 front matter 或块目录表里：ID 行是块身份的唯一载体，
 * 补 ID、换 ID、重切分都原样保留属性（见 {@link BlockIdAssigner}），而 front matter 只有
 * 笔记一级，装不下「这一篇里只有这段不给看」。
 */
public final class BlockSensitivity {

    private BlockSensitivity() {
    }

    /**
     * 正文里所有标了敏感的 ID 行：块 ID（模型形态）→ ID 行所在行号（1 基）。
     *
     * 行号与 {@code KnowledgeBlock.startLine()} 同一口径，都是正文内的行，不含 front matter。
     * 只认 ID 行本身的位置，是因为短块会被并进前一块（{@code DefaultChunker.mergeShort}），
     * 那时块 ID 已经不代表这段内容，行号仍然代表。
     */
    public static Map<String, Integer> secretIdLines(String bodyMd) {
        Map<String, Integer> out = new LinkedHashMap<>();
        String[] lines = splitLines(bodyMd);
        for (int i = 0; i < lines.length; i++) {
            Optional<BlockIdCodec.IdLine> id = BlockIdCodec.parse(lines[i]);
            if (id.isPresent() && BlockIdCodec.isSecret(id.get())) {
                out.put(id.get().id(), i + 1);
            }
        }
        return out;
    }

    /** 正文里所有标了敏感的知识块 ID（模型形态，不含 {@code #pN} 索引子块）。 */
    public static Set<String> secretIds(String bodyMd) {
        return secretIdLines(bodyMd).keySet();
    }

    /** 某个块是否被标了敏感；索引子块按所属知识块判定。 */
    public static boolean isSecret(String bodyMd, String blockId) {
        return secretIds(bodyMd).contains(knowledgeId(blockId));
    }

    /** 这个块在正文里有没有 ID 行。没有的话标记无处可写，只能先保存一次补齐。 */
    public static boolean hasIdLine(String bodyMd, String blockId) {
        String id = knowledgeId(blockId);
        for (String line : splitLines(bodyMd)) {
            Optional<BlockIdCodec.IdLine> parsed = BlockIdCodec.parse(line);
            if (parsed.isPresent() && parsed.get().id().equals(id)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 给某个块的 ID 行设置或清除敏感标记，只改那一行。
     *
     * 已经是目标状态、或这个块没有 ID 行时原样返回，调用方用 {@link #hasIdLine} 区分两者。
     */
    public static String apply(String bodyMd, String blockId, boolean secret) {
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
            if (BlockIdCodec.isSecret(parsed.get()) == secret) {
                return bodyMd;
            }
            lines.set(i, BlockIdCodec.format(BlockIdCodec.withSecret(parsed.get(), secret)));
            return lines.join();
        }
        return bodyMd;
    }

    /** 索引子块 ID 归回所属知识块；不含 {@code #} 时就是自身。 */
    public static String knowledgeId(String blockId) {
        if (blockId == null) {
            return "";
        }
        int sep = blockId.indexOf('#');
        return sep < 0 ? blockId : blockId.substring(0, sep);
    }

    /**
     * 一段内容该不该被排除在索引之外：它自己就是敏感块，或它的行范围盖住了某个敏感 ID 行。
     *
     * 后半个条件不是多余的——短块会被并进前一块（{@code DefaultChunker.mergeShort}），
     * 那时块 ID 已经不代表这段内容，ID 行的位置仍然代表。宁可少索引一块，不能多漏一段明文。
     */
    public static boolean excludes(Map<String, Integer> secret, String blockId, int startLine, int endLine) {
        if (secret.containsKey(knowledgeId(blockId))) {
            return true;
        }
        for (Integer line : secret.values()) {
            if (line >= startLine && line <= endLine) {
                return true;
            }
        }
        return false;
    }

    private static String[] splitLines(String bodyMd) {
        return bodyMd == null || bodyMd.isEmpty() ? new String[0] : bodyMd.split("\r\n|\r|\n", -1);
    }
}
