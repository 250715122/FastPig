package com.gt.kb.repo;

import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 检索日志：一次搜索一行，记下谁问了什么、走的哪一档、回来几条、谁排在最前。
 *
 * 单独一个 searchlog.db，不放 fastpig.db：整库同步模式会把 fastpig.db 原样上传，
 * 而查询串是「这个人此刻在想什么」，是这份数据里最不该上行的一样。
 * AI 对块的反馈（{@code kb_block_feedback}）同理放这里：反馈说明里常带着当时的查询上下文。
 *
 * 写失败只打日志，不往外抛：调参用的记录不该让一次检索失败。
 */
public final class SearchLog implements AutoCloseable {

    private static final Logger logger = LogManager.getLogger(SearchLog.class);

    /** 查询串与命中块列表都截到这里，日志表不该变成第二份正文。 */
    public static final int MAX_TEXT = 200;

    /** 攒够这么多条再清一次过期记录：清表是写操作，不能每查一次就来一遍。 */
    private static final int PRUNE_EVERY = 200;

    /** 人在网页端/桌面端检索时的 actor；agent 走 {@code ai:<客户端名>}。 */
    public static final String ACTOR_HUMAN = "human";
    public static final String ACTOR_AI_PREFIX = "ai:";

    /** AI 反馈只认这三种，wrong/outdated 是要人处理的信号。 */
    public static final Set<String> VERDICTS = Set.of("useful", "wrong", "outdated");

    /** 一行的读回视图，字段与建表语句同序。 */
    public record Row(long ts, String query, String tier, int hits, long tookMs,
                      boolean available, String filters, String topBlocks, String actor) {
    }

    /** 一条 AI 反馈的读回视图。 */
    public record Feedback(long ts, String blockId, String noteKey, String verdict,
                           String comment, String actor) {
    }

    /** 一次「检索结果被点开」的记录；策展优先级（热门但未验证）据此统计。 */
    public record Pick(long ts, String blockId, String noteKey, String query, String tier, String actor) {
    }

    private final String dbPath;
    private Connection conn;
    private int writesSincePrune;
    private boolean broken;

    public SearchLog(String dbPath) {
        this.dbPath = dbPath;
        initialize();
    }

    /**
     * 打不开就自己退出服务：检索日志是调参用的旁路，
     * 一份写不进去的记录不该让网页端起不来，也不该让一次检索失败。
     */
    private synchronized void initialize() {
        try (Statement st = connection().createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS kb_search_log (\n" +
                    "ts INTEGER,\n" +
                    "query TEXT,\n" +
                    "tier TEXT,\n" +
                    "hits INTEGER,\n" +
                    "took_ms INTEGER,\n" +
                    "available INTEGER,\n" +
                    "filters TEXT,\n" +
                    "top_blocks TEXT,\n" +
                    "actor TEXT\n" +
                    ")");
            // 没有主键：同一毫秒的两次查询是常态，按 ts 查而不是按 id
            st.execute("CREATE INDEX IF NOT EXISTS idx_kb_search_log_ts ON kb_search_log(ts)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_kb_search_log_tier ON kb_search_log(tier, ts)");
            addColumnIfMissing(st, "kb_search_log", "actor", "TEXT");
            st.execute("CREATE TABLE IF NOT EXISTS kb_block_feedback (\n" +
                    "ts INTEGER,\n" +
                    "block_id TEXT,\n" +
                    "note_key TEXT,\n" +
                    "verdict TEXT,\n" +
                    "comment TEXT,\n" +
                    "actor TEXT\n" +
                    ")");
            st.execute("CREATE INDEX IF NOT EXISTS idx_kb_block_feedback_ts ON kb_block_feedback(ts)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_kb_block_feedback_block ON kb_block_feedback(block_id)");
            st.execute("CREATE TABLE IF NOT EXISTS kb_search_pick (\n" +
                    "ts INTEGER,\n" +
                    "block_id TEXT,\n" +
                    "note_key TEXT,\n" +
                    "query TEXT,\n" +
                    "tier TEXT,\n" +
                    "actor TEXT\n" +
                    ")");
            st.execute("CREATE INDEX IF NOT EXISTS idx_kb_search_pick_ts ON kb_search_pick(ts)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_kb_search_pick_block ON kb_search_pick(block_id, ts)");
        } catch (SQLException e) {
            broken = true;
            close();
            logger.warn("[SearchLog] 检索日志不可用，本次运行不记录: {}", e.getMessage());
            return;
        }
        pruneExpired();
    }

