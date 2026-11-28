package com.gt.kb.source;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import com.gt.kb.SnapshotExporter;
import com.gt.kb.id.BlockStatus;
import com.gt.kb.text.Analyzers;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.lucene.analysis.Analyzer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一个挂载的只读知识源：别的项目（或本机另一份知识库）导出的知识快照。
 *
 * 认两种路径写法：快照目录（读其中的 {@code blocks.jsonl}）或直接指向 {@code blocks.jsonl}。
 * 只读是结构性的——这里没有任何写入口，快照文件由对方项目的 SnapshotExporter 生成。
 *
 * 检索用与本地索引同一个分词器（index.analyzer）与一套轻量 BM25，分数只在单个源内部可比，
 * 跨源合并由 {@link MountedSources} 按来源别名的顺序与条数配额控制，不拿两边的分数硬比。
 * 文件改了（mtime 或大小变化）下次检索自动重载；文件坏了只让这个源空着，不影响本地检索。
 */
public final class SnapshotSource {

    private static final Logger logger = LogManager.getLogger(SnapshotSource.class);
    private static final Gson GSON = new Gson();
    private static final String FIELD = "text";
    private static final float K1 = 1.2f;
    private static final float B = 0.75f;
    private static final int TITLE_WEIGHT = 3;
    private static final int CRUMB_WEIGHT = 2;

    /** 命中一条挂载块。body 已是快照里的 AI 可见正文（敏感块在导出时就被剔除/打码）。 */
    public record Hit(String blockId, String noteKey, String noteDesc, String title, String breadcrumb,
                      String status, String domain, String topic, String type, String layer,
                      int startLine, int endLine, String body, float score) {
    }

    private final String alias;
    private final Path path;
    private volatile Loaded loaded;

    public SnapshotSource(String alias, Path path) {
        this.alias = alias;
        this.path = path;
    }

    public String alias() {
        return alias;
    }

    public Path path() {
        return path;
    }

    /** 按标题/面包屑/正文打分，只回前 limit 条；文件不存在或解析失败时返回空列表。 */
    public List<Hit> search(String query, Map<String, String> filter, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        Loaded snap = snapshot();
        if (snap.docs.isEmpty()) {
            return List.of();
        }
        Set<String> terms;
        try {
            terms = new LinkedHashSet<>(Analyzers.terms(snap.analyzer, FIELD, query));
        } catch (IOException e) {
            return List.of();
        }
        if (terms.isEmpty()) {
            return List.of();
        }
        List<Hit> scored = new ArrayList<>();
        for (Doc doc : snap.docs) {
            if (!matches(doc.block, filter)) {
                continue;
            }
            float score = score(doc, terms, snap);
            if (score > 0) {
                scored.add(toHit(doc.block, score));
            }
        }
        scored.sort(Comparator.comparing(Hit::score).reversed()
                .thenComparing(Hit::blockId));
        return scored.size() > limit ? new ArrayList<>(scored.subList(0, limit)) : scored;
    }

    /** 按块 ID 找一条，供 kb_get_block 解析挂载源的 cite；不在本源里返回 null。 */
    public Hit find(String blockId) {
        if (blockId == null || blockId.isBlank()) {
            return null;
        }
        for (Doc doc : snapshot().docs) {
            if (doc.block.blockId().equals(blockId)) {
                return toHit(doc.block, 0f);
            }
        }
        return null;
    }

    public int blockCount() {
        return snapshot().docs.size();
    }

    // ==================== 加载 ====================

    private Path blocksFile() {
        return Files.isDirectory(path) ? path.resolve(SnapshotExporter.BLOCKS) : path;
    }

    /**
     * 文件状态没变就复用上次解析结果。检查放在同步块外——热路径上每次检索都进来，
     * 只有 mtime/大小/分词器变化才需要拿锁重读。
     */
    private Loaded snapshot() {
        Path file = blocksFile();
        long modified;
        long size;
        try {
            if (!Files.isRegularFile(file)) {
                return missing();
            }
            modified = Files.getLastModifiedTime(file).toMillis();
            size = Files.size(file);
        } catch (IOException e) {
            return missing();
        }
        String analyzerName = String.valueOf(AppConfig.getInstance().getString(ConfigKeys.INDEX_ANALYZER));
        Loaded cur = loaded;
        if (cur != null && cur.modified == modified && cur.size == size
                && analyzerName.equals(cur.analyzerName)) {
            return cur;
        }
        synchronized (this) {
            cur = loaded;
            if (cur != null && cur.modified == modified && cur.size == size
                    && analyzerName.equals(cur.analyzerName)) {
                return cur;
            }
            loaded = read(file, modified, size, analyzerName);
            return loaded;
        }
    }

