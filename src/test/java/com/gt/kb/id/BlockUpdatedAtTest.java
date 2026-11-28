package com.gt.kb.id;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** upd 批量补写：只动变了的块的 ID 行，其余行与行尾符原样保留。 */
class BlockUpdatedAtTest {

    private static long millis(int year, int month, int day) {
        return LocalDate.of(year, month, day).atStartOfDay(ZoneId.systemDefault())
                .toInstant().toEpochMilli();
    }

    private static final String BODY = "# A\n<!-- ku:aaaa2222 upd=20250101 -->\n\n旧内容\n\n"
            + "# B\n<!-- ku:bbbb2222 status=verified -->\n\n没变的内容\n";

    @Test
    @DisplayName("只给内容变了的块写当天日期，没变的块一个字不动")
    void patchesOnlyChangedBlocks() {
        String next = BlockUpdatedAt.apply(BODY, Set.of("ku_aaaa2222"), millis(2026, 11, 27));

        assertTrue(next.contains("<!-- ku:aaaa2222 upd=20261127 -->"), next);
        assertTrue(next.contains("<!-- ku:bbbb2222 status=verified -->"), "没变的块被顺带改了:\n" + next);
        assertTrue(next.contains("旧内容") && next.contains("没变的内容"));
    }

    @Test
    @DisplayName("当天重复保存不抖动：同一天再补一次返回原串")
    void sameDayIsIdempotent() {
        long today = millis(2026, 11, 27);
        String once = BlockUpdatedAt.apply(BODY, Set.of("ku_aaaa2222", "ku_bbbb2222"), today);
        String twice = BlockUpdatedAt.apply(once, Set.of("ku_aaaa2222", "ku_bbbb2222"), today);

        assertEquals(once, twice);
        assertTrue(twice.contains("<!-- ku:aaaa2222 upd=20261127 -->"), twice);
        assertTrue(twice.contains("<!-- ku:bbbb2222 status=verified upd=20261127 -->"), twice);
    }

    @Test
    @DisplayName("索引子块 ID 归回所属知识块，属性仍写在那一行上")
    void indexBlockIdPatchesParentLine() {
        String next = BlockUpdatedAt.apply(BODY, Set.of("ku_aaaa2222#p2"), millis(2026, 11, 27));
        assertTrue(next.contains("<!-- ku:aaaa2222 upd=20261127 -->"), next);
    }

    @Test
    @DisplayName("没有匹配的块或空输入原样返回")
    void noMatchIsNoOp() {
        assertEquals(BODY, BlockUpdatedAt.apply(BODY, Set.of("ku_cccc2222"), millis(2026, 11, 27)));
        assertEquals(BODY, BlockUpdatedAt.apply(BODY, Set.of(), millis(2026, 11, 27)));
        assertEquals("", BlockUpdatedAt.apply("", Set.of("ku_aaaa2222"), millis(2026, 11, 27)));
        assertNull(BlockUpdatedAt.apply(null, Set.of("ku_aaaa2222"), millis(2026, 11, 27)));
    }

    @Test
    @DisplayName("CRLF 的行尾不会被改成 LF")
    void preservesCrlf() {
        String body = "# A\r\n<!-- ku:aaaa2222 -->\r\n\r\n内容\r\n";
        String next = BlockUpdatedAt.apply(body, Set.of("ku_aaaa2222"), millis(2026, 11, 27));

        assertTrue(next.contains("<!-- ku:aaaa2222 upd=20261127 -->\r\n"), next);
        assertFalse(next.replace("\r\n", "").contains("\n"), "出现了孤立的 LF: " + next);
    }
}