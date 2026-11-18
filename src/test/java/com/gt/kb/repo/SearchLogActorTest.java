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
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 检索日志的 actor 归因与 AI 块反馈：谁查的、谁标的错，都要分得开。
 * 全部跑在 @TempDir 上，不碰仓库根的 searchlog.db。
 */
class SearchLogActorTest {

    @TempDir
    Path tempDir;

    private Path db() {
        return tempDir.resolve("searchlog.db");
    }

    private SearchLog open() {
        return new SearchLog(db().toString());
    }

    @AfterEach
    void restoreConfig() {
        AppConfig.getInstance().set(ConfigKeys.KB_SEARCHLOG_ENABLED, null);
        AppConfig.getInstance().set(ConfigKeys.KB_SEARCHLOG_RETENTION_DAYS, null);
    }

    @Test
    @DisplayName("七参写入默认记成 human，八参能把 agent 客户端名带进来")
    void actorDefaultsToHumanAndCarriesAgentName() {
        try (SearchLog log = open()) {
            log.write("mysql 慢查询", "human", 2, 10, true, "", "");
            log.write("mysql 慢查询", "ai", 3, 12, true, "", "ku_aaaa2222", "ai:cursor");
            log.write("redis 内存", "ai", 0, 5, false, "", "", "  ");

            List<SearchLog.Row> rows = log.recent(10);
            assertEquals(3, rows.size());
            assertEquals(SearchLog.ACTOR_HUMAN, rows.get(0).actor(), "空白 actor 要落回 human");
            assertEquals("ai:cursor", rows.get(1).actor());
            assertEquals(SearchLog.ACTOR_HUMAN, rows.get(2).actor());
        }
    }

