package com.gt.kb.id;

import com.gt.kb.model.BlockMeta;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 块状态的读写口径：写在 ID 行上的那一小段属性，以及「哪些状态真的会影响检索」。
 */
class BlockStatusTest {

    private static final String BODY = "# 部署\n<!-- ku:aaaa2222 -->\n\n先装包。\n\n## 账号\n"
            + "<!-- ku:bbbb3333 -->\n\n口令在这里。\n";

    @Test
    @DisplayName("状态写在目标块的 ID 行上，别的行一个字都不动")
    void applyOnlyTouchesThatIdLine() {
        String marked = BlockStatus.apply(BODY, "ku_bbbb3333", BlockMeta.STATUS_DEPRECATED);

        assertTrue(marked.contains("<!-- ku:bbbb3333 status=deprecated -->"), marked);
        assertTrue(marked.contains("<!-- ku:aaaa2222 -->"), "不该牵连别的块: " + marked);
        assertEquals(BODY.lines().count(), marked.lines().count());
        assertEquals(List.of("ku_bbbb3333"), ids(marked));
    }

    @Test
    @DisplayName("重复设置幂等；改回 draft 是把属性摘掉，不留 status=draft")
    void applyIsIdempotentAndDraftClearsAttr() {
        String marked = BlockStatus.apply(BODY, "ku_aaaa2222", BlockMeta.STATUS_VERIFIED);
        assertEquals(marked, BlockStatus.apply(marked, "ku_aaaa2222", BlockMeta.STATUS_VERIFIED));
        assertEquals(BODY, BlockStatus.apply(marked, "ku_aaaa2222", BlockMeta.STATUS_DRAFT));
        assertFalse(marked.contains("status=draft"), marked);
    }

    @Test
    @DisplayName("改状态不动敏感标记，两个属性各写各的")
    void keepsOtherAttributes() {
        String secret = BlockSensitivity.apply(BODY, "ku_aaaa2222", true);

        String both = BlockStatus.apply(secret, "ku_aaaa2222", BlockMeta.STATUS_ARCHIVED);
        assertTrue(both.contains("<!-- ku:aaaa2222 sensitivity=secret status=archived -->"), both);
        assertTrue(BlockSensitivity.isSecret(both, "ku_aaaa2222"), both);

        assertEquals(secret, BlockStatus.apply(both, "ku_aaaa2222", BlockMeta.STATUS_DRAFT));
    }

    @Test
    @DisplayName("CRLF 正文改完行尾符原样，行号口径不变")
    void crlfLineEndingsSurvive() {
        String body = BODY.replace("\n", "\r\n");
        String marked = BlockStatus.apply(body, "ku_bbbb3333", BlockMeta.STATUS_DEPRECATED);

        assertEquals(body.replace("<!-- ku:bbbb3333 -->\r\n", "<!-- ku:bbbb3333 status=deprecated -->\r\n"), marked);
        assertEquals(List.of(7), lines(marked));
    }

    @Test
    @DisplayName("没有 ID 行或 ID 非法时原样返回，调用方靠 hasIdLine 区分两者")
    void nothingToMarkReturnsBodyUnchanged() {
        String body = "# 部署\n\n先装包。\n";

        assertEquals(body, BlockStatus.apply(body, "ku_aaaa2222", BlockMeta.STATUS_DEPRECATED));
        assertFalse(BlockSensitivity.hasIdLine(body, "ku_aaaa2222"));
        assertEquals(BODY, BlockStatus.apply(BODY, "ku_zzzzzzzz", BlockMeta.STATUS_DEPRECATED));
        assertEquals(BODY, BlockStatus.apply(BODY, "", BlockMeta.STATUS_DEPRECATED));
        assertEquals(BODY, BlockStatus.apply(BODY, "ku_bbbb3333#p2", "垃圾值"));
    }

    @Test
    @DisplayName("受限标记只收 deprecated/archived，按强度排；二次切分段算在父块头上")
    void restrictedMarksSkipDraftAndSortBySeverity() {
        String body = "# 甲\n<!-- ku:aaaa2222 status=verified -->\n\n正文甲。\n\n"
                + "# 乙\n<!-- ku:bbbb3333 status=deprecated -->\n\n正文乙。\n\n"
                + "# 丙\n<!-- ku:cccc4444 status=archived -->\n\n正文丙。\n\n"
                + "# 丁\n<!-- ku:dddd5555 -->\n\n正文丁。\n";

        List<BlockStatus.Mark> marks = BlockStatus.restrictedMarks(body);
        assertEquals(List.of("ku_cccc4444", "ku_bbbb3333"),
                marks.stream().map(BlockStatus.Mark::id).toList(), marks.toString());
        assertEquals(List.of(12, 7), lines(marks), marks.toString());

        assertTrue(BlockStatus.isRestricted(BlockMeta.STATUS_DEPRECATED));
        assertTrue(BlockStatus.isRestricted(BlockMeta.STATUS_ARCHIVED));
        assertFalse(BlockStatus.isRestricted(BlockMeta.STATUS_VERIFIED));
        assertFalse(BlockStatus.isRestricted(BlockMeta.STATUS_DRAFT));
        assertTrue(BlockStatus.restrictedMarks(BODY).isEmpty(), "全文没治理过就不该有标记");
    }

    @Test
    @DisplayName("读状态：没写属性按 draft，二次切分段归父块，坏值也按 draft")
    void statusOfReadsIdLineWithDraftDefault() {
        String body = "# 甲\n<!-- ku:aaaa2222 status=verified -->\n\n正文甲。\n\n"
                + "# 乙\n<!-- ku:bbbb3333 -->\n\n正文乙。\n";
        assertEquals(BlockMeta.STATUS_VERIFIED, BlockStatus.statusOf(body, "ku_aaaa2222"));
        assertEquals(BlockMeta.STATUS_VERIFIED, BlockStatus.statusOf(body, "ku_aaaa2222#p2"));
        assertEquals(BlockMeta.STATUS_DRAFT, BlockStatus.statusOf(body, "ku_bbbb3333"));
        assertEquals(BlockMeta.STATUS_DRAFT, BlockStatus.statusOf(body, "ku_zzzzzzzz"));
        assertEquals(BlockMeta.STATUS_DRAFT, BlockStatus.statusOf(null, "ku_aaaa2222"));
    }

    @Test
    @DisplayName("空正文与 null 都不炸")
    void nullAndEmptyBodiesAreSafe() {
        assertTrue(BlockStatus.restrictedMarks(null).isEmpty());
        assertTrue(BlockStatus.restrictedMarks("").isEmpty());
    }

    private static List<String> ids(String body) {
        return BlockStatus.restrictedMarks(body).stream().map(BlockStatus.Mark::id).toList();
    }

    private static List<Integer> lines(String body) {
        return BlockStatus.restrictedMarks(body).stream().map(BlockStatus.Mark::line).toList();
    }

    private static List<Integer> lines(List<BlockStatus.Mark> marks) {
        return marks.stream().map(BlockStatus.Mark::line).toList();
    }
}
