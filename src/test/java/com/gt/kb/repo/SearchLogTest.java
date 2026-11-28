package com.gt.kb.repo;

import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检索日志表：全部跑在 @TempDir 上，只在独立文件上验证写与清，不碰仓库根的 searchlog.db。
 */
class SearchLogTest {

    @TempDir
    Path tempDir;

    private SearchLog open() {
        return new SearchLog(db().toString());
    }

    private Path db() {
        return tempDir.resolve("searchlog.db");
    }

    @AfterEach
    void restoreConfig() {
        AppConfig.getInstance().set(ConfigKeys.KB_SEARCHLOG_ENABLED, null);
        AppConfig.getInstance().set(ConfigKeys.KB_SEARCHLOG_RETENTION_DAYS, null);
    }

    @Test
    @DisplayName("一次检索落一行，档位、命中数与排在最前的块都留得下")
    void writesOneRowPerSearch() {
        try (SearchLog log = open()) {
            log.write("kafka 分区怎么加", "ai", 3, 42, true, "domain=大数据", "ku_aaaa2222 ku_bbbb3333");
            log.write("kafka 分区怎么加", "human", 5, 17, true, "", "ku_aaaa2222");

            List<SearchLog.Row> rows = log.recent(10);
            assertEquals(2, rows.size(), rows.toString());
            // 新的在前：调参时先看最近问了什么
            assertEquals("human", rows.get(0).tier());
            assertEquals(5, rows.get(0).hits());
            assertEquals("ai", rows.get(1).tier());
            assertEquals(3, rows.get(1).hits());
            assertEquals("kafka 分区怎么加", rows.get(1).query());
            assertEquals("domain=大数据", rows.get(1).filters());
            assertEquals("ku_aaaa2222 ku_bbbb3333", rows.get(1).topBlocks());
            assertEquals(42, rows.get(1).tookMs());
            assertTrue(rows.get(1).available());
            assertTrue(rows.get(1).ts() > 0);
        }
    }

    @Test
    @DisplayName("重开同一个文件接着记，不重建表也不丢历史")
    void reopensWithoutLosingRows() {
        try (SearchLog log = open()) {
            log.write("mysql 慢查询", "human", 1, 5, true, "", "ku_cccc4444");
        }
        try (SearchLog again = open()) {
            assertEquals(1, again.count());
            again.write("redis 内存", "ai", 2, 6, true, "", "");
            assertEquals(2, again.count());
        }
    }

    @Test
    @DisplayName("关掉开关就一个字都不写")
    void disabledWritesNothing() {
        AppConfig.getInstance().set(ConfigKeys.KB_SEARCHLOG_ENABLED, "false");
        try (SearchLog log = open()) {
            log.write("任何查询", "ai", 1, 1, true, "", "");
            assertEquals(0, log.count(), "开关关着还写，日志就成了隐私负担");
        }
    }

    @Test
    @DisplayName("查询串再长也只截到上限，日志表不该变成第二份正文")
    void clipsLongText() {
        String longQuery = "如".repeat(SearchLog.MAX_TEXT + 500);
        try (SearchLog log = open()) {
            log.write(longQuery, "ai", 0, 3, true, "topic=" + "A".repeat(500), "ku_x ".repeat(100));
            SearchLog.Row row = log.recent(1).get(0);
            assertEquals(SearchLog.MAX_TEXT, row.query().length(), row.query());
            assertEquals(SearchLog.MAX_TEXT, row.filters().length());
            assertEquals(SearchLog.MAX_TEXT, row.topBlocks().length());
        }
    }

    @Test
    @DisplayName("索引不可用时也记一笔，失手和没索引是两件要分开看的事")
    void recordsUnavailableIndex() {
        try (SearchLog log = open()) {
            log.write("kafka", "ai", 0, 1, false, "", "");
            assertFalse(log.recent(1).get(0).available());
        }
    }

    @Test
    @DisplayName("超过保留天数的记录在下次写之前就被清掉")
    void prunesRowsOlderThanRetention() throws Exception {
        AppConfig.getInstance().set(ConfigKeys.KB_SEARCHLOG_RETENTION_DAYS, "7");
        try (SearchLog log = open()) {
            log.write("陈年的查询", "human", 1, 1, true, "", "");
            backdate(100);
            log.write("最近的查询", "human", 2, 2, true, "", "");

            assertEquals(1, log.pruneExpired(), "只该清掉 100 天前那条");
            assertEquals(1, log.count());
            assertEquals("最近的查询", log.recent(5).get(0).query());
        }
    }

    @Test
    @DisplayName("打开时就清一次，长期不开网页端也不会攒下一堆陈年记录")
    void prunesOnOpen() throws Exception {
        AppConfig.getInstance().set(ConfigKeys.KB_SEARCHLOG_RETENTION_DAYS, "7");
        try (SearchLog log = open()) {
            log.write("旧查询", "human", 1, 1, true, "", "");
        }
        backdate(30);
        try (SearchLog reopened = open()) {
            assertEquals(0, reopened.count(), "过期记录没在启动时清掉");
        }
    }