    @Test
    @DisplayName("B6 的老库没有 actor 列，升级后第一次打开补上，历史行不丢")
    void migratesOldTableWithoutActorColumn() throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db());
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE kb_search_log (ts INTEGER, query TEXT, tier TEXT, hits INTEGER,"
                    + " took_ms INTEGER, available INTEGER, filters TEXT, top_blocks TEXT)");
            // ts 用当前时间：打开时会按保留天数清一次，1970 年的行会被正常清掉，那就验不到补列了
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO kb_search_log VALUES(?,'陈年查询','human',1,1,1,'','ku_aaaa2222')")) {
                ps.setLong(1, System.currentTimeMillis());
                ps.executeUpdate();
            }
        }

        try (SearchLog log = open()) {
            assertEquals(1, log.count(), "补列不该把历史行弄丢");
            SearchLog.Row old = log.recent(5).get(0);
            assertEquals("陈年查询", old.query());
            assertNull(old.actor(), "历史行没有 actor，留空而不是伪造成 human");

            log.write("新查询", "ai", 1, 2, true, "", "", "ai:cursor");
            assertEquals(2, log.count());
            assertEquals("ai:cursor", log.recent(1).get(0).actor());
        }
    }

    @Test
    @DisplayName("反馈落一行，块、笔记、判定、说明与 actor 都留得下")
    void writesFeedbackRow() {
        try (SearchLog log = open()) {
            log.writeFeedback("ku_aaaa2222", "mysql", "wrong", "版本号写错了，8.0 不是 5.7", "ai:cursor");

            assertEquals(1, log.feedbackCount());
            SearchLog.Feedback f = log.recentFeedback(10, null).get(0);
            assertEquals("ku_aaaa2222", f.blockId());
            assertEquals("mysql", f.noteKey());
            assertEquals("wrong", f.verdict());
            assertEquals("版本号写错了，8.0 不是 5.7", f.comment());
            assertEquals("ai:cursor", f.actor());
            assertTrue(f.ts() > 0);
        }
    }

    @Test
    @DisplayName("判定只认三种，大小写与空白归一；别的词直接拒收")
    void verdictIsWhitelisted() {
        try (SearchLog log = open()) {
            log.writeFeedback("ku_aaaa2222", "mysql", "  OUTDATED ", "", null);
            assertEquals("outdated", log.recentFeedback(1, null).get(0).verdict());
            assertEquals(SearchLog.ACTOR_HUMAN, log.recentFeedback(1, null).get(0).actor());

            for (String bad : new String[] {"delete", "verified", "", null}) {
                assertThrows(IllegalArgumentException.class,
                        () -> log.writeFeedback("ku_aaaa2222", "mysql", bad, "", "ai:x"), String.valueOf(bad));
            }
            assertEquals(1, log.feedbackCount(), "被拒的判定不该留下半行");
        }
    }

    @Test
    @DisplayName("按判定筛待处理清单，不填就是全部")
    void filtersFeedbackByVerdict() {
        try (SearchLog log = open()) {
            log.writeFeedback("ku_aaaa2222", "mysql", "useful", "", "ai:cursor");
            log.writeFeedback("ku_bbbb3333", "redis", "wrong", "命令拼错", "ai:cursor");
            log.writeFeedback("ku_cccc4444", "kafka", "outdated", "版本已升级", "ai:claude");

            assertEquals(3, log.recentFeedback(10, null).size());
            assertEquals(3, log.recentFeedback(10, "  ").size());
            assertEquals(1, log.recentFeedback(10, "wrong").size());
            assertEquals("ku_bbbb3333", log.recentFeedback(10, "wrong").get(0).blockId());
            assertEquals(1, log.recentFeedback(10, "OUTDATED").size());
            assertEquals(1, log.recentFeedback(1, null).size(), "limit 要生效");
            assertEquals("ku_cccc4444", log.recentFeedback(1, null).get(0).blockId(), "新的在前");
        }
    }

    @Test
    @DisplayName("反馈不按保留天数清理：这块被标错过是要长期留着的治理依据")
    void feedbackSurvivesRetentionPrune() throws Exception {
        AppConfig.getInstance().set(ConfigKeys.KB_SEARCHLOG_RETENTION_DAYS, "7");
        try (SearchLog log = open()) {
            log.write("陈年查询", "human", 1, 1, true, "", "");
            log.writeFeedback("ku_aaaa2222", "mysql", "wrong", "陈年的错", "ai:cursor");
            backdate(100);

            assertEquals(1, log.pruneExpired(), "只该清掉检索日志那行");
            assertEquals(0, log.count());
            assertEquals(1, log.feedbackCount(), "反馈被一起清掉了");
            assertEquals("陈年的错", log.recentFeedback(10, null).get(0).comment());
        }
    }

    @Test
    @DisplayName("开关关掉时检索与反馈都不写：同一个库，同一份隐私决定")
    void disabledWritesNeitherLogNorFeedback() {
        AppConfig.getInstance().set(ConfigKeys.KB_SEARCHLOG_ENABLED, "false");
        try (SearchLog log = open()) {
            log.write("任何查询", "ai", 1, 1, true, "", "", "ai:cursor");
            log.writeFeedback("ku_aaaa2222", "mysql", "wrong", "任何说明", "ai:cursor");

            assertEquals(0, log.count());
            assertEquals(0, log.feedbackCount());
        }
    }

    @Test
    @DisplayName("库打不开时反馈也只是不记，不把 agent 的调用一起拖倒")
    void brokenDatabaseIsNotFatalForFeedback() {
        String missing = tempDir.resolve("no-such-dir/searchlog.db").toString();
        try (SearchLog log = new SearchLog(missing)) {
            log.writeFeedback("ku_aaaa2222", "mysql", "wrong", "说明", "ai:cursor");
            assertEquals(-1, log.feedbackCount());
            assertTrue(log.recentFeedback(10, null).isEmpty());
        }
    }

    /** 直接改盘上的 ts，模拟陈年记录：write() 只认当前时间，测试不该去伪造它。 */
    private void backdate(int daysAgo) throws Exception {
        long ts = System.currentTimeMillis() - daysAgo * 86_400_000L;
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db())) {
            try (PreparedStatement ps = conn.prepareStatement("UPDATE kb_search_log SET ts = ?")) {
                ps.setLong(1, ts);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement("UPDATE kb_block_feedback SET ts = ?")) {
                ps.setLong(1, ts);
                ps.executeUpdate();
            }
        }
    }
}