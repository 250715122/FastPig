package com.gt.kb.id;

import java.util.Optional;

/**
 * 块级作者标记：{@code <!-- ku:7f3ka2mb author=ai -->}。
 *
 * 只用来分辨「这块是人写的还是 AI 提议后采纳的」，不参与检索过滤：
 * AI 提议的块采纳后与人写的块一样是 draft，要不要升 verified 由人决定。
 * 人写是缺省值，刻意不写属性，理由同 {@link BlockStatus} 里的 draft。
 */
public final class BlockAuthor {

    private BlockAuthor() {
    }

    /** 给某个块的 ID 行写作者，只改那一行；传空表示摘掉属性。 */
    public static String apply(String bodyMd, String blockId, String author) {
        return BlockIdLines.patch(bodyMd, blockId, line -> BlockIdCodec.withAuthor(line, author));
    }

    /** 这个块的作者；没有 ID 行或没写属性都返回空串（即人写的）。 */
    public static String of(String bodyMd, String blockId) {
        String wanted = BlockIdLines.knowledgeId(blockId);
        for (String line : BlockIdLines.split(bodyMd)) {
            Optional<BlockIdCodec.IdLine> parsed = BlockIdCodec.parse(line);
            if (parsed.isPresent() && parsed.get().id().equals(wanted)) {
                return BlockIdCodec.authorOf(parsed.get());
            }
        }
        return "";
    }
}