    @Test
    @DisplayName("库文件打不开时只是不记，不把检索一起拖倒")
    void brokenDatabaseIsNotFatal() {
        // 父目录不存在：SQLite 一定打不开
        String missing = tempDir.resolve("no-such-dir/searchlog.db").toString();
        try (SearchLog log = new SearchLog(missing)) {
            log.write("kafka", "ai", 1, 1, true, "", "");
            assertEquals(-1, log.count());
            assertTrue(log.recent(5).isEmpty());
            assertEquals(0, log.pruneExpired());
        }
    }

    @Test
    @DisplayName("点选记录按块聚合：同一块点两次记两笔，笔记级点选（块为空）不计入热门")
    void pickCountsPerBlock() {
        try (SearchLog log = open()) {
            log.writePick("ku_aaaa2222", "kafka", "分区怎么加", "human", SearchLog.ACTOR_HUMAN);
            log.writePick("ku_aaaa2222", "kafka", "分区加副本", "human", SearchLog.ACTOR_HUMAN);
            log.writePick("ku_bbbb3333", "redis", "内存淘汰", "ai", "ai:mcp");
            log.writePick("", "redis", "内存淘汰", "ai", "ai:mcp");

            Map<String, Integer> counts = log.pickCountsSince(0);
            assertEquals(2, counts.size(), counts.toString());
            assertEquals(2, counts.get("ku_aaaa2222"));
            assertEquals(1, counts.get("ku_bbbb3333"));
        }
    }

    @Test
    @DisplayName("点选记录新的在前，块/笔记/查询都留得下")
    void recentPicksNewestFirst() {
        try (SearchLog log = open()) {
            log.writePick("ku_aaaa2222", "kafka", "先问的", "human", SearchLog.ACTOR_HUMAN);
            log.writePick("ku_bbbb3333", "redis", "后问的", "ai", "ai:mcp");

            List<SearchLog.Pick> picks = log.recentPicks(10);
            assertEquals(2, picks.size());
            assertEquals("ku_bbbb3333", picks.get(0).blockId());
            assertEquals("redis", picks.get(0).noteKey());
            assertEquals("后问的", picks.get(0).query());
            assertEquals("ai", picks.get(0).tier());
            assertEquals("ai:mcp", picks.get(0).actor());
            assertEquals("ku_aaaa2222", picks.get(1).blockId());
        }
    }

    @Test
    @DisplayName("热门统计只看时间窗内的点选，旧点选不该一直霸榜")
    void pickCountsRespectWindow() throws Exception {
        try (SearchLog log = open()) {
            log.writePick("ku_aaaa2222", "kafka", "陈年热点", "human", SearchLog.ACTOR_HUMAN);
            log.writePick("ku_bbbb3333", "redis", "最近热点", "human", SearchLog.ACTOR_HUMAN);
        }
        backdateAllPicks(100);

        try (SearchLog log = open()) {
            log.writePick("ku_cccc4444", "mysql", "今天点的", "human", SearchLog.ACTOR_HUMAN);
            long since = System.currentTimeMillis() - 7 * 86_400_000L;
            Map<String, Integer> counts = log.pickCountsSince(since);
            assertEquals(1, counts.size(), counts.toString());
            assertEquals(1, counts.get("ku_cccc4444"));
        }
    }

    @Test
    @DisplayName("开关关着点选也不写")
    void disabledPicksWriteNothing() {
        AppConfig.getInstance().set(ConfigKeys.KB_SEARCHLOG_ENABLED, "false");
        try (SearchLog log = open()) {
            log.writePick("ku_aaaa2222", "kafka", "q", "human", SearchLog.ACTOR_HUMAN);
            assertTrue(log.recentPicks(5).isEmpty());
            assertTrue(log.pickCountsSince(0).isEmpty());
        }
    }

    /** 直接改盘上的 ts，模拟陈年记录：write() 只认当前时间，测试不该去伪造它。 */
    private void backdate(int daysAgo) throws Exception {
        backdateTable("kb_search_log", daysAgo);
    }

    private void backdateTable(String table, int daysAgo) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db());
             PreparedStatement ps = conn.prepareStatement(
                     "UPDATE " + table + " SET ts = ? WHERE rowid = (SELECT MIN(rowid) FROM " + table + ")")) {
            ps.setLong(1, System.currentTimeMillis() - daysAgo * 86_400_000L);
            assertEquals(1, ps.executeUpdate());
        }
    }

    private void backdateAllPicks(int daysAgo) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db());
             PreparedStatement ps = conn.prepareStatement("UPDATE kb_search_pick SET ts = ?")) {
            ps.setLong(1, System.currentTimeMillis() - daysAgo * 86_400_000L);
            assertTrue(ps.executeUpdate() >= 1);
        }
    }
}