    private Loaded missing() {
        Loaded cur = loaded;
        if (cur == null || !cur.docs.isEmpty()) {
            logger.warn("[知识源] 快照不存在，源 {} 暂时空着: {}", alias, path);
            loaded = new Loaded(-1, -1, "", Analyzers.forName("standard"), List.of(), Map.of(), 0);
        }
        return loaded;
    }

    private Loaded read(Path file, long modified, long size, String analyzerName) {
        Analyzer analyzer = Analyzers.forName(analyzerName);
        List<Doc> docs = new ArrayList<>();
        Map<String, Integer> df = new HashMap<>();
        int bad = 0;
        long totalLen = 0;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                SnapshotExporter.ExportBlock block;
                try {
                    block = GSON.fromJson(line, SnapshotExporter.ExportBlock.class);
                } catch (JsonParseException e) {
                    bad++;
                    continue;
                }
                // 快照本身已剔除受限块与 secret/high；这里再挡一次，防止手改过的文件绕过
                if (block == null || block.blockId() == null || block.blockId().isBlank()
                        || BlockStatus.isRestricted(block.status())) {
                    bad++;
                    continue;
                }
                Map<String, Integer> tf = new HashMap<>();
                countTerms(tf, analyzer, block.title(), TITLE_WEIGHT);
                countTerms(tf, analyzer, block.breadcrumb(), CRUMB_WEIGHT);
                countTerms(tf, analyzer, block.body(), 1);
                int len = tf.values().stream().mapToInt(Integer::intValue).sum();
                for (String term : tf.keySet()) {
                    df.merge(term, 1, Integer::sum);
                }
                docs.add(new Doc(block, tf, len));
                totalLen += len;
            }
        } catch (IOException e) {
            logger.warn("[知识源] 读取快照失败，源 {} 暂时空着: {} ({})", alias, file, e.getMessage());
            return new Loaded(modified, size, analyzerName, analyzer, List.of(), Map.of(), 0);
        }
        if (bad > 0) {
            logger.warn("[知识源] {} 有 {} 行无法解析或已受限，已跳过", alias, bad);
        }
        double avgLen = docs.isEmpty() ? 0 : (double) totalLen / docs.size();
        logger.info("[知识源] 已加载 {}: {} 块（{}）", alias, docs.size(), file);
        return new Loaded(modified, size, analyzerName, analyzer, List.copyOf(docs), Map.copyOf(df), avgLen);
    }

    private static void countTerms(Map<String, Integer> tf, Analyzer analyzer, String text, int weight) {
        try {
            for (String term : Analyzers.terms(analyzer, FIELD, text)) {
                tf.merge(term, weight, Integer::sum);
            }
        } catch (IOException e) {
            // 单个字段切词失败只丢这一段的信号，不影响整块
        }
    }

    // ==================== 打分与过滤 ====================

    /** 轻量 BM25：字段权重折进词频，k1/b 固定。 */
    private static float score(Doc doc, Set<String> terms, Loaded snap) {
        int n = snap.docs.size();
        double avgLen = snap.avgLen <= 0 ? 1 : snap.avgLen;
        double norm = K1 * (1 - B + B * doc.len / avgLen);
        double sum = 0;
        for (String term : terms) {
            Integer tf = doc.tf.get(term);
            if (tf == null) {
                continue;
            }
            int df = snap.df.getOrDefault(term, 0);
            double idf = Math.log(1 + (n - df + 0.5) / (df + 0.5));
            sum += idf * (tf * (K1 + 1)) / (tf + norm);
        }
        return (float) sum;
    }

    private static boolean matches(SnapshotExporter.ExportBlock block, Map<String, String> filter) {
        return matchesOne(filter.get("domain"), block.domain())
                && matchesOne(filter.get("topic"), block.topic())
                && matchesOne(filter.get("type"), block.type())
                && matchesOne(filter.get("layer"), block.layer());
    }

    /** 参数允许逗号分隔多个值，与服务端 filterFor 的拆法一致；没填就是不限。 */
    private static boolean matchesOne(String wanted, String actual) {
        if (wanted == null || wanted.isBlank()) {
            return true;
        }
        for (String value : wanted.split(",")) {
            if (value.trim().equalsIgnoreCase(actual == null ? "" : actual)) {
                return true;
            }
        }
        return false;
    }

    private static Hit toHit(SnapshotExporter.ExportBlock b, float score) {
        return new Hit(b.blockId(), b.noteKey(), b.noteDesc(), b.title(), b.breadcrumb(), b.status(),
                b.domain(), b.topic(), b.type(), b.layer(), b.startLine(), b.endLine(),
                b.body() == null ? "" : b.body(), score);
    }

    private record Doc(SnapshotExporter.ExportBlock block, Map<String, Integer> tf, int len) {
    }

    private record Loaded(long modified, long size, String analyzerName, Analyzer analyzer,
                          List<Doc> docs, Map<String, Integer> df, double avgLen) {
    }
}