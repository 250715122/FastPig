package com.gt.kb.govern;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.BlockVector;
import com.gt.kb.repo.BlockCatalog;
import com.gt.kb.shard.ShardedNoteStore;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 知识库健康报告：把散在各处的治理信号汇成一份可读、可跳转的清单。
 *
 * 检查项：待分类笔记、超大块、无标题块占比、长期未验证、近重复、可能冲突、
 * 敏感块、悬空引用、热门但未验证。全部只读派生数据——块目录 + 索引里已存的向量 + 检索点选日志，
 * 不打开也不修改任何 note.md。
 *
 * 结果写到 {@code notes/_kb/health/yyyyMMdd.md}；这个子目录被排除在 _kb 云同步之外，
 * 它是本机派生视图，不是需要多端共享的配置。报告里的块 ID 在桌面端/网页端都能点击跳转。
 */
public final class KbHealthReport {

    private static final Logger logger = LogManager.getLogger(KbHealthReport.class);

    public static final String DIR = "health";
    public static final String CHECK_UNCATEGORIZED = "uncategorized";
    public static final String CHECK_OVERSIZED = "oversized";
    public static final String CHECK_UNTITLED = "untitled";
    public static final String CHECK_STALE = "stale";
    public static final String CHECK_NEAR_DUP = "near_dup";
    public static final String CHECK_CONFLICT = "conflict";
    public static final String CHECK_SYNC_CONFLICT = "sync_conflict";
    public static final String CHECK_SENSITIVE = "sensitive";
    public static final String CHECK_DANGLING = "dangling";
    public static final String CHECK_POPULAR_DRAFT = "popular_draft";

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter FILE_DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final long DAY_MS = 86_400_000L;
    private static final int MAX_LINES_PER_SECTION = 100;
    private static final String ALL_NOTE_KEY = "all";

    /** 一条可跳转的发现。块级条目带 blockId/startLine；笔记级条目只有 noteKey。 */
    public record Finding(String blockId, String noteKey, String title, int startLine,
                          String otherBlockId, String otherNoteKey, String otherTitle, String detail) {
    }

    public record Section(String key, String title, String summary, List<Finding> findings) {
    }

    public record Report(String generatedAt, Path file, String markdown, List<Section> sections,
                         int notes, int blocks) {
    }

