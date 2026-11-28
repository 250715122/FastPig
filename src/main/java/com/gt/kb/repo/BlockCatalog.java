package com.gt.kb.repo;

import com.gt.kb.model.BlockSummary;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.text.PinyinInitials;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.sql.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 块目录：SQLite 里的一张 kb_blocks 表，只存元数据不存正文。
 *
 * 正文的唯一真相仍是 note.md，本表是派生索引，用于块 ID → 笔记的反查、
 * 拼音前缀直达和后续阶段的治理查询。任何时候都可以从文件重建。
 *
 * 全程复用一条连接并串行化访问：WAL 下每次开关连接都会触发 checkpoint + fsync，
 * 实测逐篇刷新要 120ms 以上，复用后降到 2ms 量级。SQLite 本就是单写者，串行没有损失。
 */
public class BlockCatalog implements AutoCloseable {

    private static final Logger logger = LogManager.getLogger(BlockCatalog.class);

    private final String dbPath;
    private Connection conn;

    public BlockCatalog(String dbPath) {
        this.dbPath = dbPath;
        initialize();
    }

    private synchronized void initialize() {
        try (Statement st = connection().createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS kb_blocks (\n" +
                    "block_id TEXT PRIMARY KEY,\n" +
                    "note_key TEXT NOT NULL,\n" +
                    "title TEXT,\n" +
                    "title_pinyin TEXT,\n" +
                    "path TEXT,\n" +
                    "level INTEGER,\n" +
                    "start_line INTEGER,\n" +
                    "end_line INTEGER,\n" +
                    "chars INTEGER,\n" +
                    "content_hash TEXT,\n" +
                    "type TEXT,\n" +
                    "status TEXT,\n" +
                    "scope TEXT,\n" +
                    "superseded_by TEXT,\n" +
                    "sources TEXT,\n" +
                    "updated_at INTEGER,\n" +
                    "sensitive_level TEXT\n" +
                    ")");
            addColumnIfMissing(st, "sensitive_level", "TEXT");
            addColumnIfMissing(st, "sources", "TEXT");
            addColumnIfMissing(st, "chars", "INTEGER");
            st.execute("CREATE INDEX IF NOT EXISTS idx_kb_blocks_note ON kb_blocks(note_key)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_kb_blocks_pinyin ON kb_blocks(note_key, title_pinyin)");
            // 块级历史：正文的唯一真相仍是 note.md，这里存的是「被替换掉的那一版」快照，
            // 用于回滚。表与目录同库，目录可重建、历史不可重建，但两者都只在本机，不参与云同步。
            st.execute("CREATE TABLE IF NOT EXISTS kb_block_history (\n" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT,\n" +
                    "block_id TEXT NOT NULL,\n" +
                    "note_key TEXT NOT NULL,\n" +
                    "saved_at INTEGER NOT NULL,\n" +
                    "note_version INTEGER,\n" +
                    "title TEXT,\n" +
                    "body TEXT,\n" +
                    "type TEXT,\n" +
                    "status TEXT,\n" +
                    "scope TEXT,\n" +
                    "superseded_by TEXT,\n" +
                    "sources TEXT,\n" +
                    "sensitivity TEXT\n" +
                    ")");
            st.execute("CREATE INDEX IF NOT EXISTS idx_kb_block_history_block"
                    + " ON kb_block_history(block_id, id)");
        } catch (SQLException e) {
            throw new RuntimeException("初始化块目录失败: " + e.getMessage(), e);
        }
    }

