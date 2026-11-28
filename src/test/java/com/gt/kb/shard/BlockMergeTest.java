package com.gt.kb.shard;

import com.gt.NoteDto;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 块级合并：两端改了同一篇时按块 ID 合并，upd 新者胜，败者进冲突副本；
 * 一端删除的块按墓碑处理，不做复活。
 */
public class BlockMergeTest {

    private static NoteDto note(String body) {
        NoteDto n = new NoteDto();
        n.key = "demo";
        n.title = "demo";
        n.desc = "demo";
        n.bodyMd = body;
        n.version = 2;
        n.updatedAt = System.currentTimeMillis();
        return n;
    }

    private static NoteMeta meta(List<String> tombstones) {
        NoteMeta m = new NoteMeta();
        m.key = "demo";
        m.version = 2;
        m.deletedBlocks = tombstones;
        return m;
    }

    private static final String LOCAL = "# 手册\n"
            + "<!-- ku:aaaa2222 upd=20260101 -->\n\n甲版本一。\n\n"
            + "# 乙\n"
            + "<!-- ku:bbbb3333 -->\n\n乙的内容。\n";

    private static final String REMOTE = "# 手册\n"
            + "<!-- ku:aaaa2222 upd=20260301 -->\n\n甲版本二。\n\n"
            + "# 丙\n"
            + "<!-- ku:cccc4444 -->\n\n丙的内容。\n";

    @Test
    public void mergesDifferentBlocksAndKeepsBothSides() {
        BlockMerge.Result result = BlockMerge.merge(note(LOCAL), meta(List.of()), note(REMOTE), meta(List.of()));

        assertTrue(result.merged());
        assertTrue(result.body().contains("甲版本二"), "upd 更新的远端块应胜出");
        assertTrue(result.body().contains("乙的内容"), "只在本机的块应保留");
        assertTrue(result.body().contains("丙的内容"), "只在远端的块应保留");
        assertFalse(result.body().contains("甲版本一"), "败者不应留在合并正文里");
        assertEquals(1, result.conflicts().size());
        assertEquals("ku_aaaa2222", result.conflicts().get(0).blockId());
        assertTrue(result.conflicts().get(0).text().contains("甲版本一"));
    }

    @Test
    public void newerLocalBlockWinsAndRemoteGoesToConflict() {
        String local = REMOTE.replace("upd=20260301", "upd=20260401");
        String remote = LOCAL.replace("upd=20260101", "upd=20260201");

        BlockMerge.Result result = BlockMerge.merge(note(local), meta(List.of()), note(remote), meta(List.of()));

        assertTrue(result.body().contains("甲版本二"));
        assertEquals(1, result.conflicts().size());
        assertTrue(result.conflicts().get(0).text().contains("甲版本一"));
    }

    @Test
    public void tombstonePreventsResurrectingDeletedBlock() {
        long now = System.currentTimeMillis();
        BlockMerge.Result result = BlockMerge.merge(note(LOCAL), meta(List.of()),
                note(REMOTE), meta(List.of("ku_bbbb3333@" + now)));

        assertTrue(result.merged());
        assertFalse(result.body().contains("乙的内容"), "远端已删除的块不应被本机旧副本复活");
        assertTrue(result.body().contains("丙的内容"));
    }

    @Test
    public void identicalBodiesMergeWithoutConflict() {
        BlockMerge.Result result = BlockMerge.merge(note(LOCAL), meta(List.of()), note(LOCAL), meta(List.of()));

        assertTrue(result.merged());
        assertEquals(LOCAL, result.body());
        assertTrue(result.conflicts().isEmpty());
    }

    @Test
    public void missingBlockIdsFallBackToWholeNoteConflict() {
        String local = "# 甲\n\n本地内容。\n";
        String remote = "# 乙\n\n远端内容。\n";

        BlockMerge.Result result = BlockMerge.merge(note(local), meta(List.of()), note(remote), meta(List.of()));

        assertFalse(result.merged(), "没有稳定块 ID 时不做自动合并");
        assertEquals(local, result.body(), "保留本地正文");
        assertEquals(1, result.conflicts().size());
        assertEquals(remote, result.conflicts().get(0).text(), "远端全文进冲突副本");
    }
}