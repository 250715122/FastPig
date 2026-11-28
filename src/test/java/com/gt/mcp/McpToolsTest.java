package com.gt.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.kb.SnapshotExporter;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.model.BlockSummary;
import com.gt.kb.repo.SearchLog;
import com.gt.web.WebContext;
import com.gt.web.WebDtos.SaveRequest;
import com.gt.web.WebEvents;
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
 * MCP 六件工具的语义：与 /api/ai/* 同一套可见性判定，actor 一路记到检索日志与反馈。
 *
 * 索引没起，kb_search 只验档位、过滤与日志归因，命中内容由 Lucene 侧单测与评测覆盖。
 */
class McpToolsTest {

    private static final String ACTOR = "ai:cursor";
    private static final String BODY = "# 部署\n\n先装包，再核对依赖与端口。\n\n# 账号\n\n口令是 hunter7。\n";

    @TempDir
    Path tempDir;

    private WebEvents events;
    private WebContext ctx;
    private McpTools tools;
    private String writeSnapshot;

    @BeforeEach
    void setUp() {
        events = new WebEvents();
        ctx = new WebContext(tempDir, events);
        tools = new McpTools(ctx, () -> ACTOR);
        writeSnapshot = AppConfig.getInstance().getString(ConfigKeys.MCP_WRITE_ENABLED.key);
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, null);