    /** 老库补列：B6 建的表没有 actor，升级后第一次打开时补上，历史行留空。 */
    private static void addColumnIfMissing(Statement st, String table, String column, String type)
            throws SQLException {
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return;
                }
            }
        }
        st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
    }

    private Connection connection() throws SQLException {
        if (conn == null || conn.isClosed()) {
            conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA synchronous=NORMAL");
                // 网页端多个标签页并发检索，撞车时排队而不是抛 SQLITE_BUSY
                st.execute("PRAGMA busy_timeout=5000");
            }
        }
        return conn;
    }

    /**
     * 记一次检索。
     *
     * @param filters 收窄条件原样存字符串（domain=运维 layer=curated 这种），便于看是谁把结果卡没了
     * @param topBlocks 排在最前的几个块 ID，失手时先看这里
     */
    public void write(String query, String tier, int hits, long tookMs, boolean available,
                      String filters, String topBlocks) {
        write(query, tier, hits, tookMs, available, filters, topBlocks, ACTOR_HUMAN);
    }

    /** 同上，多一个 actor：人在用还是哪个 agent 在用，调参时要分得开。 */
    public void write(String query, String tier, int hits, long tookMs, boolean available,
                      String filters, String topBlocks, String actor) {
        if (broken || !AppConfig.getInstance().getBoolean(ConfigKeys.KB_SEARCHLOG_ENABLED)) {
            return;
        }
        String sql = "INSERT INTO kb_search_log(ts, query, tier, hits, took_ms, available, filters, top_blocks, actor)"
                + " VALUES(?,?,?,?,?,?,?,?,?)";
        synchronized (this) {
            try (PreparedStatement ps = connection().prepareStatement(sql)) {
                ps.setLong(1, System.currentTimeMillis());
                ps.setString(2, clip(query));
                ps.setString(3, tier == null ? "" : tier);
                ps.setInt(4, hits);
                ps.setLong(5, tookMs);
                ps.setInt(6, available ? 1 : 0);
                ps.setString(7, clip(filters));
                ps.setString(8, clip(topBlocks));
                ps.setString(9, clip(actor == null || actor.isBlank() ? ACTOR_HUMAN : actor));
                ps.executeUpdate();
                if (++writesSincePrune >= PRUNE_EVERY) {
                    writesSincePrune = 0;
                    pruneExpired();
                }
            } catch (SQLException e) {
                logger.warn("[SearchLog] 写入检索日志失败: {}", e.getMessage());
            }
        }
    }

    /**
     * 记一条 AI 对块的反馈。
     *
     * 反馈不改笔记：wrong/outdated 只是给人看的待处理信号，改不改由人决定。
     * 与检索日志不同，它不按保留天数清理——量小，且「这块被标错过」是要长期留着的治理依据。
     * 但 {@code kb.searchlog.enabled} 关掉时同样不写：同一个库，同一份隐私决定。
     */
    public void writeFeedback(String blockId, String noteKey, String verdict, String comment, String actor) {
        if (broken || !AppConfig.getInstance().getBoolean(ConfigKeys.KB_SEARCHLOG_ENABLED)) {
            return;
        }
        String v = verdict == null ? "" : verdict.strip().toLowerCase(Locale.ROOT);
        if (!VERDICTS.contains(v)) {
            throw new IllegalArgumentException("反馈只认 useful/wrong/outdated，收到 " + verdict);
        }
        String sql = "INSERT INTO kb_block_feedback(ts, block_id, note_key, verdict, comment, actor)"
                + " VALUES(?,?,?,?,?,?)";
        synchronized (this) {
            try (PreparedStatement ps = connection().prepareStatement(sql)) {
                ps.setLong(1, System.currentTimeMillis());
                ps.setString(2, clip(blockId));
                ps.setString(3, clip(noteKey));
                ps.setString(4, v);
                ps.setString(5, clip(comment));
                ps.setString(6, clip(actor == null || actor.isBlank() ? ACTOR_HUMAN : actor));
                ps.executeUpdate();
            } catch (SQLException e) {
                logger.warn("[SearchLog] 写入块反馈失败: {}", e.getMessage());
            }
        }
    }

    /**
     * 记一次「检索结果被点开」。
     *
     * block_id 为空表示点开的是整篇笔记（note 级命中），这类记录不参与「热门但未验证」。
     * 与反馈一样长期保留：它说明的是「这个块确实被人用上了」，是策展依据而不是调试日志。
     */
    public void writePick(String blockId, String noteKey, String query, String tier, String actor) {
        if (broken || !AppConfig.getInstance().getBoolean(ConfigKeys.KB_SEARCHLOG_ENABLED)) {
            return;
        }
        String sql = "INSERT INTO kb_search_pick(ts, block_id, note_key, query, tier, actor)"
                + " VALUES(?,?,?,?,?,?)";
        synchronized (this) {
            try (PreparedStatement ps = connection().prepareStatement(sql)) {
                ps.setLong(1, System.currentTimeMillis());
                ps.setString(2, clip(blockId));
                ps.setString(3, clip(noteKey));
                ps.setString(4, clip(query));
                ps.setString(5, clip(tier));
                ps.setString(6, clip(actor == null || actor.isBlank() ? ACTOR_HUMAN : actor));
                ps.executeUpdate();
            } catch (SQLException e) {
                logger.warn("[SearchLog] 写入点选记录失败: {}", e.getMessage());
            }
        }
    }

    /** 最近若干条点选，新的在前。 */
    public synchronized List<Pick> recentPicks(int limit) {
        if (broken) {
            return List.of();
        }
        List<Pick> out = new ArrayList<>();
        String sql = "SELECT ts, block_id, note_key, query, tier, actor FROM kb_search_pick"
                + " ORDER BY ts DESC, rowid DESC LIMIT ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setInt(1, Math.max(0, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Pick(rs.getLong(1), rs.getString(2), rs.getString(3),
                            rs.getString(4), rs.getString(5), rs.getString(6)));
                }
            }
        } catch (SQLException e) {
            logger.warn("[SearchLog] 读取点选记录失败: {}", e.getMessage());
        }
        return out;
    }

    /**
     * 自 {@code sinceMs} 起每个块被点开的次数。健康报告的「热门但未验证」用它。
     *
     * 只统计有块 ID 的记录；跨库（catalog 在 fastpig.db）由调用方合并。
     */
    public synchronized Map<String, Integer> pickCountsSince(long sinceMs) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (broken) {
            return out;
        }
        String sql = "SELECT block_id, COUNT(*) FROM kb_search_pick"
                + " WHERE ts >= ? AND block_id <> '' GROUP BY block_id ORDER BY COUNT(*) DESC";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setLong(1, Math.max(0, sinceMs));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1), rs.getInt(2));
                }
            }
        } catch (SQLException e) {
            logger.warn("[SearchLog] 统计点选失败: {}", e.getMessage());
        }
        return out;
    }

    /** 最近若干条，新的在前。 */
    public synchronized List<Row> recent(int limit) {
        if (broken) {
            return List.of();
        }
        List<Row> out = new ArrayList<>();
        String sql = "SELECT ts, query, tier, hits, took_ms, available, filters, top_blocks, actor"
                + " FROM kb_search_log ORDER BY ts DESC, rowid DESC LIMIT ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setInt(1, Math.max(0, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                            rs.getLong(5), rs.getInt(6) == 1, rs.getString(7), rs.getString(8),
                            rs.getString(9)));
                }
            }
        } catch (SQLException e) {
            logger.warn("[SearchLog] 读取检索日志失败: {}", e.getMessage());
        }
        return out;
    }

    /** 最近若干条反馈，新的在前；{@code verdict} 为空表示不限。 */
    public synchronized List<Feedback> recentFeedback(int limit, String verdict) {
        if (broken) {
            return List.of();
        }
        List<Feedback> out = new ArrayList<>();
        String v = verdict == null || verdict.isBlank() ? null : verdict.strip().toLowerCase(Locale.ROOT);
        String sql = "SELECT ts, block_id, note_key, verdict, comment, actor FROM kb_block_feedback"
                + (v == null ? "" : " WHERE verdict = ?")
                + " ORDER BY ts DESC, rowid DESC LIMIT ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            int i = 1;
            if (v != null) {
                ps.setString(i++, v);
            }
            ps.setInt(i, Math.max(0, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Feedback(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getString(6)));
                }
            }
        } catch (SQLException e) {
            logger.warn("[SearchLog] 读取块反馈失败: {}", e.getMessage());
        }
        return out;
    }

    public synchronized long feedbackCount() {
        if (broken) {
            return -1;
        }
        try (Statement st = connection().createStatement(); ResultSet rs = st.executeQuery(
                "SELECT COUNT(*) FROM kb_block_feedback")) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (SQLException e) {
            logger.warn("[SearchLog] 统计块反馈失败: {}", e.getMessage());
            return -1;
        }
    }

    public synchronized long count() {
        if (broken) {
            return -1;
        }
        try (Statement st = connection().createStatement(); ResultSet rs = st.executeQuery(
                "SELECT COUNT(*) FROM kb_search_log")) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (SQLException e) {
            logger.warn("[SearchLog] 统计检索日志失败: {}", e.getMessage());
            return -1;
        }
    }

    /**
     * 按 kb.searchlog.retention.days 删掉过期的行。
     *
     * 保留天数只认配置，不做「0 表示永久」这种特例：真要留全量，导出成文件比留在表里合适。
     */
    public synchronized int pruneExpired() {
        if (broken) {
            return 0;
        }
        int days = AppConfig.getInstance().getInt(ConfigKeys.KB_SEARCHLOG_RETENTION_DAYS);
        if (days <= 0) {
            return 0;
        }
        long cutoff = System.currentTimeMillis() - days * 86_400_000L;
        try (PreparedStatement ps = connection().prepareStatement(
                "DELETE FROM kb_search_log WHERE ts < ?")) {
            ps.setLong(1, cutoff);
            int n = ps.executeUpdate();
            if (n > 0) {
                logger.info("[SearchLog] 清掉 {} 条 {} 天前的检索日志", n, days);
            }
            return n;
        } catch (SQLException e) {
            logger.warn("[SearchLog] 清理过期日志失败: {}", e.getMessage());
            return 0;
        }
    }

    private static String clip(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        return value.length() <= MAX_TEXT ? value : value.substring(0, MAX_TEXT);
    }

    @Override
    public synchronized void close() {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException e) {
                logger.warn("[SearchLog] 关闭连接失败: {}", e.getMessage());
            }
            conn = null;
        }
    }
}