    /**
     * 老库补列。这张表是派生索引，任何时候都能从 note.md 重建，所以补列不需要迁移数据：
     * 新列先留空，下一次保存或全量补齐就会写上真值。
     */
    private static void addColumnIfMissing(Statement st, String column, String type) throws SQLException {
        boolean present = false;
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(kb_blocks)")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    present = true;
                    break;
                }
            }
        }
        if (!present) {
            st.execute("ALTER TABLE kb_blocks ADD COLUMN " + column + " " + type);
        }
    }

    private Connection connection() throws SQLException {
        if (conn == null || conn.isClosed()) {
            conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
            try (Statement st = conn.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA synchronous=NORMAL");
                // NoteRepository 写同一个库，并发时靠 busy_timeout 排队而不是直接报 SQLITE_BUSY
                st.execute("PRAGMA busy_timeout=5000");
            }
        }
        return conn;
    }

    @Override
    public synchronized void close() {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException e) {
                logger.warn("[BlockCatalog] 关闭连接失败: {}", e.getMessage());
            }
            conn = null;
        }
    }

    /** 用一篇笔记的最新切分结果整体替换它的目录行。传入空列表等同 {@link #deleteNote}。 */
    public synchronized void replaceNote(String noteKey, List<KnowledgeBlock> blocks) {
        if (noteKey == null || noteKey.isEmpty()) {
            throw new IllegalArgumentException("noteKey 不能为空");
        }
        String sql = "INSERT INTO kb_blocks (block_id, note_key, title, title_pinyin, path, level,"
                + " start_line, end_line, chars, content_hash, type, status, scope, superseded_by, sources,"
                + " updated_at, sensitive_level)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try {
            Connection c = connection();
            c.setAutoCommit(false);
            try {
                Map<String, Long> previousUpdatedAt = updatedAtByBlock(c, noteKey);
                try (PreparedStatement del = c.prepareStatement("DELETE FROM kb_blocks WHERE note_key = ?")) {
                    del.setString(1, noteKey);
                    del.executeUpdate();
                }
                long now = System.currentTimeMillis();
                try (PreparedStatement ins = c.prepareStatement(sql)) {
                    for (KnowledgeBlock b : blocks) {
                        ins.setString(1, b.id());
                        ins.setString(2, noteKey);
                        ins.setString(3, b.title());
                        ins.setString(4, PinyinInitials.of(b.title()));
                        ins.setString(5, pathJson(b.path()));
                        ins.setInt(6, b.level());
                        ins.setInt(7, b.startLine());
                        ins.setInt(8, b.endLine());
                        // 超大块检查用：正文长度在切分时就定了，报表不必再打开 note.md
                        ins.setInt(9, b.body() == null ? 0 : b.body().length());
                        ins.setString(10, b.contentHash());
                        ins.setString(11, b.meta().type());
                        ins.setString(12, b.meta().status());
                        ins.setString(13, b.meta().scope());
                        ins.setString(14, b.meta().supersededBy());
                        ins.setString(15, String.join(",", b.meta().sources()));
                        // 没写 upd 的块沿用上次目录里的时间：否则每次保存都会把所有块刷新成「刚更新」，
                        // 「长期未验证」这项检查就永远查不出东西。新块才记本次刷新时间（约等于首次见到它的时间）。
                        ins.setLong(16, b.meta().updatedAt() != null
                                ? b.meta().updatedAt()
                                : previousUpdatedAt.getOrDefault(b.id(), now));
                        ins.setString(17, b.meta().sensitivity());
                        ins.addBatch();
                    }
                    ins.executeBatch();
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new RuntimeException("刷新块目录失败: " + noteKey + ", " + e.getMessage(), e);
        }
    }

    private static Map<String, Long> updatedAtByBlock(Connection c, String noteKey) throws SQLException {
        Map<String, Long> out = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT block_id, updated_at FROM kb_blocks WHERE note_key = ?")) {
            ps.setString(1, noteKey);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1), rs.getLong(2));
                }
            }
        }
        return out;
    }

    /** 一篇笔记当前目录里的块哈希：保存时据此判断哪些块内容变了，只为它们写 {@code upd}。 */
    public synchronized Map<String, String> contentHashes(String noteKey) {
        Map<String, String> out = new LinkedHashMap<>();
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT block_id, content_hash FROM kb_blocks WHERE note_key = ?")) {
            ps.setString(1, noteKey);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1), rs.getString(2) == null ? "" : rs.getString(2));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("查询块哈希失败: " + noteKey + ", " + e.getMessage(), e);
        }
        return out;
    }

    public synchronized void deleteNote(String noteKey) {
        try (PreparedStatement ps = connection().prepareStatement("DELETE FROM kb_blocks WHERE note_key = ?")) {
            ps.setString(1, noteKey);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("删除块目录失败: " + noteKey + ", " + e.getMessage(), e);
        }
    }

    public synchronized Optional<String> findNoteKey(String blockId) {
        try (PreparedStatement ps = connection().prepareStatement("SELECT note_key FROM kb_blocks WHERE block_id = ?")) {
            ps.setString(1, blockId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new RuntimeException("查询块目录失败: " + blockId + ", " + e.getMessage(), e);
        }
    }

    /**
     * 拼音/英文前缀直达。首字母段与全拼段都参与匹配，所以 "sy" 和 "suoyin" 命中同一批块。
     *
     * 返回带标题与行号的 {@link BlockSummary}，调用方可以直接渲染候选并跳转，不必再回查一次。
     *
     * @param noteKey 限定笔记；null 或空串表示跨全部笔记
     * @param prefix  前缀，大小写不敏感；空串返回全部
     */
    public synchronized List<BlockSummary> searchByTitlePrefix(String noteKey, String prefix, int limit) {
        boolean scoped = noteKey != null && !noteKey.isEmpty();
        String p = prefix == null ? "" : prefix.strip().toLowerCase();
        StringBuilder sql = new StringBuilder(
                "SELECT block_id, note_key, title, level, start_line, end_line FROM kb_blocks WHERE ");
        if (scoped) {
            sql.append("note_key = ? AND ");
        }
        sql.append("(title_pinyin LIKE ? ESCAPE '\\' OR title_pinyin LIKE ? ESCAPE '\\')")
                .append(" ORDER BY note_key, start_line LIMIT ?");

        List<BlockSummary> out = new ArrayList<>();
        try (PreparedStatement ps = connection().prepareStatement(sql.toString())) {
            int i = 1;
            if (scoped) {
                ps.setString(i++, noteKey);
            }
            String head = likePrefix(p);
            ps.setString(i++, head);
            ps.setString(i++, "%" + PinyinInitials.SEPARATOR + head);
            ps.setInt(i, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new BlockSummary(rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getInt(4), rs.getInt(5), rs.getInt(6)));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("前缀查询块目录失败: " + e.getMessage(), e);
        }
        return out;
    }

    /** 目录是否还没建立过。老库首次使用时据此触发一次全量补齐。 */
    public synchronized boolean isEmpty() {
        try (Statement st = connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT 1 FROM kb_blocks LIMIT 1")) {
            return !rs.next();
        } catch (SQLException e) {
            throw new RuntimeException("查询块目录失败: " + e.getMessage(), e);
        }
    }

    /**
     * 一篇笔记的全部块，按原文行号排序。树形目录懒加载块节点用。
     *
     * 与 {@code BlockRepository.listBlocks} 的区别：这里只读派生表，不碰文件也不重新切分，
     * 因此展开节点是毫秒级的；代价是它反映的是上次保存时的切分结果。
     */
    public synchronized List<BlockSummary> listNote(String noteKey) {
        String sql = "SELECT block_id, note_key, title, level, start_line, end_line FROM kb_blocks"
                + " WHERE note_key = ? ORDER BY start_line, block_id";
        List<BlockSummary> out = new ArrayList<>();
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, noteKey);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new BlockSummary(rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getInt(4), rs.getInt(5), rs.getInt(6)));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("列出笔记块失败: " + noteKey + ", " + e.getMessage(), e);
        }
        return out;
    }

    /** 每篇笔记的块数。一次 GROUP BY 取全量，避免目录刷新时逐篇查询。 */
    public synchronized Map<String, Integer> countByNote() {
        Map<String, Integer> out = new LinkedHashMap<>();
        try (Statement st = connection().createStatement();
             ResultSet rs = st.executeQuery("SELECT note_key, COUNT(*) FROM kb_blocks GROUP BY note_key")) {
            while (rs.next()) {
                out.put(rs.getString(1), rs.getInt(2));
            }
        } catch (SQLException e) {
            throw new RuntimeException("统计块目录失败: " + e.getMessage(), e);
        }
        return out;
    }

    /** 已标了分级敏感度的块，供治理清单与「开 AI 可见前先看一眼」用。secret 不在这里，它压根不进索引。 */
    public synchronized List<SensitiveRow> listSensitive() {
        String sql = "SELECT block_id, note_key, title, sensitive_level FROM kb_blocks"
                + " WHERE sensitive_level IS NOT NULL AND sensitive_level <> '' AND sensitive_level <> 'none'"
                + " ORDER BY note_key, start_line";
        List<SensitiveRow> out = new ArrayList<>();
        try (Statement st = connection().createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(new SensitiveRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)));
            }
        } catch (SQLException e) {
            throw new RuntimeException("列出敏感块失败: " + e.getMessage(), e);
        }
        return out;
    }

    public record SensitiveRow(String blockId, String noteKey, String title, String level) {
    }

    /** 目录全量行，健康报告据此做跨块检查（悬空引用、超大块、热门未验证）。 */
    public record BlockRow(String blockId, String noteKey, String title, String type, String status,
                           String scope, String supersededBy, List<String> sources, long updatedAt,
                           String sensitiveLevel, int startLine, int endLine, int chars) {
    }

    /** 全量块行，按笔记与行号排序；一篇几百块量级，报表一次拉全比多次 SQL 更省事。 */
    public synchronized List<BlockRow> allRows() {
        List<BlockRow> out = new ArrayList<>();
        try (Statement st = connection().createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT block_id, note_key, title, type, status, scope, superseded_by, sources,"
                             + " updated_at, sensitive_level, start_line, end_line, chars FROM kb_blocks"
                             + " ORDER BY note_key, start_line, block_id")) {
            while (rs.next()) {
                out.add(new BlockRow(
                        rs.getString(1), rs.getString(2), nullToEmpty(rs.getString(3)),
                        nullToEmpty(rs.getString(4)), nullToEmpty(rs.getString(5)),
                        nullToEmpty(rs.getString(6)), nullToEmpty(rs.getString(7)),
                        splitSources(rs.getString(8)), rs.getLong(9),
                        nullToEmpty(rs.getString(10)), rs.getInt(11), rs.getInt(12), rs.getInt(13)));
            }
        } catch (SQLException e) {
            throw new RuntimeException("列出块目录失败: " + e.getMessage(), e);
        }
        return out;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    // ==================== 块级历史 ====================

    /** 一版旧正文快照。id 自增，越大越新；回滚按 id 取。 */
    public record HistoryRow(long id, String blockId, String noteKey, long savedAt, int noteVersion,
                             String title, String body, String type, String status, String scope,
                             String supersededBy, List<String> sources, String sensitivity) {
    }

    /**
     * 把一批「被替换掉」的旧块快照入库，并按上限裁剪每个块的历史。
     *
     * @param maxPerBlock 每个块保留的代数；≤0 表示不记录
     */
    public synchronized void addHistory(String noteKey, int noteVersion, List<KnowledgeBlock> blocks,
                                        long savedAt, int maxPerBlock) {
        if (maxPerBlock <= 0 || blocks == null || blocks.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO kb_block_history (block_id, note_key, saved_at, note_version, title,"
                + " body, type, status, scope, superseded_by, sources, sensitivity)"
                + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?)";
        try {
            Connection c = connection();
            c.setAutoCommit(false);
            try {
                try (PreparedStatement ins = c.prepareStatement(sql);
                     PreparedStatement trim = c.prepareStatement(
                             "DELETE FROM kb_block_history WHERE block_id = ? AND id NOT IN"
                                     + " (SELECT id FROM kb_block_history WHERE block_id = ?"
                                     + " ORDER BY id DESC LIMIT ?)")) {
                    for (KnowledgeBlock b : blocks) {
                        ins.setString(1, b.id());
                        ins.setString(2, noteKey);
                        ins.setLong(3, savedAt);
                        ins.setInt(4, noteVersion);
                        ins.setString(5, b.title());
                        ins.setString(6, b.body());
                        ins.setString(7, b.meta().type());
                        ins.setString(8, b.meta().status());
                        ins.setString(9, b.meta().scope());
                        ins.setString(10, b.meta().supersededBy());
                        ins.setString(11, String.join(",", b.meta().sources()));
                        ins.setString(12, b.meta().sensitivity());
                        ins.addBatch();
                        trim.setString(1, b.id());
                        trim.setString(2, b.id());
                        trim.setInt(3, maxPerBlock);
                        trim.addBatch();
                    }
                    ins.executeBatch();
                    trim.executeBatch();
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new RuntimeException("记录块历史失败: " + noteKey + ", " + e.getMessage(), e);
        }
    }

    /** 某个块的历史，新的在前。 */
    public synchronized List<HistoryRow> history(String blockId, int limit) {
        List<HistoryRow> out = new ArrayList<>();
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT id, block_id, note_key, saved_at, note_version, title, body, type, status,"
                        + " scope, superseded_by, sources, sensitivity FROM kb_block_history"
                        + " WHERE block_id = ? ORDER BY id DESC LIMIT ?")) {
            ps.setString(1, blockId);
            ps.setInt(2, Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(historyRow(rs));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("查询块历史失败: " + blockId + ", " + e.getMessage(), e);
        }
        return out;
    }

    /** 按 id 取一版历史；块已被删除时仍能读到，回滚时再判断目标块是否还在。 */
    public synchronized Optional<HistoryRow> historyEntry(long id) {
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT id, block_id, note_key, saved_at, note_version, title, body, type, status,"
                        + " scope, superseded_by, sources, sensitivity FROM kb_block_history WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(historyRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new RuntimeException("查询块历史失败: " + id + ", " + e.getMessage(), e);
        }
    }

    private static HistoryRow historyRow(ResultSet rs) throws SQLException {
        return new HistoryRow(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                rs.getInt(5), nullToEmpty(rs.getString(6)),
                rs.getString(7) == null ? "" : rs.getString(7),
                nullToEmpty(rs.getString(8)), nullToEmpty(rs.getString(9)), nullToEmpty(rs.getString(10)),
                nullToEmpty(rs.getString(11)), splitSources(rs.getString(12)),
                nullToEmpty(rs.getString(13)));
    }

    private static List<String> splitSources(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String v = part.strip();
            if (!v.isEmpty()) {
                out.add(v);
            }
        }
        return List.copyOf(out);
    }

    /** LIKE 前缀转义：用户输入里的 % _ \ 必须当字面量，否则前缀直达会变成任意匹配。 */
    private static String likePrefix(String prefix) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < prefix.length(); i++) {
            char c = prefix.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.append('%').toString();
    }

    private static String pathJson(List<String> path) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < path.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            quote(sb, path.get(i));
        }
        return sb.append(']').toString();
    }

    private static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}