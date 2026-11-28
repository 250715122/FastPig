package com.gt.kb.govern;

import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.BlockVector;
import com.gt.kb.repo.BlockCatalog;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 近重复/冲突判定全部用合成向量：不加载模型，断言只看阈值与排除规则。 */
class DuplicateDetectorTest {

    private static BlockCatalog.BlockRow row(String id, String note, String title, String status,
                                             String supersededBy, int startLine) {
        return new BlockCatalog.BlockRow(id, note, title, "", status, "", supersededBy, List.of(),
                0L, "", startLine, startLine + 4, 20);
    }

    private static BlockVector vec(String docId, float... values) {
        int sep = docId.indexOf('#');
        String note = sep < 0 ? "note-a" : "note-x";
        return new BlockVector(docId, sep < 0 ? docId : docId.substring(0, sep), note, values);
    }

    private static DuplicateDetector.Result detect(List<BlockCatalog.BlockRow> rows,
                                                   List<BlockVector> vectors, Set<String> ignored) {
        return DuplicateDetector.detect(rows, vectors, ignored, 0.92, 0.80, 0.6, 100);
    }

    @Test
    @DisplayName("跨笔记同向量的两块报为近重复，按相似度排序")
    void nearDuplicateAcrossNotes() {
        List<BlockCatalog.BlockRow> rows = List.of(
                row("ku_aaaa2222", "note-a", "MySQL 索引", "", "", 1),
                row("ku_bbbb3333", "note-b", "MySQL 索引", "", "", 1));
        DuplicateDetector.Result r = detect(rows, List.of(
                vec("ku_aaaa2222", 1, 0, 0),
                vec("ku_bbbb3333", 1, 0, 0)), Set.of());

        assertEquals(1, r.nearDuplicates().size());
        assertTrue(r.possibleConflicts().isEmpty());
        assertEquals(1, r.compared());
        assertEquals(1.0, r.nearDuplicates().get(0).similarity(), 1e-6);
        assertFalse(r.truncated());
    }

    @Test
    @DisplayName("同篇相邻块不比较，避免上下文共享造成的大片噪音")
    void adjacentBlocksInSameNoteAreSkipped() {
        List<BlockCatalog.BlockRow> rows = List.of(
                row("ku_aaaa2222", "note-a", "安装", "", "", 1),
                row("ku_bbbb3333", "note-a", "配置", "", "", 10));
        DuplicateDetector.Result r = detect(rows, List.of(
                vec("ku_aaaa2222", 1, 0),
                vec("ku_bbbb3333", 1, 0)), Set.of());

        assertTrue(r.nearDuplicates().isEmpty());
        assertEquals(0, r.compared());
    }

    @Test
    @DisplayName("deprecated/archived 块退出知识主体，不参与比较")
    void deprecatedAndArchivedBlocksAreExcluded() {
        List<BlockCatalog.BlockRow> rows = List.of(
                row("ku_aaaa2222", "note-a", "旧命令", BlockMeta.STATUS_DEPRECATED, "", 1),
                row("ku_bbbb3333", "note-b", "新命令", "", "", 1),
                row("ku_cccc4444", "note-c", "归档", BlockMeta.STATUS_ARCHIVED, "", 1));
        DuplicateDetector.Result r = detect(rows, List.of(
                vec("ku_aaaa2222", 1, 0),
                vec("ku_bbbb3333", 1, 0),
                vec("ku_cccc4444", 1, 0)), Set.of());

        assertTrue(r.nearDuplicates().isEmpty());
        assertEquals(0, r.compared(), "三块里只剩一块可比较");
    }

    @Test
    @DisplayName("已用 by= 指认取代关系的块对不再报重复")
    void supersededPairIsSkipped() {
        List<BlockCatalog.BlockRow> rows = List.of(
                row("ku_aaaa2222", "note-a", "旧命令", "", "ku_bbbb3333", 1),
                row("ku_bbbb3333", "note-b", "新命令", "", "", 1));
        DuplicateDetector.Result r = detect(rows, List.of(
                vec("ku_aaaa2222", 1, 0),
                vec("ku_bbbb3333", 1, 0)), Set.of());

        assertTrue(r.nearDuplicates().isEmpty());
        assertEquals(0, r.compared());
    }

    @Test
    @DisplayName("忽略清单里的块对按无序对匹配")
    void ignoredPairIsSkippedRegardlessOfOrder() {
        List<BlockCatalog.BlockRow> rows = List.of(
                row("ku_aaaa2222", "note-a", "A", "", "", 1),
                row("ku_bbbb3333", "note-b", "B", "", "", 1));
        DuplicateDetector.Result r = detect(rows, List.of(
                vec("ku_aaaa2222", 1, 0),
                vec("ku_bbbb3333", 1, 0)),
                Set.of(DuplicateDetector.pairKey("ku_bbbb3333", "ku_aaaa2222")));

        assertTrue(r.nearDuplicates().isEmpty());
        assertEquals(0, r.compared());
    }

