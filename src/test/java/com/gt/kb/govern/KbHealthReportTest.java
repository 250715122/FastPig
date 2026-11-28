package com.gt.kb.govern;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.BlockVector;
import com.gt.kb.repo.BlockCatalog;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KbHealthReportTest {

    private static final long DAY = 86_400_000L;
    private static final long NOW = 1_700_000_000_000L;

    @TempDir
    Path notesDir;

    private static NoteDto note(String key, String title, String domain) {
        NoteDto n = new NoteDto();
        n.key = key;
        n.title = title;
        n.domain = domain;
        return n;
    }

    private static BlockCatalog.BlockRow row(String id, String noteKey, String title, String status,
                                             String supersededBy, List<String> sources,
                                             long updatedAt, String sensitivity, int chars) {
        return new BlockCatalog.BlockRow(id, noteKey, title, "", status, "", supersededBy,
                sources, updatedAt, sensitivity, 1, 2, chars);
    }

    private static BlockVector vec(String id, String noteKey, float... values) {
        return new BlockVector(id, id, noteKey, values);
    }

    private static KbHealthReport.Section section(KbHealthReport.Report report, String key) {
        return report.sections().stream()
                .filter(s -> s.key().equals(key))
                .findFirst().orElseThrow();
    }

    private KbHealthReport.Report generate(List<NoteDto> notes,
                                                  List<BlockCatalog.BlockRow> rows,
                                                  List<BlockVector> vectors,
                                                  Map<String, Integer> picks) {
        return KbHealthReport.generate(notesDir, notes, rows, vectors, picks, NOW);
    }

    @Test
    @DisplayName("十项检查齐全，报告落到 _kb/health/yyyyMMdd.md")
    void writesNineSectionsToDailyFile() {
        KbHealthReport.Report report = generate(
                List.of(note("mysql", "MySQL", "数据库")),
                List.of(row("ku_aaaa2222", "mysql", "索引", "", "", List.of(), NOW, "", 10)),
                List.of(), Map.of());

        assertEquals(10, report.sections().size());
        assertEquals(List.of(KbHealthReport.CHECK_UNCATEGORIZED, KbHealthReport.CHECK_OVERSIZED,
                        KbHealthReport.CHECK_UNTITLED, KbHealthReport.CHECK_STALE,
                        KbHealthReport.CHECK_NEAR_DUP, KbHealthReport.CHECK_CONFLICT,
                        KbHealthReport.CHECK_SYNC_CONFLICT,
                        KbHealthReport.CHECK_SENSITIVE, KbHealthReport.CHECK_DANGLING,
                        KbHealthReport.CHECK_POPULAR_DRAFT),
                report.sections().stream().map(KbHealthReport.Section::key).toList());
        assertEquals(1, report.notes());
        assertEquals(1, report.blocks());

        assertNotNull(report.file());
        assertTrue(Files.isRegularFile(report.file()), String.valueOf(report.file()));
        assertTrue(report.file().getFileName().toString().matches("\\d{8}\\.md"));
        assertTrue(report.file().startsWith(notesDir.resolve("_kb").resolve("health")));
        assertTrue(report.markdown().contains("# 知识库健康报告"));
        assertTrue(report.markdown().contains("| 检查项 | 结果 |"));
        assertEquals(report.markdown(), readString(report.file()));
    }

    @Test
    @DisplayName("待分类检查排除 all 派生笔记")
    void uncategorizedExcludesAllNote() {
        KbHealthReport.Report report = generate(List.of(
                note("mysql", "MySQL", "数据库"),
                note("all", "全部", NoteDto.DEFAULT_DOMAIN),
                note("orphan", "孤儿", NoteDto.DEFAULT_DOMAIN)),
                List.of(), List.of(), Map.of());

        KbHealthReport.Section s = section(report, KbHealthReport.CHECK_UNCATEGORIZED);
        assertEquals(1, s.findings().size());
        assertEquals("orphan", s.findings().get(0).noteKey());
        assertEquals(0, s.findings().get(0).startLine());
    }

    @Test
    @DisplayName("超大块用目录里的 chars 列，阈值是切分上限的三倍")
    void oversizedUsesCharsColumn() {
        int max = AppConfig.getInstance().getInt(ConfigKeys.KB_CHUNK_MAX_CHARS);
        KbHealthReport.Report report = generate(List.of(note("mysql", "MySQL", "数据库")),
                List.of(row("ku_aaaa2222", "mysql", "刚超", "", "", List.of(), NOW, "", max * 3 + 1),
                        row("ku_bbbb3333", "mysql", "正好", "", "", List.of(), NOW, "", max * 3)),
                List.of(), Map.of());

        KbHealthReport.Section s = section(report, KbHealthReport.CHECK_OVERSIZED);
        assertEquals(1, s.findings().size());
        assertEquals("ku_aaaa2222", s.findings().get(0).blockId());
        assertTrue(s.findings().get(0).detail().contains(String.valueOf(max * 3)));
        assertTrue(s.summary().contains("1"));
    }

    @Test
    @DisplayName("长期未验证只看 verified，且按最久未更新排序")
    void staleOnlyCountsVerifiedBeyondThreshold() {
        int days = AppConfig.getInstance().getInt(ConfigKeys.KB_STALE_DAYS);
        long old = NOW - (days + 5) * DAY;
        KbHealthReport.Report report = generate(List.of(note("mysql", "MySQL", "数据库")),
                List.of(row("ku_aaaa2222", "mysql", "很旧", BlockMeta.STATUS_VERIFIED, "", List.of(),
                                old, "", 10),
                        row("ku_bbbb3333", "mysql", "也旧", BlockMeta.STATUS_VERIFIED, "", List.of(),
                                NOW - (days + 1) * DAY, "", 10),
                        row("ku_cccc4444", "mysql", "新验证", BlockMeta.STATUS_VERIFIED, "", List.of(),
                                NOW - DAY, "", 10),
                        row("ku_dddd5555", "mysql", "草稿旧", "", "", List.of(), old, "", 10)),
                List.of(), Map.of());

        KbHealthReport.Section s = section(report, KbHealthReport.CHECK_STALE);
        assertEquals(2, s.findings().size());
        assertEquals("ku_aaaa2222", s.findings().get(0).blockId());
        assertEquals("ku_bbbb3333", s.findings().get(1).blockId());
    }

    @Test
    @DisplayName("悬空引用分别检查 by= 与 src=")
    void danglingReferencesAreReported() {
        KbHealthReport.Report report = generate(List.of(note("mysql", "MySQL", "数据库")),
                List.of(row("ku_aaaa2222", "mysql", "块", "", "ku_missing1",
                                List.of("ku_bbbb3333", "ku_missing2"), NOW, "", 10),
                        row("ku_bbbb3333", "mysql", "被引用", "", "", List.of(), NOW, "", 10)),
                List.of(), Map.of());

        KbHealthReport.Section s = section(report, KbHealthReport.CHECK_DANGLING);
        assertEquals(2, s.findings().size());
        assertTrue(s.findings().stream().anyMatch(f -> f.detail().contains("by=ku_missing1")));
        assertTrue(s.findings().stream().anyMatch(f -> f.detail().contains("src=ku_missing2")));
    }

    @Test
    @DisplayName("敏感块只统计 high/medium，摘要里说明 secret 不在目录里")
    void sensitiveCountsHighAndMedium() {
        KbHealthReport.Report report = generate(List.of(note("mysql", "MySQL", "数据库")),
                List.of(row("ku_aaaa2222", "mysql", "高", "", "", List.of(), NOW, BlockMeta.SENS_HIGH, 10),
                        row("ku_bbbb3333", "mysql", "中", "", "", List.of(), NOW, BlockMeta.SENS_MEDIUM, 10),
                        row("ku_cccc4444", "mysql", "普通", "", "", List.of(), NOW, "", 10)),
                List.of(), Map.of());

        KbHealthReport.Section s = section(report, KbHealthReport.CHECK_SENSITIVE);
        assertEquals(2, s.findings().size());
        assertEquals("ku_aaaa2222", s.findings().get(0).blockId(), "high 排在前面");
        assertTrue(s.summary().contains("high 1 / medium 1"));
        assertTrue(s.summary().contains("secret"));
    }

    @Test
    @DisplayName("热门但未验证：窗口内点开次数达到门槛，verified/archived 不报")
    void popularDraftUsesPickCounts() {
        int min = AppConfig.getInstance().getInt(ConfigKeys.KB_HEALTH_POPULAR_MIN);
        KbHealthReport.Report report = generate(List.of(note("mysql", "MySQL", "数据库")),
                List.of(row("ku_aaaa2222", "mysql", "草稿", "", "", List.of(), NOW, "", 10),
                        row("ku_bbbb3333", "mysql", "已验证", BlockMeta.STATUS_VERIFIED, "", List.of(),
                                NOW, "", 10),
                        row("ku_cccc4444", "mysql", "归档", BlockMeta.STATUS_ARCHIVED, "", List.of(),
                                NOW, "", 10)),
                List.of(), Map.of("ku_aaaa2222", min + 2, "ku_bbbb3333", min + 2, "ku_cccc4444", min + 2));

        KbHealthReport.Section s = section(report, KbHealthReport.CHECK_POPULAR_DRAFT);
        assertEquals(1, s.findings().size());
        assertEquals("ku_aaaa2222", s.findings().get(0).blockId());
    }

    @Test
    @DisplayName("近重复基于索引向量，跨笔记成对；结果带对照块供跳转")
    void nearDuplicateUsesProvidedVectors() {
        KbHealthReport.Report report = generate(List.of(
                        note("mysql", "MySQL", "数据库"), note("redis", "Redis", "数据库")),
                List.of(row("ku_aaaa2222", "mysql", "索引", "", "", List.of(), NOW, "", 10),
                        row("ku_bbbb3333", "redis", "索引", "", "", List.of(), NOW, "", 10)),
                List.of(vec("ku_aaaa2222", "mysql", 1, 0),
                        vec("ku_bbbb3333", "redis", 1, 0)), Map.of());

        KbHealthReport.Section near = section(report, KbHealthReport.CHECK_NEAR_DUP);
        assertEquals(1, near.findings().size());
        KbHealthReport.Finding f = near.findings().get(0);
        assertEquals("ku_aaaa2222", f.blockId());
        assertEquals("ku_bbbb3333", f.otherBlockId());
        assertEquals("redis", f.otherNoteKey());
        assertTrue(near.summary().contains("近重复 1 对"));
    }

    @Test
    @DisplayName("没有向量时跳过近重复并在摘要里说明")
    void emptyVectorsSkipDuplicateCheck() {
        KbHealthReport.Report report = generate(List.of(note("mysql", "MySQL", "数据库")),
                List.of(row("ku_aaaa2222", "mysql", "索引", "", "", List.of(), NOW, "", 10)),
                List.of(), Map.of());

        KbHealthReport.Section near = section(report, KbHealthReport.CHECK_NEAR_DUP);
        assertTrue(near.findings().isEmpty());
        assertTrue(near.summary().contains("跳过"));
    }

    @Test
    @DisplayName("dup_ignore.yaml 里的块对不再上报")
    void ignoreListSuppressesPairs() throws Exception {
        Path kb = notesDir.resolve("_kb");
        Files.createDirectories(kb);
        Files.writeString(kb.resolve(DupIgnoreList.FILE_NAME),
                "version: 1\nignore:\n- ku_aaaa2222, ku_bbbb3333\n", StandardCharsets.UTF_8);

        KbHealthReport.Report report = generate(List.of(note("mysql", "MySQL", "数据库"),
                        note("redis", "Redis", "数据库")),
                List.of(row("ku_aaaa2222", "mysql", "索引", "", "", List.of(), NOW, "", 10),
                        row("ku_bbbb3333", "redis", "索引2", "", "", List.of(), NOW, "", 10)),
                List.of(vec("ku_aaaa2222", "mysql", 1, 0),
                        vec("ku_bbbb3333", "redis", 1, 0)), Map.of());

        assertTrue(section(report, KbHealthReport.CHECK_NEAR_DUP).findings().isEmpty());
    }

    @Test
    @DisplayName("无标题块按占比统计，空目录不除零")
    void untitledRatioIsSafeOnEmptyCatalog() {
        KbHealthReport.Report empty = generate(List.of(), List.of(), List.of(), Map.of());
        assertEquals("0/0（0）", section(empty, KbHealthReport.CHECK_UNTITLED).summary());

        KbHealthReport.Report report = generate(List.of(note("mysql", "MySQL", "数据库")),
                List.of(row("ku_aaaa2222", "mysql", "", "", "", List.of(), NOW, "", 10),
                        row("ku_bbbb3333", "mysql", "有标题", "", "", List.of(), NOW, "", 10)),
                List.of(), Map.of());
        KbHealthReport.Section s = section(report, KbHealthReport.CHECK_UNTITLED);
        assertEquals(1, s.findings().size());
        assertTrue(s.summary().contains("1/2"));
    }

    @Test
    @DisplayName("写文件失败只降级，报告内容仍然返回")
    void ioFailureStillReturnsReport() throws Exception {
        Files.createDirectories(notesDir);
        Path blocker = notesDir.resolve("_kb");
        Files.writeString(blocker, "我是文件，不是目录", StandardCharsets.UTF_8);

        KbHealthReport.Report report = generate(List.of(note("mysql", "MySQL", "数据库")),
                List.of(row("ku_aaaa2222", "mysql", "索引", "", "", List.of(), NOW, "", 10)),
                List.of(), Map.of());

        assertNull(report.file());
        assertFalse(report.markdown().isBlank());
        assertEquals(10, report.sections().size());
    }

    @Test
    @DisplayName("MaxLines 截断：单节最多 100 条，摘要仍报总数")
    void findingsAreCappedPerSection() {
        List<BlockCatalog.BlockRow> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 120; i++) {
            rows.add(row(String.format("ku_%08d", i).replace('0', 'a').replace('1', 'b')
                            .replace('8', 'c').replace('9', 'd'),
                    "mysql", "", "", "", List.of(), NOW, "high", 10));
        }
        KbHealthReport.Report report = generate(List.of(note("mysql", "MySQL", "数据库")),
                rows, List.of(), Map.of());

        KbHealthReport.Section s = section(report, KbHealthReport.CHECK_SENSITIVE);
        assertEquals(100, s.findings().size());
        assertTrue(s.summary().contains("high 120"));
    }

    private static String readString(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}