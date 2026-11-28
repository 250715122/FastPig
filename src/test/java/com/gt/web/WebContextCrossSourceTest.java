package com.gt.web;

import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import com.gt.kb.SnapshotExporter;
import com.gt.kb.source.MountedSources;
import com.gt.kb.source.SnapshotSource;
import com.gt.web.WebDtos.AiBlock;
import com.gt.web.WebDtos.SearchHit;
import com.gt.web.WebDtos.SearchResponse;
import com.gt.web.WebDtos.WebException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 跨项目联查：AI 档位合并挂载的只读知识源并标来源，人档位保持只看本地；
 * 挂载块能按 ID 取回、不可写、不接反馈。索引没起，本地命中为空，合并规则另用静态方法单测。
 */
class WebContextCrossSourceTest {

    private static final String LINE_POOL = line("ku_aaaa2222", "外部连接池", "外部笔记 > 外部连接池",
            "数据库", "MySQL", "知识", "curated", "draft", "外部项目的连接池按核数配，压测后再定上限。");
    private static final String LINE_SLOW = line("ku_bbbb3333", "外部慢查询", "外部笔记 > 外部慢查询",
            "数据库", "MySQL", "知识", "curated", "draft", "先看执行计划，再看锁等待。");
    private static final String LINE_POOL2 = line("ku_cccc4444", "外部连接池二", "外部笔记 > 连接池二",
            "运维", "Redis", "日志", "raw", "draft", "连接池今天调过一次，仍按核数。");

    @TempDir
    Path tempDir;

    private WebEvents events;
    private WebContext ctx;
    private String sourcesSnapshot;
    private String perSourceSnapshot;
    private String writeSnapshot;

    @BeforeEach
    void setUp() throws Exception {
        Path snap = tempDir.resolve("shared-snap");
        Files.createDirectories(snap);
        Files.writeString(snap.resolve(SnapshotExporter.BLOCKS),
                String.join("\n", LINE_POOL, LINE_SLOW, LINE_POOL2) + "\n", StandardCharsets.UTF_8);

        sourcesSnapshot = AppConfig.getInstance().getString(ConfigKeys.KB_SOURCES.key);
        perSourceSnapshot = AppConfig.getInstance().getString(ConfigKeys.KB_SOURCE_PER_SOURCE_TOPK.key);
        writeSnapshot = AppConfig.getInstance().getString(ConfigKeys.MCP_WRITE_ENABLED.key);
        AppConfig.getInstance().set(ConfigKeys.KB_SOURCES, "shared=" + snap);
        AppConfig.getInstance().set(ConfigKeys.KB_SOURCE_PER_SOURCE_TOPK, null);
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, null);

