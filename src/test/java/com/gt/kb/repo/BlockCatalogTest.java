package com.gt.kb.repo;

import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.BlockSummary;
import com.gt.kb.model.KnowledgeBlock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class BlockCatalogTest {

    @TempDir
    Path tempDir;

    private BlockCatalog catalog;

    @BeforeEach
    public void setUp() {
        catalog = new BlockCatalog(tempDir.resolve("catalog.db").toString());
    }

    @AfterEach
    public void tearDown() {
        catalog.close();
    }

    private static KnowledgeBlock block(String id, String noteKey, String title, int startLine) {
        return new KnowledgeBlock(id, noteKey, title, 1, List.of(noteKey, title), "正文",
                startLine, startLine + 5, null, BlockMeta.EMPTY);
    }

    private static List<String> ids(List<BlockSummary> refs) {
        return refs.stream().map(BlockSummary::blockId).toList();
    }

    @Test
    public void emptyCatalogReportsEmpty() {
        assertTrue(catalog.isEmpty());
        catalog.replaceNote("mysql", List.of(block("ku_aaaaaaaa", "mysql", "索引", 1)));
        assertFalse(catalog.isEmpty());
    }

    @Test
    public void findNoteKeyResolvesBlock() {
        catalog.replaceNote("mysql", List.of(block("ku_aaaaaaaa", "mysql", "索引", 1)));
        assertEquals(Optional.of("mysql"), catalog.findNoteKey("ku_aaaaaaaa"));
        assertEquals(Optional.empty(), catalog.findNoteKey("ku_bbbbbbbb"));
    }

    @Test
    public void replaceNoteIsIdempotent() {
        List<KnowledgeBlock> blocks = List.of(
                block("ku_aaaaaaaa", "mysql", "索引", 1),
                block("ku_bbbbbbbb", "mysql", "慢查询", 10));
        catalog.replaceNote("mysql", blocks);
        catalog.replaceNote("mysql", blocks);
        assertEquals(List.of("ku_aaaaaaaa", "ku_bbbbbbbb"), ids(catalog.searchByTitlePrefix("mysql", "", 50)));
    }

    @Test
    public void replaceNoteDropsBlocksThatDisappeared() {
        catalog.replaceNote("mysql", List.of(
                block("ku_aaaaaaaa", "mysql", "索引", 1),
                block("ku_bbbbbbbb", "mysql", "慢查询", 10)));
        catalog.replaceNote("mysql", List.of(block("ku_bbbbbbbb", "mysql", "慢查询", 3)));

        assertEquals(Optional.empty(), catalog.findNoteKey("ku_aaaaaaaa"));
        assertEquals(List.of("ku_bbbbbbbb"), ids(catalog.searchByTitlePrefix("mysql", "", 50)));
    }

    @Test
    public void replaceNoteWithEmptyListClearsRows() {
        catalog.replaceNote("mysql", List.of(block("ku_aaaaaaaa", "mysql", "索引", 1)));
        catalog.replaceNote("mysql", List.of());
        assertTrue(catalog.isEmpty());
    }

    @Test
    public void deleteNoteOnlyTouchesThatNote() {
        catalog.replaceNote("mysql", List.of(block("ku_aaaaaaaa", "mysql", "索引", 1)));
        catalog.replaceNote("redis", List.of(block("ku_cccccccc", "redis", "持久化", 1)));
        catalog.deleteNote("mysql");

        assertEquals(Optional.empty(), catalog.findNoteKey("ku_aaaaaaaa"));
        assertEquals(Optional.of("redis"), catalog.findNoteKey("ku_cccccccc"));
    }

    @Test
    public void prefixMatchesBothInitialsAndFullPinyin() {
        catalog.replaceNote("mysql", List.of(block("ku_aaaaaaaa", "mysql", "索引", 1)));
        assertEquals(List.of("ku_aaaaaaaa"), ids(catalog.searchByTitlePrefix("mysql", "sy", 10)));
        assertEquals(List.of("ku_aaaaaaaa"), ids(catalog.searchByTitlePrefix("mysql", "suoyin", 10)));
        assertEquals(List.of("ku_aaaaaaaa"), ids(catalog.searchByTitlePrefix("mysql", "suo", 10)));
        assertTrue(catalog.searchByTitlePrefix("mysql", "yz", 10).isEmpty());
    }

    @Test
    public void prefixIsCaseInsensitiveAndTrimmed() {
        catalog.replaceNote("mysql", List.of(block("ku_aaaaaaaa", "mysql", "MySQL Tuning", 1)));
        assertEquals(List.of("ku_aaaaaaaa"), ids(catalog.searchByTitlePrefix("mysql", " MT ", 10)));
        assertEquals(List.of("ku_aaaaaaaa"), ids(catalog.searchByTitlePrefix("mysql", "mysqlt", 10)));
    }

    @Test
    public void prefixCanBeScopedToOneNoteOrSpanAll() {
        catalog.replaceNote("mysql", List.of(block("ku_aaaaaaaa", "mysql", "索引", 1)));
        catalog.replaceNote("redis", List.of(block("ku_cccccccc", "redis", "索引结构", 1)));

        assertEquals(List.of("ku_aaaaaaaa"), ids(catalog.searchByTitlePrefix("mysql", "sy", 10)));
        assertEquals(List.of("ku_aaaaaaaa", "ku_cccccccc"), ids(catalog.searchByTitlePrefix(null, "sy", 10)));
        assertEquals(List.of("ku_aaaaaaaa", "ku_cccccccc"), ids(catalog.searchByTitlePrefix("", "sy", 10)));
    }

    @Test
    public void likeWildcardsInPrefixAreLiteral() {
        catalog.replaceNote("mysql", List.of(block("ku_aaaaaaaa", "mysql", "索引", 1)));
        assertTrue(catalog.searchByTitlePrefix("mysql", "%", 10).isEmpty());
        assertTrue(catalog.searchByTitlePrefix("mysql", "_", 10).isEmpty());
        assertTrue(catalog.searchByTitlePrefix("mysql", "\\", 10).isEmpty());
        assertEquals(List.of("ku_aaaaaaaa"), ids(catalog.searchByTitlePrefix("mysql", "sy", 10)));
    }

    @Test
    public void limitIsRespectedAndOrderIsStable() {
        catalog.replaceNote("mysql", List.of(
                block("ku_bbbbbbbb", "mysql", "慢查询", 20),
                block("ku_aaaaaaaa", "mysql", "索引", 1)));
        List<BlockSummary> all = catalog.searchByTitlePrefix("mysql", "", 50);
        assertEquals(List.of("ku_aaaaaaaa", "ku_bbbbbbbb"), ids(all));
        assertEquals(List.of("ku_aaaaaaaa"), ids(catalog.searchByTitlePrefix("mysql", "", 1)));
    }

    @Test
    public void prefixHitsCarryTitleAndLineForDirectJump() {
        catalog.replaceNote("mysql", List.of(block("ku_aaaaaaaa", "mysql", "索引", 12)));
        List<BlockSummary> hits = catalog.searchByTitlePrefix("mysql", "sy", 10);
        assertEquals(1, hits.size());
        BlockSummary hit = hits.get(0);
        assertEquals("索引", hit.title());
        assertEquals("mysql", hit.noteKey());
        assertEquals(12, hit.startLine());
        assertEquals(17, hit.endLine());
    }

    @Test
    public void untitledBlocksAreStillListed() {
        catalog.replaceNote("mysql", List.of(block("ku_aaaaaaaa", "mysql", "", 1)));
        assertEquals(List.of("ku_aaaaaaaa"), ids(catalog.searchByTitlePrefix("mysql", "", 10)));
        assertTrue(catalog.searchByTitlePrefix("mysql", "sy", 10).isEmpty());
    }

    @Test
    public void pathIsStoredAsEscapedJson() throws Exception {
        KnowledgeBlock b = new KnowledgeBlock("ku_aaaaaaaa", "mysql", "索引", 1,
                List.of("My\"SQL", "a\\b", "线\n程"), "正文", 1, 5, null, BlockMeta.EMPTY);
        catalog.replaceNote("mysql", List.of(b));

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("catalog.db"));
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT path FROM kb_blocks WHERE block_id = 'ku_aaaaaaaa'")) {
            assertTrue(rs.next());
            assertEquals("[\"My\\\"SQL\",\"a\\\\b\",\"线\\n程\"]", rs.getString(1));
        }
    }

    @Test
    public void listNoteReturnsBlocksInLineOrderWithTitles() {
        catalog.replaceNote("mysql", List.of(
                block("ku_bbbbbbbb", "mysql", "慢查询", 20),
                block("ku_aaaaaaaa", "mysql", "索引", 1)));

        List<BlockSummary> rows = catalog.listNote("mysql");
        assertEquals(List.of("ku_aaaaaaaa", "ku_bbbbbbbb"), rows.stream().map(BlockSummary::blockId).toList());
        assertEquals("索引", rows.get(0).title());
        assertEquals("mysql", rows.get(0).noteKey());
        assertEquals(1, rows.get(0).level());
        assertEquals(1, rows.get(0).startLine());
        assertEquals(6, rows.get(0).endLine());
    }

    @Test
    public void listNoteIsScopedToOneNote() {
        catalog.replaceNote("mysql", List.of(block("ku_aaaaaaaa", "mysql", "索引", 1)));
        catalog.replaceNote("redis", List.of(block("ku_cccccccc", "redis", "持久化", 1)));

        assertEquals(List.of("ku_cccccccc"), catalog.listNote("redis").stream().map(BlockSummary::blockId).toList());
        assertTrue(catalog.listNote("nosuch").isEmpty());
    }

    @Test
    public void listNoteFollowsReplaceNote() {
        catalog.replaceNote("mysql", List.of(
                block("ku_aaaaaaaa", "mysql", "索引", 1),
                block("ku_bbbbbbbb", "mysql", "慢查询", 10)));
        catalog.replaceNote("mysql", List.of(block("ku_bbbbbbbb", "mysql", "慢查询", 3)));

        List<BlockSummary> rows = catalog.listNote("mysql");
        assertEquals(1, rows.size());
        assertEquals(3, rows.get(0).startLine());
    }

    @Test
    public void countByNoteCountsEveryNoteInOneQuery() {
        assertTrue(catalog.countByNote().isEmpty());
        catalog.replaceNote("mysql", List.of(
                block("ku_aaaaaaaa", "mysql", "索引", 1),
                block("ku_bbbbbbbb", "mysql", "慢查询", 10)));
        catalog.replaceNote("redis", List.of(block("ku_cccccccc", "redis", "持久化", 1)));

        assertEquals(Map.of("mysql", 2, "redis", 1), catalog.countByNote());
        catalog.deleteNote("mysql");
        assertEquals(Map.of("redis", 1), catalog.countByNote());
    }

    @Test
    public void governanceColumnsComeFromBlockMeta() throws Exception {
        BlockMeta meta = new BlockMeta("命令", BlockMeta.STATUS_VERIFIED, "ku_bbbbbbbb", "生产", null, 1234L,
                BlockMeta.SENS_MEDIUM);
        KnowledgeBlock b = new KnowledgeBlock("ku_aaaaaaaa", "mysql", "索引", 1,
                List.of("索引"), "正文", 1, 5, null, meta);
        catalog.replaceNote("mysql", List.of(b));

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("catalog.db"));
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT type, status, scope, superseded_by, updated_at, level,"
                     + " start_line, end_line, content_hash, sensitive_level FROM kb_blocks")) {
            assertTrue(rs.next());
            assertEquals("命令", rs.getString(1));
            assertEquals("verified", rs.getString(2));
            assertEquals("生产", rs.getString(3));
            assertEquals("ku_bbbbbbbb", rs.getString(4));
            assertEquals(1234L, rs.getLong(5));
            assertEquals(1, rs.getInt(6));
            assertEquals(1, rs.getInt(7));
            assertEquals(5, rs.getInt(8));
            assertEquals(b.contentHash(), rs.getString(9));
            assertEquals("medium", rs.getString(10));
        }
        assertEquals(List.of(new BlockCatalog.SensitiveRow("ku_aaaaaaaa", "mysql", "索引", "medium")),
                catalog.listSensitive());
    }

    @Test
    public void charsColumnTracksBodyLength() {
        KnowledgeBlock b = new KnowledgeBlock("ku_aaaaaaaa", "mysql", "索引", 1,
                List.of("索引"), "一二三四五", 1, 5, null, BlockMeta.EMPTY);
        catalog.replaceNote("mysql", List.of(b));

        List<BlockCatalog.BlockRow> rows = catalog.allRows();
        assertEquals(1, rows.size());
        assertEquals(5, rows.get(0).chars());
        assertEquals(1, rows.get(0).startLine());
        assertEquals(5, rows.get(0).endLine());
    }

    @Test
    public void allRowsCarryGovernanceAndReferenceFields() {
        BlockMeta meta = new BlockMeta("命令", BlockMeta.STATUS_VERIFIED, "ku_bbbbbbbb", "生产",
                List.of("ku_cccc2222", "ku_dddd3333"), 1234L, BlockMeta.SENS_MEDIUM);
        KnowledgeBlock b = new KnowledgeBlock("ku_aaaaaaaa", "mysql", "索引", 1,
                List.of("索引"), "正文", 1, 5, null, meta);
        catalog.replaceNote("mysql", List.of(b));
        catalog.replaceNote("redis", List.of(block("ku_bbbbbbbb", "redis", "持久化", 1)));

        BlockCatalog.BlockRow row = catalog.allRows().stream()
                .filter(r -> r.blockId().equals("ku_aaaaaaaa"))
                .findFirst().orElseThrow();
        assertEquals("命令", row.type());
        assertEquals("verified", row.status());
        assertEquals("生产", row.scope());
        assertEquals("ku_bbbbbbbb", row.supersededBy());
        assertEquals(List.of("ku_cccc2222", "ku_dddd3333"), row.sources());
        assertEquals(1234L, row.updatedAt());
        assertEquals("medium", row.sensitiveLevel());
        assertEquals("mysql", row.noteKey());
        assertEquals("索引", row.title());
    }

    /** 老库没有 sensitive_level 列：补列必须幂等，且不能把已有目录行弄丢。 */
    @Test
    public void oldDatabaseGetsSensitiveColumnWithoutLosingRows() throws Exception {
        catalog.replaceNote("mysql", List.of(block("ku_aaaaaaaa", "mysql", "索引", 1)));
        catalog.close();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("catalog.db"));
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE legacy AS SELECT * FROM kb_blocks");
            st.execute("DROP TABLE kb_blocks");
            st.execute("ALTER TABLE legacy RENAME TO kb_blocks");
            st.execute("CREATE INDEX idx_kb_blocks_note ON kb_blocks(note_key)");
        }

        catalog = new BlockCatalog(tempDir.resolve("catalog.db").toString());
        assertEquals(Map.of("mysql", 1), catalog.countByNote(), "补列不该动已有行");
        assertTrue(catalog.listSensitive().isEmpty(), "老行的新列留空，等下一次保存写值");

        catalog.replaceNote("mysql", List.of(block("ku_aaaaaaaa", "mysql", "索引", 1)));
        catalog.close();
        catalog = new BlockCatalog(tempDir.resolve("catalog.db").toString());
        assertEquals(Map.of("mysql", 1), catalog.countByNote(), "第二次打开不该再补一次列");
    }
}