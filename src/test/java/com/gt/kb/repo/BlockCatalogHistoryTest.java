package com.gt.kb.repo;

import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.KnowledgeBlock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 块历史表：留的是「被替换掉的那一版」的标题、正文与当时的治理属性。
 * 全部落在 @TempDir，不碰真实 fastpig.db。
 */
class BlockCatalogHistoryTest {

    private static final String BLOCK_ID = "ku_aaaaaaaa";
    private static final String OTHER_ID = "ku_bbbbbbbb";

    @TempDir
    Path tempDir;

    private BlockCatalog catalog;

    @BeforeEach
    void setUp() {
        catalog = new BlockCatalog(tempDir.resolve("catalog.db").toString());
    }

    @AfterEach
    void tearDown() {
        catalog.close();
    }

    private static KnowledgeBlock block(String id, String body, String type, String scope) {
        BlockMeta meta = new BlockMeta(type, BlockMeta.STATUS_VERIFIED, "ku_cccccccc", scope,
                List.of("ku_dddddddd"), 1_700_000_000_000L, BlockMeta.SENS_HIGH);
        return new KnowledgeBlock(id, "mysql", "连接池", 2, List.of("mysql", "连接池"), body,
                1, 6, null, meta);
    }

    @Test
    @DisplayName("历史按新到旧返回，并带着快照当时的治理属性")
    void historyIsNewestFirstWithSnapshotMeta() {
        catalog.addHistory("mysql", 3, List.of(block(BLOCK_ID, "旧正文", "速查", "生产")), 100L, 20);
        catalog.addHistory("mysql", 4, List.of(block(BLOCK_ID, "新一点", "知识", "测试")), 200L, 20);

        List<BlockCatalog.HistoryRow> rows = catalog.history(BLOCK_ID, 20);
        assertEquals(2, rows.size());
        assertEquals("新一点", rows.get(0).body());
        assertEquals(4, rows.get(0).noteVersion());
        assertEquals(200L, rows.get(0).savedAt());
        assertEquals("旧正文", rows.get(1).body());
        assertEquals("速查", rows.get(1).type());
        assertEquals("生产", rows.get(1).scope());
        assertEquals(BlockMeta.STATUS_VERIFIED, rows.get(1).status());
        assertEquals(List.of("ku_dddddddd"), rows.get(1).sources());
        assertEquals(BlockMeta.SENS_HIGH, rows.get(1).sensitivity());
    }

    @Test
    @DisplayName("超过保留代数只留最新的，别的块不受牵连")
    void trimsToMaxPerBlock() {
        catalog.addHistory("mysql", 1, List.of(block(BLOCK_ID, "一", "", ""),
                block(OTHER_ID, "别人的", "", "")), 100L, 1);
        catalog.addHistory("mysql", 2, List.of(block(BLOCK_ID, "二", "", "")), 200L, 1);

        assertEquals(List.of("二"), catalog.history(BLOCK_ID, 20).stream()
                .map(BlockCatalog.HistoryRow::body).toList());
        assertEquals(1, catalog.history(OTHER_ID, 20).size());
    }

    @Test
    @DisplayName("保留代数设 0 时一条都不记")
    void zeroMaxDisablesRecording() {
        catalog.addHistory("mysql", 1, List.of(block(BLOCK_ID, "旧正文", "", "")), 100L, 0);
        assertTrue(catalog.history(BLOCK_ID, 20).isEmpty());
    }

    @Test
    @DisplayName("块从目录里消失后，historyEntry 仍能按 id 取回")
    void historyEntrySurvivesBlockRemoval() {
        catalog.addHistory("mysql", 1, List.of(block(BLOCK_ID, "旧正文", "", "")), 100L, 20);
        long id = catalog.history(BLOCK_ID, 20).get(0).id();

        catalog.replaceNote("mysql", List.of());

        assertTrue(catalog.historyEntry(id).isPresent());
        assertEquals("旧正文", catalog.historyEntry(id).orElseThrow().body());
        assertEquals(1, catalog.history(BLOCK_ID, 20).size());
    }
}