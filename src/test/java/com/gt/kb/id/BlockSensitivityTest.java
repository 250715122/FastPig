package com.gt.kb.id;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 块级敏感标记的读写口径。这里只验注释行本身：谁被标了、标在第几行、改完其余内容是否原样。
 */
class BlockSensitivityTest {

    private static final String BODY = "# 部署\n<!-- ku:aaaa2222 status=verified -->\n\n先装包。\n\n## 账号\n"
            + "<!-- ku:bbbb3333 -->\n\n口令在这里。\n";

    @Test
    @DisplayName("标记写在目标块的 ID 行上，别的行一个字都不动")
    void applyOnlyTouchesThatIdLine() {
        String marked = BlockSensitivity.apply(BODY, "ku_bbbb3333", true);

        assertTrue(marked.contains("<!-- ku:bbbb3333 sensitivity=secret -->"), marked);
        assertTrue(marked.contains("<!-- ku:aaaa2222 status=verified -->"), "不该牵连别的块: " + marked);
        assertEquals(BODY.lines().count(), marked.lines().count());
        assertEquals(Map.of("ku_bbbb3333", 7), BlockSensitivity.secretIdLines(marked));
    }

    @Test
    @DisplayName("重复标记幂等；取消标记只摘掉 sensitivity，其余属性留着")
    void applyIsIdempotentAndKeepsOtherAttrs() {
        String marked = BlockSensitivity.apply(BODY, "ku_aaaa2222", true);
        assertTrue(marked.contains("status=verified sensitivity=secret"), marked);
        assertEquals(marked, BlockSensitivity.apply(marked, "ku_aaaa2222", true));

        assertEquals(BODY, BlockSensitivity.apply(marked, "ku_aaaa2222", false));
    }

    @Test
    @DisplayName("CRLF 正文标记后行尾符原样，不会整篇变成 LF")
    void crlfLineEndingsSurvive() {
        String body = BODY.replace("\n", "\r\n");
        String marked = BlockSensitivity.apply(body, "ku_bbbb3333", true);

        assertEquals(body.replace("<!-- ku:bbbb3333 -->\r\n", "<!-- ku:bbbb3333 sensitivity=secret -->\r\n"), marked);
    }

    @Test
    @DisplayName("二次切分段 #pN 跟着所属知识块走")
    void subBlockFollowsItsParent() {
        String body = "# 部署\n<!-- ku:aaaa2222 sensitivity=secret -->\n\n先装包。\n";

        assertEquals("ku_aaaa2222", BlockSensitivity.knowledgeId("ku_aaaa2222#p3"));
        assertEquals("ku_aaaa2222", BlockSensitivity.knowledgeId("ku_aaaa2222"));
        assertTrue(BlockSensitivity.isSecret(body, "ku_aaaa2222#p3"));
        assertTrue(BlockSensitivity.hasIdLine(body, "ku_aaaa2222#p3"));
        assertFalse(BlockSensitivity.isSecret(body, "ku_bbbb3333"));
    }

    @Test
    @DisplayName("没有 ID 行或 ID 非法时原样返回，调用方靠 hasIdLine 区分两种情况")
    void nothingToMarkReturnsBodyUnchanged() {
        String body = "# 部署\n\n先装包。\n";

        assertEquals(body, BlockSensitivity.apply(body, "ku_aaaa2222", true));
        assertFalse(BlockSensitivity.hasIdLine(body, "ku_aaaa2222"));
        assertEquals(BODY, BlockSensitivity.apply(BODY, "ku_zzzzzzzz", true));
        assertEquals(BODY, BlockSensitivity.apply(BODY, "", true));
        assertNull(BlockSensitivity.apply(null, "ku_aaaa2222", true));
    }

    @Test
    @DisplayName("块自己没标，但行范围盖住了敏感 ID 行，同样排除")
    void lineRangeCoverageAlsoExcludes() {
        Map<String, Integer> secret = Map.of("ku_bbbb3333", 7);

        assertFalse(BlockSensitivity.excludes(secret, "ku_aaaa2222", 1, 4));
        assertTrue(BlockSensitivity.excludes(secret, "ku_cccc4444", 5, 9));
        assertTrue(BlockSensitivity.excludes(secret, "ku_cccc4444", 7, 7));
        assertTrue(BlockSensitivity.excludes(secret, "ku_bbbb3333", 1, 1));
        assertFalse(BlockSensitivity.excludes(Map.of(), "ku_aaaa2222", 1, 100));
    }
}