        events = new WebEvents();
        ctx = new WebContext(tempDir, events);
    }

    @AfterEach
    void tearDown() {
        ctx.close();
        events.close();
        AppConfig.getInstance().set(ConfigKeys.KB_SOURCES, sourcesSnapshot);
        AppConfig.getInstance().set(ConfigKeys.KB_SOURCE_PER_SOURCE_TOPK, perSourceSnapshot);
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, writeSnapshot);
    }

    private static String line(String blockId, String title, String breadcrumb, String domain, String topic,
                               String type, String layer, String status, String body) {
        return "{\"blockId\":\"" + blockId + "\",\"noteKey\":\"extnote\",\"noteDesc\":\"外部笔记\","
                + "\"title\":\"" + title + "\",\"breadcrumb\":\"" + breadcrumb + "\",\"status\":\"" + status + "\","
                + "\"domain\":\"" + domain + "\",\"topic\":\"" + topic + "\",\"type\":\"" + type + "\","
                + "\"layer\":\"" + layer + "\",\"source\":\"notes/extnote/note.md\",\"startLine\":1,"
                + "\"endLine\":9,\"body\":\"" + body + "\"}";
    }

    @Test
    @DisplayName("AI 档位合并挂载源：结果标 source，按源配额截断，available 跟着变真")
    void aiSearchMergesMountedSourceWithLabels() {
        SearchResponse resp = ctx.aiSearch("连接池", Map.of(), "ai:cursor");

        assertTrue(resp.available(), "本地索引没起，但外部源有命中");
        assertEquals(2, resp.hits().size(), "默认每源 2 条: " + resp.hits());
        for (SearchHit h : resp.hits()) {
            assertEquals("shared", h.source());
            assertTrue(h.docId().startsWith("shared:"), h.docId());
            assertEquals(0L, h.updatedAt());
            assertTrue(h.channels().isEmpty());
        }
        assertTrue(resp.hits().get(0).content().contains("连接池"));
    }

    @Test
    @DisplayName("人档位不合并挂载源；AI 档位按参数过滤也只收窄外部源")
    void humanTierStaysLocalAndFiltersApply() {
        SearchResponse human = ctx.search("连接池", "human", Map.of());
        assertFalse(human.available());
        assertTrue(human.hits().isEmpty(), human.hits().toString());

        SearchResponse narrowed = ctx.aiSearch("连接池", Map.of("topic", "Redis"), "ai:cursor");
        assertEquals(1, narrowed.hits().size(), narrowed.hits().toString());
        assertEquals("ku_cccc4444", narrowed.hits().get(0).blockId());

        SearchResponse none = ctx.aiSearch("连接池", Map.of("domain", "编程语言"), "ai:cursor");
        assertTrue(none.hits().isEmpty());
        assertFalse(none.available(), "外部源也被过滤空了，答案就是不可用");
    }

    @Test
    @DisplayName("每源配额可配成 0 来关闭外部合并，配置立即生效")
    void perSourceQuotaCanDisableMerging() {
        AppConfig.getInstance().set(ConfigKeys.KB_SOURCE_PER_SOURCE_TOPK, "0");

        SearchResponse resp = ctx.aiSearch("连接池", Map.of(), "ai:cursor");

        assertTrue(resp.hits().isEmpty());
        assertFalse(resp.available());
    }

    @Test
    @DisplayName("挂载块按 ID 取回正文并标 source，永远不可写；未知 ID 仍 404")
    void mountedBlockResolvesById() {
        AiBlock block = ctx.aiBlock("ku_aaaa2222");

        assertEquals("shared", block.source());
        assertEquals("外部连接池", block.title());
        assertTrue(block.body().contains("压测后再定"));
        assertEquals("外部笔记", block.noteDesc());
        assertFalse(block.writable());
        assertEquals(0L, block.updatedAt());
        assertEquals(List.of("外部笔记", "外部连接池"), block.path());

        WebException e = assertThrows(WebException.class, () -> ctx.aiBlock("ku_zzzz7777"));
        assertEquals(404, e.status);
    }

    @Test
    @DisplayName("挂载块不接反馈，开了写入也一样拒绝")
    void feedbackOnMountedBlockIsRejected() {
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, "true");
        WebException e = assertThrows(WebException.class,
                () -> ctx.aiFeedback("ai:cursor", "ku_aaaa2222", "useful", ""));
        assertEquals(403, e.status);
        assertTrue(e.getMessage().contains("只读知识源"), e.getMessage());
    }

    @Test
    @DisplayName("合并规则：本地在前、外部合计不超过一半、与本地重合的块 ID 跳过")
    void mergeKeepsLocalFirstAndDropsDuplicates() {
        List<SearchHit> local = List.of(local("ku_l1"), local("ku_l2"), local("ku_l3"));
        List<MountedSources.Labeled> mounted = List.of(
                labeled("a", "ku_x1"), labeled("a", "ku_x2"), labeled("b", "ku_x3"), labeled("b", "ku_x4"));

        List<SearchHit> merged = WebContext.mergeMounted(local, mounted, 4);

        assertEquals(4, merged.size(), merged.toString());
        assertEquals("ku_l1", merged.get(0).blockId());
        assertEquals("ku_l2", merged.get(1).blockId());
        assertEquals("a", merged.get(2).source());
        assertEquals("a", merged.get(3).source(), "外部最多占一半，b 的命中被截掉");

        List<SearchHit> withDup = WebContext.mergeMounted(local,
                List.of(labeled("a", "ku_l2"), labeled("a", "ku_x9")), 4);
        assertEquals(List.of("ku_l1", "ku_l2", "ku_l3", "ku_x9"),
                withDup.stream().map(SearchHit::blockId).toList());
        assertEquals("a", withDup.get(3).source());
    }

    private static SearchHit local(String blockId) {
        return new SearchHit(blockId, "notea", "笔记A", blockId, "标题", "", "笔记A > 标题", 1, "正文",
                "draft", null, null, List.of(), 1000L, List.of("BM25"), 1f, MountedSources.LOCAL);
    }

    private static MountedSources.Labeled labeled(String alias, String blockId) {
        SnapshotSource.Hit hit = new SnapshotSource.Hit(blockId, "extnote", "外部笔记", "外部块",
                "外部笔记 > 外部块", "draft", "数据库", "MySQL", "知识", "curated", 1, 9, "正文", 0.8f);
        return new MountedSources.Labeled(alias, hit);
    }
}