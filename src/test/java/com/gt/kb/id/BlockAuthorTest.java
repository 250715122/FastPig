package com.gt.kb.id;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 块级作者标记：采纳 AI 提议时写在 ID 行上的 author=ai，以及它与敏感/状态属性互不牵连。
 */
class BlockAuthorTest {

    private static final String BODY = "# 部署\n<!-- ku:aaaa2222 -->\n\n先装包。\n\n## 账号\n"
            + "<!-- ku:bbbb3333 -->\n\n口令在这里。\n";

    @Test
    @DisplayName("作者写在目标块的 ID 行上，别的行一个字都不动")
    void applyOnlyTouchesThatIdLine() {
        String marked = BlockAuthor.apply(BODY, "ku_bbbb3333", BlockIdCodec.AUTHOR_AI);

        assertTrue(marked.contains("<!-- ku:bbbb3333 author=ai -->"), marked);
        assertTrue(marked.contains("<!-- ku:aaaa2222 -->"), "不该牵连别的块: " + marked);
        assertEquals(BODY.lines().count(), marked.lines().count());
        assertEquals(BlockIdCodec.AUTHOR_AI, BlockAuthor.of(marked, "ku_bbbb3333"));
        assertEquals("", BlockAuthor.of(marked, "ku_aaaa2222"), "没写属性就是人写的");
    }

    @Test
    @DisplayName("重复设置幂等；传空是把属性摘掉，不留 author=")
    void applyIsIdempotentAndBlankClearsAttr() {
        String marked = BlockAuthor.apply(BODY, "ku_aaaa2222", BlockIdCodec.AUTHOR_AI);

        assertEquals(marked, BlockAuthor.apply(marked, "ku_aaaa2222", BlockIdCodec.AUTHOR_AI));
        assertEquals(BODY, BlockAuthor.apply(marked, "ku_aaaa2222", ""));
        assertEquals(BODY, BlockAuthor.apply(marked, "ku_aaaa2222", null));
        assertFalse(marked.contains("author=\"\""), marked);
    }

    @Test
    @DisplayName("作者不动敏感与状态标记，三个属性各写各的")
    void keepsOtherAttributes() {
        String secret = BlockSensitivity.apply(BODY, "ku_aaaa2222", true);
        String deprecated = BlockStatus.apply(secret, "ku_aaaa2222", "deprecated");

        String all = BlockAuthor.apply(deprecated, "ku_aaaa2222", BlockIdCodec.AUTHOR_AI);

        assertTrue(all.contains("sensitivity=secret"), all);
        assertTrue(all.contains("status=deprecated"), all);
        assertTrue(all.contains("author=ai"), all);
        assertTrue(BlockSensitivity.isSecret(all, "ku_aaaa2222"), all);
        assertEquals(deprecated, BlockAuthor.apply(all, "ku_aaaa2222", ""));
    }

    @Test
    @DisplayName("二次切分段归回所属知识块；文件形态 ku: 由调用方先归一，这里不认")
    void subBlockResolvesToParentAndFileFormIsNotAccepted() {
        String marked = BlockAuthor.apply(BODY, "ku_aaaa2222#p2", BlockIdCodec.AUTHOR_AI);

        assertTrue(marked.contains("<!-- ku:aaaa2222 author=ai -->"), marked);
        assertEquals(BlockIdCodec.AUTHOR_AI, BlockAuthor.of(marked, "ku_aaaa2222#p2"));
        // 归一化是 McpTools.normalizeId 的职责，落到这一层只认模型形态
        assertEquals(BODY, BlockAuthor.apply(BODY, "ku:aaaa2222", BlockIdCodec.AUTHOR_AI));
        assertEquals("", BlockAuthor.of(BODY, "ku:aaaa2222"));
    }

    @Test
    @DisplayName("CRLF 正文改完行尾符原样，行号口径不变")
    void crlfLineEndingsSurvive() {
        String body = BODY.replace("\n", "\r\n");

        String marked = BlockAuthor.apply(body, "ku_bbbb3333", BlockIdCodec.AUTHOR_AI);

        assertEquals(body.replace("<!-- ku:bbbb3333 -->\r\n", "<!-- ku:bbbb3333 author=ai -->\r\n"), marked);
    }

    @Test
    @DisplayName("没有 ID 行时原样返回，读作者得到空串而不是抛异常")
    void nothingToMarkReturnsBodyUnchanged() {
        String body = "# 部署\n\n先装包。\n";

        assertEquals(body, BlockAuthor.apply(body, "ku_aaaa2222", BlockIdCodec.AUTHOR_AI));
        assertEquals("", BlockAuthor.of(body, "ku_aaaa2222"));
        assertEquals(BODY, BlockAuthor.apply(BODY, "ku_cccc4444", BlockIdCodec.AUTHOR_AI));
    }
}