        note("mysql", NoteDto.VISIBILITY_AI);
        note("human", NoteDto.VISIBILITY_HUMAN);
    }

    @AfterEach
    void tearDown() {
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, writeSnapshot);
        ctx.close();
        events.close();
    }

    private void note(String key, String visibility) {
        SaveRequest req = new SaveRequest();
        req.key = key;
        req.desc = key + " 笔记";
        req.bodyMd = BODY;
        req.visibility = visibility;
        req.domain = "数据库";
        req.topic = "MySQL";
        req.layer = NoteDto.LAYER_CURATED;
        ctx.createNote(req);
    }

    private String blockId(String noteKey, String title) {
        return ctx.blocks(noteKey).stream()
                .filter(b -> title.equals(b.title()))
                .map(BlockSummary::blockId)
                .findFirst().orElseThrow(() -> new AssertionError(noteKey + " 里没有块 " + title));
    }

    private static JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    @SuppressWarnings("unchecked")
    private static String contentText(Map<String, Object> result) {
        List<Map<String, Object>> content = (List<Map<String, Object>>) result.get("content");
        assertEquals("text", content.get(0).get("type"));
        return String.valueOf(content.get(0).get("text"));
    }

    private JsonObject ok(String name, String argsJson) {
        Map<String, Object> result = tools.call(name, args(argsJson));
        assertFalse(result.containsKey("isError"), name + " 不该失败: " + contentText(result));
        return JsonParser.parseString(contentText(result)).getAsJsonObject();
    }

    private String fails(String name, String argsJson) {
        Map<String, Object> result = tools.call(name, args(argsJson));
        assertEquals(true, result.get("isError"), name + " 本该失败: " + contentText(result));
        return contentText(result);
    }

    // ==================== ID 形态 ====================

    @Test
    @DisplayName("块 ID 三种写法都归到模型形态，非法与空值回 400")
    void normalizeIdAcceptsAllThreeForms() {
        assertEquals("ku_aaaa2222", McpTools.normalizeId("ku_aaaa2222"));
        assertEquals("ku_aaaa2222", McpTools.normalizeId("ku:aaaa2222"));
        assertEquals("ku_aaaa2222", McpTools.normalizeId(" aaaa2222 "));
        assertEquals("ku_aaaa2222#p2", McpTools.normalizeId("ku:aaaa2222#p2"));

        for (String bad : new String[] {null, "", "  ", "ku:00000000", "mysql", "ku_aaaa222"}) {
            assertEquals(400, assertThrows(com.gt.web.WebDtos.WebException.class,
                    () -> McpTools.normalizeId(bad), String.valueOf(bad)).status, String.valueOf(bad));
        }
    }

    @Test
    @DisplayName("cite 一律给文件形态，人才好在编辑器里搜到它")
    void citeOfUsesFileForm() {
        assertEquals("ku:aaaa2222", McpTools.citeOf("ku_aaaa2222"));
        assertEquals("ku:aaaa2222#p2", McpTools.citeOf("ku_aaaa2222#p2"));
        assertEquals("mysql#note", McpTools.citeOf("mysql#note"), "笔记名文档没有块 ID，原样给");
    }

    // ==================== 只读四件 ====================

    @Test
    @DisplayName("按 ID 取块给全文与 cite，文件形态的 ID 也认")
    void getBlockReturnsBodyAndCite() {
        String id = blockId("mysql", "部署");

        JsonObject b = ok("kb_get_block", "{\"id\":\"" + McpTools.citeOf(id) + "\"}");

        assertEquals(id, b.get("blockId").getAsString());
        assertEquals(McpTools.citeOf(id), b.get("cite").getAsString());
        assertEquals("mysql", b.get("noteKey").getAsString());
        assertEquals("部署", b.get("title").getAsString());
        assertEquals("draft", b.get("status").getAsString());
        assertEquals("", b.get("author").getAsString());
        assertTrue(b.get("body").getAsString().contains("先装包"));
        assertFalse(b.toString().contains("hunter7"), "别的块正文不该跟过来");
    }

    @Test
    @DisplayName("二次切分段 ID 归回所属知识块，不给 MCP 与 HTTP 两套答案")
    void subBlockIdResolvesToParent() {
        String id = blockId("mysql", "部署");

        JsonObject b = ok("kb_get_block", "{\"id\":\"" + id + "#p2\"}");

        assertEquals(id, b.get("blockId").getAsString());
        assertEquals(McpTools.citeOf(id), b.get("cite").getAsString());
    }

    @Test
    @DisplayName("human 笔记与敏感块都回「不存在」，与检索同一套判定")
    void invisibleBlocksAreNotFound() {
        String secret = blockId("mysql", "账号");
        ctx.setBlockSensitivity(secret, true);

        for (String id : new String[] {blockId("human", "部署"), secret}) {
            String text = fails("kb_get_block", "{\"id\":\"" + id + "\"}");
            assertTrue(text.contains("不存在"), "403 会泄露存在性: " + text);
        }
        assertTrue(fails("kb_list_blocks", "{\"noteKey\":\"human\"}").contains("不存在"));
    }

    @Test
    @DisplayName("块清单只列可见的，敏感块连标题都不露")
    void listBlocksHidesSecret() {
        String secret = blockId("mysql", "账号");
        ctx.setBlockSensitivity(secret, true);

        JsonObject out = ok("kb_list_blocks", "{\"noteKey\":\"mysql\"}");

        assertEquals(1, out.get("total").getAsInt(), out.toString());
        JsonObject first = out.getAsJsonArray("blocks").get(0).getAsJsonObject();
        assertEquals("部署", first.get("title").getAsString());
        assertEquals(McpTools.citeOf(blockId("mysql", "部署")), first.get("cite").getAsString());
        assertFalse(out.toString().contains(secret), out.toString());
    }

    @Test
    @DisplayName("分类词表全给，计数只数 AI 可见的笔记与块")
    void listTopicsCountsOnlyAiCorpus() {
        ctx.setBlockSensitivity(blockId("mysql", "账号"), true);

        JsonObject out = ok("kb_list_topics", "{}");

        assertEquals(1, out.get("noteCount").getAsInt());
        assertEquals(1, out.get("blockCount").getAsInt());
        assertTrue(out.getAsJsonArray("topics").size() > 1, "词表本身要全给");
    }

    @Test
    @DisplayName("检索写死 AI 档位，actor 记进检索日志；索引没起就如实说不可用")
    void searchLogsAiTierAndAgentActor() {
        JsonObject out = ok("kb_search", "{\"query\":\"部署\",\"tier\":\"human\"}");

        assertFalse(out.get("available").getAsBoolean(), "没起索引，这里只验档位与归因");
        assertEquals(0, out.get("total").getAsInt());
        assertEquals("部署", out.get("query").getAsString());

        SearchLog.Row row = ctx.searchLog().recent(1).get(0);
        assertEquals("ai", row.tier(), "请求里带 tier=human 也不许换档");
        assertEquals(ACTOR, row.actor());
        assertEquals("部署", row.query());
    }

    @Test
    @DisplayName("想用 visibility=human 放宽白名单、或漏了 query，都是 isError 而不是放行")
    void searchRejectsForeignVisibilityAndEmptyQuery() {
        assertTrue(fails("kb_search", "{\"query\":\"部署\",\"visibility\":\"human\"}").contains("visibility=ai"));
        assertTrue(fails("kb_search", "{}").contains("查询不能为空"));
    }

    // ==================== 写入两件 ====================

    @Test
    @DisplayName("写入开关关着时提议与反馈都拒，收件箱与反馈表一个字都不留")
    void writeToolsAreClosedByDefault() {
        assertTrue(fails("kb_propose_block", "{\"title\":\"新结论\",\"body\":\"正文\"}")
                .contains("mcp.write.enabled=false"));
        assertTrue(fails("kb_feedback", "{\"blockId\":\"" + blockId("mysql", "部署")
                + "\",\"verdict\":\"wrong\"}").contains("mcp.write.enabled=false"));

        assertEquals(List.of(), ctx.inbox().list());
        assertEquals(0, ctx.searchLog().feedbackCount());
    }

    @Test
    @DisplayName("提议只进收件箱：笔记不动，actor 与来源都留着等人审")
    void proposeOnlyQueuesForHumanReview() {
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, "true");
        String before = ctx.getNote("mysql").bodyMd();

        JsonObject out = ok("kb_propose_block", "{\"title\":\"慢查询定位\",\"body\":\"先看慢日志。\","
                + "\"noteKey\":\"mysql\",\"domain\":\"数据库\",\"topic\":\"MySQL\","
                + "\"scope\":\"生产 MySQL 8.0\",\"sources\":[\"会话结论\",\" 官方文档 \"]}");

        assertEquals("pending", out.get("state").getAsString());
        assertFalse(out.get("proposalId").getAsString().isBlank());
        assertEquals(before, ctx.getNote("mysql").bodyMd(), "提议不该直接写进笔记");

        var p = ctx.inbox().find(out.get("proposalId").getAsString());
        assertEquals(ACTOR, p.actor());
        assertEquals("mysql", p.noteKey());
        assertEquals(List.of("会话结论", "官方文档"), p.sources(), "来源要去空白后原样留着");
        assertEquals(1, ctx.aiOverview().get("pending"));
    }

    @Test
    @DisplayName("往 human 笔记里提议一律拒收，那是绕过人的可见性决定")
    void proposeCannotTargetInvisibleNote() {
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, "true");

        assertTrue(fails("kb_propose_block",
                "{\"title\":\"塞进去\",\"body\":\"正文\",\"noteKey\":\"human\"}").contains("不存在"));
        assertEquals(List.of(), ctx.inbox().list());
    }

    @Test
    @DisplayName("反馈只认三种结论，不可见的块连反馈都不收")
    void feedbackValidatesVerdictAndVisibility() {
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, "true");
        String visible = blockId("mysql", "部署");
        String secret = blockId("mysql", "账号");
        ctx.setBlockSensitivity(secret, true);

        assertTrue(fails("kb_feedback", "{\"blockId\":\"" + visible + "\",\"verdict\":\"delete\"}")
                .contains("useful/wrong/outdated"));
        assertTrue(fails("kb_feedback", "{\"blockId\":\"" + secret + "\",\"verdict\":\"wrong\"}")
                .contains("不存在"));
        assertEquals(0, ctx.searchLog().feedbackCount());

        JsonObject out = ok("kb_feedback", "{\"blockId\":\"" + McpTools.citeOf(visible)
                + "\",\"verdict\":\"OUTDATED\",\"comment\":\"8.4 起改了默认值\"}");
        assertTrue(out.get("ok").getAsBoolean());
        assertEquals(visible, out.get("blockId").getAsString(), "回给 agent 的是模型形态");

        SearchLog.Feedback f = ctx.searchLog().recentFeedback(1, null).get(0);
        assertEquals("outdated", f.verdict(), "结论大小写不敏感");
        assertEquals(ACTOR, f.actor());
        assertEquals("mysql", f.noteKey());
        assertEquals(1, ctx.aiOverview().get("feedbackOutdated"));
    }

    @Test
    @DisplayName("采纳之后 agent 立刻能取到那块，状态是 draft、作者是 ai")
    void acceptedProposalBecomesVisibleAsDraft() {
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, "true");
        JsonObject out = ok("kb_propose_block",
                "{\"title\":\"慢查询定位\",\"body\":\"先看慢日志。\",\"noteKey\":\"mysql\"}");

        var accepted = ctx.acceptProposal(out.get("proposalId").getAsString(), null);

        JsonObject b = ok("kb_get_block", "{\"id\":\"" + accepted.blockId() + "\"}");
        assertEquals("draft", b.get("status").getAsString(), "采纳不等于认可它已经对了");
        assertEquals(BlockIdCodec.AUTHOR_AI, b.get("author").getAsString());
        assertTrue(b.get("body").getAsString().contains("先看慢日志"));
        assertEquals(List.of(), ctx.inbox().list());
    }

    // ==================== 跨项目挂载源 ====================

    @Test
    @DisplayName("挂载源的命中标 source、能按 cite 取回，写入工具一律拒绝")
    void mountedSourceIsLabelledAndReadOnly() throws Exception {
        Path snap = tempDir.resolve("shared-snap");
        Files.createDirectories(snap);
        Files.writeString(snap.resolve(SnapshotExporter.BLOCKS),
                "{\"blockId\":\"ku_aaaa6666\",\"noteKey\":\"extnote\",\"noteDesc\":\"外部笔记\","
                        + "\"title\":\"外部连接池\",\"breadcrumb\":\"外部笔记 > 外部连接池\",\"status\":\"draft\","
                        + "\"domain\":\"数据库\",\"topic\":\"MySQL\",\"type\":\"知识\",\"layer\":\"curated\","
                        + "\"source\":\"notes/extnote/note.md\",\"startLine\":1,\"endLine\":9,"
                        + "\"body\":\"外部项目的连接池按核数配，压测后再定上限。\"}\n",
                StandardCharsets.UTF_8);
        String sourcesSnapshot = AppConfig.getInstance().getString(ConfigKeys.KB_SOURCES.key);
        AppConfig.getInstance().set(ConfigKeys.KB_SOURCES, "shared=" + snap);
        try {
            JsonObject found = ok("kb_search", "{\"query\":\"连接池\"}");
            assertTrue(found.get("available").getAsBoolean(), "本地索引没起，但外部源有命中");
            assertEquals(1, found.get("total").getAsInt(), found.toString());
            JsonObject hit = found.getAsJsonArray("hits").get(0).getAsJsonObject();
            assertEquals("shared", hit.get("source").getAsString());
            assertEquals("ku:aaaa6666", hit.get("cite").getAsString());
            assertTrue(hit.get("content").getAsString().contains("压测后再定"), hit.toString());

            JsonObject block = ok("kb_get_block", "{\"id\":\"ku:aaaa6666\"}");
            assertEquals("shared", block.get("source").getAsString());
            assertFalse(block.get("writable").getAsBoolean(), "外部项目的块只能由那边的人改");
            assertTrue(block.get("body").getAsString().contains("外部项目"), block.toString());

            AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, "true");
            assertTrue(fails("kb_feedback", "{\"blockId\":\"ku:aaaa6666\",\"verdict\":\"wrong\"}")
                    .contains("只读知识源"));
        } finally {
            AppConfig.getInstance().set(ConfigKeys.KB_SOURCES, sourcesSnapshot);
        }
    }
}