    @Test
    @DisplayName("中等相似且标题相近报疑似冲突；标题不相近则不报")
    void conflictNeedsSimilarTitlesToo() {
        float[] a = {1f, 0f};
        float[] b = {0.85f, (float) Math.sqrt(1 - 0.85 * 0.85)};

        List<BlockCatalog.BlockRow> similarTitles = List.of(
                row("ku_aaaa2222", "note-a", "MySQL 索引优化", "", "", 1),
                row("ku_bbbb3333", "note-b", "MySQL 索引优化实践", "", "", 1));
        DuplicateDetector.Result r = detect(similarTitles, List.of(
                vec("ku_aaaa2222", a),
                vec("ku_bbbb3333", b)), Set.of());
        assertEquals(1, r.possibleConflicts().size());
        assertTrue(r.nearDuplicates().isEmpty());
        assertEquals(DuplicateDetector.KIND_CONFLICT, r.possibleConflicts().get(0).kind());
        assertTrue(r.possibleConflicts().get(0).titleSimilarity() >= 0.6);

        List<BlockCatalog.BlockRow> differentTitles = List.of(
                row("ku_aaaa2222", "note-a", "MySQL 索引优化", "", "", 1),
                row("ku_bbbb3333", "note-b", "Redis 持久化", "", "", 1));
        DuplicateDetector.Result r2 = detect(differentTitles, List.of(
                vec("ku_aaaa2222", a),
                vec("ku_bbbb3333", b)), Set.of());
        assertTrue(r2.possibleConflicts().isEmpty());
    }

    @Test
    @DisplayName("超长块只有 #pN 段向量时取平均向量代表整块")
    void segmentCentroidRepresentsLongBlock() {
        List<BlockCatalog.BlockRow> rows = List.of(
                row("ku_aaaa2222", "note-a", "长块", "", "", 1),
                row("ku_bbbb3333", "note-b", "对照", "", "", 1));
        DuplicateDetector.Result r = detect(rows, List.of(
                vec("ku_aaaa2222#p0", 1, 0),
                vec("ku_aaaa2222#p1", 0, 1),
                vec("ku_bbbb3333", 1, 1)), Set.of());

        assertEquals(1, r.nearDuplicates().size());
        assertEquals("ku_aaaa2222", r.nearDuplicates().get(0).a().blockId());
        assertEquals(1.0, r.nearDuplicates().get(0).similarity(), 1e-6);
    }

    @Test
    @DisplayName("块数超过上限时只比前一批并标记 truncated")
    void truncationIsReported() {
        List<BlockCatalog.BlockRow> rows = List.of(
                row("ku_aaaa2222", "note-a", "A", "", "", 1),
                row("ku_bbbb3333", "note-b", "B", "", "", 1),
                row("ku_cccc4444", "note-c", "C", "", "", 1));
        List<BlockVector> vectors = List.of(
                vec("ku_aaaa2222", 1, 0),
                vec("ku_bbbb3333", 0, 1),
                vec("ku_cccc4444", 1, 1));
        DuplicateDetector.Result r = DuplicateDetector.detect(
                rows, vectors, Set.of(), 0.92, 0.80, 0.6, 2);

        assertTrue(r.truncated());
        assertEquals(1, r.compared());
    }

    @Test
    @DisplayName("目录里没有向量或父块不存在时自然跳过，不影响其他块")
    void blocksWithoutVectorsAreSkipped() {
        List<BlockCatalog.BlockRow> rows = List.of(
                row("ku_aaaa2222", "note-a", "有向量", "", "", 1),
                row("ku_bbbb3333", "note-b", "没向量", "", "", 1));
        DuplicateDetector.Result r = detect(rows, List.of(
                vec("ku_aaaa2222", 1, 0),
                vec("ku_zzzz9999#p0", 1, 0)), Set.of());

        assertTrue(r.nearDuplicates().isEmpty());
        assertEquals(0, r.compared());
    }

    @Test
    @DisplayName("标题相似度：忽略空白标点与大小写，二元组 Jaccard")
    void titleSimilarityNormalizesText() {
        assertEquals(1.0, DuplicateDetector.titleSimilarity("MySQL 索引", "mysql索引"), 1e-9);
        assertTrue(DuplicateDetector.titleSimilarity("MySQL 索引优化", "MySQL 索引优化实践") > 0.5);
        assertEquals(0.0, DuplicateDetector.titleSimilarity("", "任意"), 1e-9);
        assertEquals(0.0, DuplicateDetector.titleSimilarity("MySQL", "Redis"), 1e-9);
    }

    @Test
    @DisplayName("pairKey 与 ID 顺序无关")
    void pairKeyIsOrderIndependent() {
        assertEquals(DuplicateDetector.pairKey("ku_aaaa2222", "ku_bbbb3333"),
                DuplicateDetector.pairKey("ku_bbbb3333", "ku_aaaa2222"));
    }
}