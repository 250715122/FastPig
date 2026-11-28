package com.gt.kb.source;

import com.google.gson.Gson;
import com.gt.kb.SnapshotExporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 挂载快照源的读取与检索：只读解析 blocks.jsonl、轻量 BM25、过滤、重载与容错。
 * 全部在 @TempDir 上造快照，不碰真实导出目录。
 */
class SnapshotSourceTest {

    private static final Gson GSON = new Gson();

    @TempDir
    Path tempDir;

    private static String line(String blockId, String title, String breadcrumb, String domain,
                               String topic, String type, String layer, String status, String body) {
        return GSON.toJson(new SnapshotExporter.ExportBlock(blockId, "notea", "笔记A", title, breadcrumb,
                status, domain, topic, type, layer, "notes/notea/note.md", 1, 9, body));
    }

    private Path writeSnapshot(String... lines) throws Exception {
        Path dir = tempDir.resolve("snap");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(SnapshotExporter.BLOCKS), String.join("\n", lines) + "\n",
                StandardCharsets.UTF_8);
        return dir;
    }

    @Test
    @DisplayName("中英文都能命中，标题命中排在只在正文出现的块前面")
    void findsTermsAndPrefersTitleMatches() throws Exception {
        Path dir = writeSnapshot(
                line("ku_aaaa2222", "慢查询排查", "笔记A > 慢查询排查", "数据库", "MySQL", "知识", "curated",
                        "draft", "先看执行计划，再看锁等待，最后才动参数。"),
                line("ku_aaaa3333", "连接池上限", "笔记A > 连接池上限", "数据库", "MySQL", "知识", "curated",
                        "draft", "HikariCP 按核数配，压测之后再定。"),
                line("ku_aaaa4444", "杂项", "笔记A > 杂项", "数据库", "MySQL", "随笔", "raw",
                        "draft", "连接池这个词只在正文里出现一次。"));

        SnapshotSource src = new SnapshotSource("shared", dir);

        List<SnapshotSource.Hit> zh = src.search("连接池", Map.of(), 10);
        assertEquals("ku_aaaa3333", zh.get(0).blockId(), "标题命中应排第一");
        assertEquals(2, zh.size(), zh.toString());

        List<SnapshotSource.Hit> en = src.search("HikariCP", Map.of(), 10);
        assertEquals(1, en.size(), en.toString());
        assertEquals("ku_aaaa3333", en.get(0).blockId());
    }

    @Test
    @DisplayName("domain/topic/type/layer 过滤照常收窄，逗号分隔多值取并集")
    void filtersNarrowResults() throws Exception {
        Path dir = writeSnapshot(
                line("ku_bbbb2222", "连接池", "笔记A > 连接池", "数据库", "MySQL", "知识", "curated",
                        "draft", "连接池按核数配。"),
                line("ku_bbbb3333", "连接池", "笔记A > 连接池", "运维", "Redis", "知识", "curated",
                        "draft", "连接池上限也看内存。"),
                line("ku_bbbb4444", "连接池", "笔记A > 连接池", "运维", "Redis", "日志", "raw",
                        "draft", "连接池今天调过一次。"));

        SnapshotSource src = new SnapshotSource("shared", dir);

        assertEquals(1, src.search("连接池", Map.of("domain", "数据库"), 10).size());
        assertEquals(2, src.search("连接池", Map.of("topic", "Redis"), 10).size());
        assertEquals(1, src.search("连接池", Map.of("topic", "Redis", "type", "日志"), 10).size());
        assertEquals(1, src.search("连接池", Map.of("topic", "Redis", "layer", "curated"), 10).size());
        assertEquals(3, src.search("连接池", Map.of("domain", "数据库,运维"), 10).size());
        assertEquals(0, src.search("连接池", Map.of("domain", "编程语言"), 10).size());
    }

    @Test
    @DisplayName("受限状态（deprecated/archived）加载时就排除，按 ID 也取不到")
    void restrictedStatusesAreSkipped() throws Exception {
        Path dir = writeSnapshot(
                line("ku_cccc2222", "连接池", "笔记A > 连接池", "数据库", "MySQL", "知识", "curated",
                        "deprecated", "连接池这套已经废弃。"),
                line("ku_cccc3333", "连接池", "笔记A > 连接池", "数据库", "MySQL", "知识", "curated",
                        "draft", "连接池按核数配。"));

        SnapshotSource src = new SnapshotSource("shared", dir);

        List<SnapshotSource.Hit> hits = src.search("连接池", Map.of(), 10);
        assertEquals(1, hits.size());
        assertEquals("ku_cccc3333", hits.get(0).blockId());
        assertNull(src.find("ku_cccc2222"));
        assertNotNull(src.find("ku_cccc3333"));
        assertEquals(1, src.blockCount());
    }

    @Test
    @DisplayName("坏行与空行跳过，好行照常可用")
    void malformedLinesAreSkipped() throws Exception {
        Path dir = writeSnapshot(
                "not json",
                line("ku_dddd2222", "连接池", "笔记A > 连接池", "数据库", "MySQL", "知识", "curated",
                        "draft", "连接池按核数配。"));

        SnapshotSource src = new SnapshotSource("shared", dir);

        assertEquals(1, src.blockCount());
        assertEquals(1, src.search("连接池", Map.of(), 10).size());
    }

    @Test
    @DisplayName("文件变了自动重载；文件不存在只是空着，不抛异常")
    void reloadsWhenFileChangesAndToleratesMissingFiles() throws Exception {
        Path dir = writeSnapshot(
                line("ku_eeee2222", "慢查询", "笔记A > 慢查询", "数据库", "MySQL", "知识", "curated",
                        "draft", "先看执行计划。"));
        SnapshotSource src = new SnapshotSource("shared", dir);
        assertTrue(src.search("连接池", Map.of(), 10).isEmpty());

        Files.writeString(dir.resolve(SnapshotExporter.BLOCKS), String.join("\n",
                line("ku_eeee2222", "慢查询", "笔记A > 慢查询", "数据库", "MySQL", "知识", "curated",
                        "draft", "先看执行计划。"),
                line("ku_eeee3333", "连接池", "笔记A > 连接池", "数据库", "MySQL", "知识", "curated",
                        "draft", "连接池按核数配。")) + "\n", StandardCharsets.UTF_8);

        List<SnapshotSource.Hit> hits = src.search("连接池", Map.of(), 10);
        assertEquals(1, hits.size(), "文件变大后应重载");
        assertEquals("ku_eeee3333", hits.get(0).blockId());

        SnapshotSource missing = new SnapshotSource("gone", tempDir.resolve("no-such-dir"));
        assertTrue(missing.search("连接池", Map.of(), 10).isEmpty());
        assertNull(missing.find("ku_eeee3333"));
    }

    @Test
    @DisplayName("直接指向 blocks.jsonl 也能挂载；limit 生效")
    void acceptsFileAndHonoursLimit() throws Exception {
        Path dir = writeSnapshot(
                line("ku_ffff2222", "连接池一", "笔记A > 一", "数据库", "MySQL", "知识", "curated",
                        "draft", "连接池按核数配。"),
                line("ku_ffff3333", "连接池二", "笔记A > 二", "数据库", "MySQL", "知识", "curated",
                        "draft", "连接池压测后再定。"));

        SnapshotSource src = new SnapshotSource("shared", dir.resolve(SnapshotExporter.BLOCKS));

        assertEquals(1, src.search("连接池", Map.of(), 1).size());
        assertEquals(2, src.search("连接池", Map.of(), 10).size());
    }
}