    /**
     * 生成并落盘。写文件失败只记日志，仍返回报告内容——报告看不了比写不进更糟。
     * 调用方通常在后台线程执行（近重复是两两比对，几千块需要几秒）。
     *
     * @param notes      笔记元数据（待分类检查用）
     * @param rows       块目录全量行
     * @param vectors    索引里已存的向量；为空时跳过近重复检查
     * @param pickCounts 指定窗口内每个块被点开的次数
     * @param now        生成时刻，测试注入固定值
     */
    public static Report generate(Path notesDir, List<NoteDto> notes, List<BlockCatalog.BlockRow> rows,
                                  List<BlockVector> vectors, Map<String, Integer> pickCounts, long now) {
        Map<String, BlockCatalog.BlockRow> byId = new LinkedHashMap<>();
        for (BlockCatalog.BlockRow row : rows) {
            byId.put(row.blockId(), row);
        }

        DuplicateDetector.Result dup = vectors.isEmpty()
                ? new DuplicateDetector.Result(List.of(), List.of(), 0, false)
                : detect(notesDir, rows, vectors);

        List<Section> sections = new ArrayList<>();
        sections.add(uncategorized(notes));
        sections.add(oversized(rows));
        sections.add(untitled(rows));
        sections.add(stale(rows, now));
        sections.add(nearDuplicate(dup, vectors));
        sections.add(possibleConflict(dup));
        sections.add(syncConflict(notesDir));
        sections.add(sensitive(rows));
        sections.add(dangling(rows, byId.keySet()));
        sections.add(popularDraft(rows, pickCounts, now));

        String generatedAt = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), ZoneId.systemDefault())
                .format(TS);
        String markdown = render(generatedAt, notes, rows, sections);
        Path file = write(notesDir, now, markdown);
        return new Report(generatedAt, file, markdown, List.copyOf(sections), notes.size(), rows.size());
    }

    // ==================== 各项检查 ====================

    private static Section uncategorized(List<NoteDto> notes) {
        List<Finding> out = new ArrayList<>();
        for (NoteDto n : notes) {
            if (n.key == null || n.key.isBlank() || ALL_NOTE_KEY.equals(n.key)) {
                continue;
            }
            String domain = n.domain == null ? "" : n.domain.strip();
            if (domain.isEmpty() || NoteDto.DEFAULT_DOMAIN.equals(domain)) {
                out.add(new Finding("", n.key, titleOf(n), 0, null, null, null, "domain=待分类"));
            }
        }
        String summary = notes.size() + " 篇里有 " + out.size() + " 篇未分类";
        return new Section(CHECK_UNCATEGORIZED, "待分类笔记", summary, cap(out));
    }

    private static Section oversized(List<BlockCatalog.BlockRow> rows) {
        int max = AppConfig.getInstance().getInt(ConfigKeys.KB_CHUNK_MAX_CHARS);
        int threshold = max * 3;
        List<BlockCatalog.BlockRow> hits = new ArrayList<>();
        for (BlockCatalog.BlockRow row : rows) {
            if (row.chars() > threshold) {
                hits.add(row);
            }
        }
        hits.sort(Comparator.comparingInt(BlockCatalog.BlockRow::chars).reversed());
        List<Finding> out = new ArrayList<>();
        for (BlockCatalog.BlockRow row : hits) {
            out.add(finding(row, row.chars() + " 字，超过 " + threshold + "（3×" + max + "）"));
        }
        return new Section(CHECK_OVERSIZED, "超大块", "超过 " + threshold + " 字的块有 " + out.size() + " 个", cap(out));
    }

    private static Section untitled(List<BlockCatalog.BlockRow> rows) {
        List<Finding> out = new ArrayList<>();
        for (BlockCatalog.BlockRow row : rows) {
            if (row.title().isBlank()) {
                out.add(finding(row, "无标题"));
            }
        }
        String ratio = rows.isEmpty() ? "0" : String.format("%.1f%%", out.size() * 100.0 / rows.size());
        String summary = out.size() + "/" + rows.size() + "（" + ratio + "）";
        return new Section(CHECK_UNTITLED, "无标题块", summary, cap(out));
    }

    private static Section stale(List<BlockCatalog.BlockRow> rows, long now) {
        int days = AppConfig.getInstance().getInt(ConfigKeys.KB_STALE_DAYS);
        long limit = now - days * DAY_MS;
        List<BlockCatalog.BlockRow> hits = new ArrayList<>();
        for (BlockCatalog.BlockRow row : rows) {
            if (BlockMeta.STATUS_VERIFIED.equals(row.status()) && row.updatedAt() > 0
                    && row.updatedAt() < limit) {
                hits.add(row);
            }
        }
        hits.sort(Comparator.comparingLong(BlockCatalog.BlockRow::updatedAt));
        List<Finding> out = new ArrayList<>();
        for (BlockCatalog.BlockRow row : hits) {
            out.add(finding(row, "已验证，但 " + (now - row.updatedAt()) / DAY_MS
                    + " 天没更新（阈值 " + days + " 天）"));
        }
        return new Section(CHECK_STALE, "长期未验证", "verified 超过 " + days + " 天未更新：" + out.size() + " 个", cap(out));
    }

    private static Section nearDuplicate(DuplicateDetector.Result result, List<BlockVector> vectors) {
        List<Finding> out = new ArrayList<>();
        for (DuplicateDetector.Pair p : result.nearDuplicates()) {
            out.add(pairFinding(p, String.format("相似度 %.3f", p.similarity())));
        }
        String summary = vectors.isEmpty()
                ? "索引里没有向量，本次跳过"
                : result.compared() + " 对已比对，近重复 " + result.nearDuplicates().size() + " 对";
        if (result.truncated()) {
            summary += "；块数超过 kb.dup.max.blocks，只比对了前一批";
        }
        return new Section(CHECK_NEAR_DUP, "近重复", summary, cap(out));
    }

    private static Section possibleConflict(DuplicateDetector.Result result) {
        List<Finding> out = new ArrayList<>();
        for (DuplicateDetector.Pair p : result.possibleConflicts()) {
            out.add(pairFinding(p, String.format("相似度 %.3f，标题相似度 %.2f",
                    p.similarity(), p.titleSimilarity())));
        }
        return new Section(CHECK_CONFLICT, "可能冲突", "同主题高相似 " + out.size() + " 对", cap(out));
    }

    /** 同步冲突副本：块级合并的败者，留在笔记目录里等待人工确认。 */
    private static Section syncConflict(Path notesDir) {
        List<Finding> out = new ArrayList<>();
        try (DirectoryStream<Path> folders = Files.newDirectoryStream(notesDir)) {
            for (Path folder : folders) {
                if (!Files.isDirectory(folder)) {
                    continue;
                }
                try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*.md")) {
                    for (Path file : files) {
                        String name = file.getFileName().toString();
                        if (ShardedNoteStore.isConflictFile(name)) {
                            out.add(new Finding("", folder.getFileName().toString(), name, 0,
                                    null, null, null, "同步冲突副本，待人工合并"));
                        }
                    }
                }
            }
        } catch (IOException e) {
            logger.warn("[KbHealthReport] 扫描同步冲突副本失败: {}", e.getMessage());
        }
        return new Section(CHECK_SYNC_CONFLICT, "同步冲突副本", "待人工合并 " + out.size() + " 个", cap(out));
    }

    private static DuplicateDetector.Result detect(Path notesDir, List<BlockCatalog.BlockRow> rows,
                                                   List<BlockVector> vectors) {
        DupIgnoreList ignore = new DupIgnoreList(notesDir);
        ignore.ensureTemplate();
        return DuplicateDetector.detect(rows, vectors, ignore.pairs(),
                AppConfig.getInstance().getDouble(ConfigKeys.KB_DUP_THRESHOLD),
                AppConfig.getInstance().getDouble(ConfigKeys.KB_DUP_CONFLICT_THRESHOLD),
                AppConfig.getInstance().getDouble(ConfigKeys.KB_DUP_TITLE_SIMILARITY),
                AppConfig.getInstance().getInt(ConfigKeys.KB_DUP_MAX_BLOCKS));
    }

    private static Finding pairFinding(DuplicateDetector.Pair p, String detail) {
        DuplicateDetector.Item a = p.a();
        DuplicateDetector.Item b = p.b();
        return new Finding(a.blockId(), a.noteKey(), a.title(), a.startLine(),
                b.blockId(), b.noteKey(), b.title(), detail);
    }

    private static Section sensitive(List<BlockCatalog.BlockRow> rows) {
        int high = 0;
        int medium = 0;
        List<Finding> out = new ArrayList<>();
        for (BlockCatalog.BlockRow row : rows) {
            String level = row.sensitiveLevel();
            if (BlockMeta.SENS_HIGH.equals(level)) {
                high++;
            } else if (BlockMeta.SENS_MEDIUM.equals(level)) {
                medium++;
            } else {
                continue;
            }
            out.add(finding(row, "sensitive=" + level));
        }
        out.sort(Comparator.comparingInt(f -> sensRankOf(f.detail())));
        // secret 比分级更强，三路检索根本不进索引，目录里也不记级别；这里只统计分级标记
        String summary = "high " + high + " / medium " + medium
                + "（secret 块不进索引，不在本表统计）";
        return new Section(CHECK_SENSITIVE, "敏感块", summary, cap(out));
    }

    private static int sensRankOf(String detail) {
        return detail.endsWith(BlockMeta.SENS_HIGH) ? 0 : 1;
    }

    private static Section dangling(List<BlockCatalog.BlockRow> rows, Set<String> known) {
        List<Finding> out = new ArrayList<>();
        for (BlockCatalog.BlockRow row : rows) {
            if (!row.supersededBy().isBlank()) {
                String ref = BlockIdCodec.normalizeRef(row.supersededBy());
                if (!known.contains(ref)) {
                    out.add(finding(row, "by=" + ref + " 不在块目录里"));
                }
            }
            for (String source : row.sources()) {
                String ref = BlockIdCodec.normalizeRef(source);
                if (!known.contains(ref)) {
                    out.add(finding(row, "src=" + ref + " 不在块目录里"));
                }
            }
        }
        return new Section(CHECK_DANGLING, "悬空引用", "引用指向不存在的块：" + out.size() + " 处", cap(out));
    }

    private static Section popularDraft(List<BlockCatalog.BlockRow> rows, Map<String, Integer> picks,
                                        long now) {
        int days = AppConfig.getInstance().getInt(ConfigKeys.KB_HEALTH_POPULAR_DAYS);
        int min = AppConfig.getInstance().getInt(ConfigKeys.KB_HEALTH_POPULAR_MIN);
        long since = now - days * DAY_MS;
        List<Finding> out = new ArrayList<>();
        for (BlockCatalog.BlockRow row : rows) {
            Integer count = picks.get(row.blockId());
            if (count == null || count < min) {
                continue;
            }
            if (BlockMeta.STATUS_VERIFIED.equals(row.status())
                    || BlockMeta.STATUS_ARCHIVED.equals(row.status())) {
                continue;
            }
            out.add(finding(row, days + " 天内被点开 " + count + " 次，状态 "
                    + (row.status().isBlank() ? BlockMeta.STATUS_DRAFT : row.status())));
        }
        out.sort(Comparator.comparingInt((Finding f) -> pickCountOf(f, picks)).reversed());
        return new Section(CHECK_POPULAR_DRAFT, "热门但未验证",
                days + " 天内点开 ≥" + min + " 次且未验证：" + out.size() + " 个", cap(out));
    }

    private static int pickCountOf(Finding f, Map<String, Integer> picks) {
        Integer count = picks.get(f.blockId());
        return count == null ? 0 : count;
    }

    // ==================== 渲染与落盘 ====================

    private static Finding finding(BlockCatalog.BlockRow row, String detail) {
        return new Finding(row.blockId(), row.noteKey(), row.title(), row.startLine(),
                null, null, null, detail);
    }

    private static List<Finding> cap(List<Finding> findings) {
        return findings.size() <= MAX_LINES_PER_SECTION
                ? List.copyOf(findings) : List.copyOf(findings.subList(0, MAX_LINES_PER_SECTION));
    }

    private static String titleOf(NoteDto n) {
        if (n.title != null && !n.title.isBlank()) {
            return n.title;
        }
        return n.key;
    }

    private static String render(String generatedAt, List<NoteDto> notes,
                                 List<BlockCatalog.BlockRow> rows, List<Section> sections) {
        StringBuilder sb = new StringBuilder(8192);
        sb.append("# 知识库健康报告\n\n");
        sb.append("- 生成时间：").append(generatedAt).append('\n');
        sb.append("- 范围：").append(notes.size()).append(" 篇笔记 / ").append(rows.size()).append(" 个知识块\n");
        sb.append("- 本报告放在 notes/_kb/health/，不参与云同步，也不进检索；可在桌面端知识库面板点「体检」重生成。\n\n");

        sb.append("## 总览\n\n| 检查项 | 结果 |\n|---|---|\n");
        for (Section s : sections) {
            sb.append("| ").append(s.title()).append(" | ").append(escapeCell(s.summary())).append(" |\n");
        }
        sb.append('\n');

        int n = 1;
        for (Section s : sections) {
            sb.append("## ").append(n++).append(". ").append(s.title())
                    .append("（").append(s.findings().size()).append("）\n\n");
            if (!s.summary().isBlank()) {
                sb.append(s.summary()).append("\n\n");
            }
            if (s.findings().isEmpty()) {
                sb.append("无。\n\n");
                continue;
            }
            for (Finding f : s.findings()) {
                sb.append("- ").append(renderFinding(f)).append('\n');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String renderFinding(Finding f) {
        StringBuilder sb = new StringBuilder();
        if (!f.noteKey().isBlank()) {
            sb.append('`').append(f.noteKey()).append('`');
        }
        if (!f.blockId().isBlank()) {
            sb.append(" · `").append(f.blockId()).append('`');
        }
        if (f.title() != null && !f.title().isBlank()) {
            sb.append(" · 《").append(sanitize(f.title())).append('》');
        }
        if (f.startLine() > 0) {
            sb.append(" · 第 ").append(f.startLine()).append(" 行");
        }
        if (f.otherBlockId() != null && !f.otherBlockId().isBlank()) {
            sb.append(" ⇄ `").append(f.otherNoteKey()).append("` · `").append(f.otherBlockId()).append('`');
            if (f.otherTitle() != null && !f.otherTitle().isBlank()) {
                sb.append(" · 《").append(sanitize(f.otherTitle())).append('》');
            }
        }
        if (!f.detail().isBlank()) {
            sb.append(" — ").append(sanitize(f.detail()));
        }
        return sb.toString();
    }

    private static String sanitize(String text) {
        return text == null ? "" : text.replace('\r', ' ').replace('\n', ' ').strip();
    }

    private static String escapeCell(String text) {
        return sanitize(text).replace("|", "\\|");
    }

    private static Path write(Path notesDir, long now, String markdown) {
        try {
            Path dir = notesDir.resolve(com.gt.kb.Taxonomy.KB_DIR).resolve(DIR);
            Files.createDirectories(dir);
            String name = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), ZoneId.systemDefault())
                    .format(FILE_DAY) + ".md";
            Path file = dir.resolve(name);
            Path tmp = Files.createTempFile(dir, name, ".tmp");
            try {
                Files.writeString(tmp, markdown, StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
            return file;
        } catch (IOException e) {
            logger.warn("[Health] 健康报告落盘失败: {}", e.getMessage());
            return null;
        }
    }
}