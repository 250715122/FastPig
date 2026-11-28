package com.gt.web;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.kb.govern.AiWriteGrants;
import com.gt.kb.id.BlockAuthor;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.model.BlockSummary;
import com.gt.kb.repo.AiInbox;
import com.gt.web.WebDtos.AcceptOutcome;
import com.gt.web.WebDtos.AiBlock;
import com.gt.web.WebDtos.AiBlockRef;
import com.gt.web.WebDtos.AiGrantView;
import com.gt.web.WebDtos.AiWriteOutcome;
import com.gt.web.WebDtos.AiWritePolicy;
import com.gt.web.WebDtos.SaveRequest;
import com.gt.web.WebDtos.WebException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 归属决定写权限：人写的知识 AI 默认只读，AI 自己沉淀的块它能自己维护。
 *
 * 三道门分开验：可见性（404，不泄露存在性）、总开关（403）、逐篇/逐块授权（403）。
 * 全部跑在 @TempDir 上，不碰真实 notes / fastpig.db / config.properties。
 */
class WebContextAiWriteTest {

    /** 部署与账号是人写的（ID 行不带 author），调优是 AI 沉淀的（author=ai）。 */
    private static final String BODY = "# 部署\n<!-- ku:aaaaaaaa -->\n\n先装包，再核对依赖与端口，最后跑一次连通性验证。\n\n"
            + "# 调优\n<!-- ku:bbbbbbbb author=ai -->\n\n连接池上限按核数配，别照抄默认值，压测之后再定下来。\n\n"
            + "# 账号\n<!-- ku:cccccccc -->\n\n值班账号 hunter7，不要写进公开仓库，也不要贴进聊天窗口。\n";

    private static final String HUMAN_ID = "ku_aaaaaaaa";
    private static final String AI_ID = "ku_bbbbbbbb";
    private static final String SECRET_ID = "ku_cccccccc";
    private static final String NEW_BODY = "连接池上限改成按核数配，压测之后再定，别照抄默认值。";
    private static final String ACTOR = "ai:cursor";
    /** 落盘会收掉尾随空行；另外三篇夹具复用同一份正文，块 ID 全局唯一所以会被重新分配。 */
    private static final String SAVED = BODY.stripTrailing();

    private static final List<ConfigKeys> KEYS = List.of(
            ConfigKeys.MCP_WRITE_ENABLED, ConfigKeys.KB_ID_AUTO_ASSIGN, ConfigKeys.KB_CHUNK_HEADING_MAX_LEVEL,
            ConfigKeys.KB_AI_WRITE_AI_OWN, ConfigKeys.KB_AI_WRITE_HUMAN, ConfigKeys.KB_AI_APPEND_DIRECT,
            ConfigKeys.KB_AI_GRANTS_ENABLED, ConfigKeys.KB_AI_GRANT_TTL_DAYS, ConfigKeys.KB_AI_WRITE_MAX_CHARS);

    @TempDir
    Path tempDir;

    private WebEvents events;
    private WebContext ctx;
    private final Map<ConfigKeys, String> snapshot = new LinkedHashMap<>();

    @BeforeEach
    void setUp() {
        for (ConfigKeys k : KEYS) {
            snapshot.put(k, AppConfig.getInstance().getString(k.key));
            AppConfig.getInstance().set(k, null);
        }
        events = new WebEvents();
        ctx = new WebContext(tempDir, events);
        note("mysql", NoteDto.VISIBILITY_AI, "数据库", "MySQL", "知识", BODY);
        note("human", NoteDto.VISIBILITY_HUMAN, "数据库", "MySQL", "知识", BODY);
        note("personal", NoteDto.VISIBILITY_AI, NoteDto.DOMAIN_PERSONAL, "生活", "知识", BODY);
        note("essay", NoteDto.VISIBILITY_AI, "数据库", "MySQL", NoteDto.TYPE_ESSAY, BODY);
    }

    @AfterEach
    void tearDown() {
        ctx.close();
        events.close();
        snapshot.forEach((k, v) -> AppConfig.getInstance().set(k, v));
    }

    // ==================== 夹具与断言助手 ====================

    private void note(String key, String visibility, String domain, String topic, String type, String body) {
        SaveRequest req = new SaveRequest();
        req.key = key;
        req.desc = key + " 笔记";
        req.bodyMd = body;
        req.visibility = visibility;
        req.domain = domain;
        req.topic = topic;
        req.noteType = type;
        req.layer = NoteDto.LAYER_CURATED;
        ctx.createNote(req);
    }

    private void enableWrite() {
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, "true");
    }

    private void set(ConfigKeys key, String value) {
        AppConfig.getInstance().set(key, value);
    }

    private String body(String key) {
        return ctx.noteService().loadByKey(key).bodyMd;
    }

    private int version(String key) {
        return ctx.noteService().loadByKey(key).version;
    }

    private AiGrantView grantNote(String key) {
        return ctx.grantAiWrite(AiWriteGrants.KIND_NOTE, key, "联调期临时开放", null);
    }

    private WebException expect(int status, Executable call) {
        WebException e = assertThrows(WebException.class, call);
        assertEquals(status, e.status, e.getMessage());
        return e;
    }

    private void writeGrantsFile(String text) throws Exception {
        Path dir = tempDir.resolve("notes").resolve("_kb");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(AiWriteGrants.FILE_NAME), text, StandardCharsets.UTF_8);
    }

    private AiWriteOutcome append(String noteKey) {
        return ctx.aiAppendBlock(ACTOR, noteKey, "数据库", "MySQL", "新结论", NEW_BODY,
                "生产 MySQL 8.0", List.of("会话结论"));
    }

    // ==================== 默认只读 ====================

    @Test
    @DisplayName("人写的块默认改不动：403 指回提议通道，正文一个字都没变")
    void humanBlockIsReadOnlyByDefault() {
        enableWrite();
        String before = body("mysql");

        WebException e = expect(403, () -> ctx.aiUpdateBlock(ACTOR, HUMAN_ID, null, NEW_BODY));

        assertTrue(e.getMessage().contains("只读"), e.getMessage());
        assertTrue(e.getMessage().contains("kb_propose_block"), "要告诉 agent 还有哪条路: " + e.getMessage());
        assertEquals(before, body("mysql"));
        assertFalse(ctx.aiBlock(HUMAN_ID).writable());
    }

    @Test
    @DisplayName("AI 自己沉淀的块自己能改：正文换掉，author/status/ID 行与兄弟块都保住")
    void aiOwnBlockIsWritableAndKeepsIdentity() {
        enableWrite();
        ctx.setBlockStatus(AI_ID, "verified");
        String sibling = ctx.aiBlock(HUMAN_ID).body();
        int v = version("mysql");

        AiWriteOutcome out = ctx.aiUpdateBlock(ACTOR, AI_ID, null, NEW_BODY);

        assertEquals("written", out.state());
        assertEquals("mysql", out.noteKey());
        assertEquals(AI_ID, out.blockId());
        assertEquals(v + 1, out.version());
        AiBlock b = ctx.aiBlock(AI_ID);
        assertEquals(NEW_BODY, b.body());
        assertEquals("调优", b.title());
        assertEquals(BlockIdCodec.AUTHOR_AI, b.author());
        assertEquals("verified", b.status(), "重写正文不该把治理状态抹掉");
        assertTrue(b.writable());
        assertEquals(BlockIdCodec.AUTHOR_AI, BlockAuthor.of(body("mysql"), AI_ID));
        assertEquals(sibling, ctx.aiBlock(HUMAN_ID).body(), "只动这一块");
        assertTrue(body("mysql").contains("值班账号 hunter7"), "别的块正文没被卷进来");
    }

    @Test
    @DisplayName("总开关关着，连自己的块也改不动，追加与提议一并挡掉")
    void masterSwitchOffDeniesEveryWrite() {
        assertFalse(ctx.aiBlock(AI_ID).writable());
        expect(403, () -> ctx.aiUpdateBlock(ACTOR, AI_ID, null, NEW_BODY));
        expect(403, () -> append("mysql"));
        expect(403, () -> ctx.aiPropose(ACTOR, "mysql", "数据库", "MySQL", "新结论", NEW_BODY, null, List.of()));
        assertEquals(SAVED, body("mysql"));
    }

    @Test
    @DisplayName("kb.ai.write.ai.own=false 时 AI 连自己创建的块也只读")
    void aiOwnSwitchOffDeniesOwnBlock() {
        enableWrite();
        set(ConfigKeys.KB_AI_WRITE_AI_OWN, "false");

        WebException e = expect(403, () -> ctx.aiUpdateBlock(ACTOR, AI_ID, null, NEW_BODY));

        assertTrue(e.getMessage().contains("kb.ai.write.ai.own"), e.getMessage());
        assertFalse(ctx.aiBlock(AI_ID).writable());
    }

    @Test
    @DisplayName("writable 逐块给：同一篇里人写的 false、AI 写的 true")
    void writableFlagsArePerBlock() {
        enableWrite();
        Map<String, Boolean> flags = new LinkedHashMap<>();
        for (AiBlockRef b : ctx.aiBlocks("mysql")) {
            flags.put(b.blockId(), b.writable());
        }

        assertEquals(Map.of(HUMAN_ID, false, AI_ID, true, SECRET_ID, false), flags);
    }

    // ==================== 逐篇 / 逐块授权 ====================

    @Test
    @DisplayName("授权整篇后，这篇里人写的块也能改，授权文件落在 notes/_kb 下随笔记同步")
    void noteGrantOpensHumanBlocksInThatNote() throws Exception {
        enableWrite();
        grantNote("mysql");

        AiWriteOutcome out = ctx.aiUpdateBlock(ACTOR, HUMAN_ID, null, NEW_BODY);

        assertEquals("written", out.state());
        assertEquals(NEW_BODY, ctx.aiBlock(HUMAN_ID).body());
        assertTrue(ctx.aiBlock(SECRET_ID).writable(), "整篇授权覆盖篇内每一块");
        assertTrue(Files.exists(tempDir.resolve("notes").resolve("_kb").resolve(AiWriteGrants.FILE_NAME)));
    }

    @Test
    @DisplayName("只授权一块，隔壁那块照样改不动")
    void blockGrantIsScopedToThatBlock() {
        enableWrite();
        ctx.grantAiWrite(AiWriteGrants.KIND_BLOCK, HUMAN_ID, "只开放部署这一块", null);

        assertEquals("written", ctx.aiUpdateBlock(ACTOR, HUMAN_ID, null, NEW_BODY).state());

        expect(403, () -> ctx.aiUpdateBlock(ACTOR, SECRET_ID, null, NEW_BODY));
        assertFalse(ctx.aiBlock(SECRET_ID).writable());
    }

    @Test
    @DisplayName("授给二次切分段的权限落在所属知识块上：#pN 没有自己的 ID 行，授给它永远匹配不上")
    void blockGrantOnIndexSubBlockLandsOnParent() {
        enableWrite();

        AiGrantView g = ctx.grantAiWrite(AiWriteGrants.KIND_BLOCK, HUMAN_ID + "#p1", "从块详情点的", null);

        assertEquals(HUMAN_ID, g.target());
        assertEquals("written", ctx.aiUpdateBlock(ACTOR, HUMAN_ID, null, NEW_BODY).state());
        assertTrue(ctx.revokeAiWrite(AiWriteGrants.KIND_BLOCK, HUMAN_ID + "#p2").ok());
        assertFalse(ctx.aiBlock(HUMAN_ID).writable());
    }

    @Test
    @DisplayName("撤销立即生效，不用重启也不用等缓存过期")
    void revokeTakesEffectImmediately() {
        enableWrite();
        grantNote("mysql");
        assertTrue(ctx.aiBlock(HUMAN_ID).writable());

        assertTrue(ctx.revokeAiWrite(AiWriteGrants.KIND_NOTE, "mysql").ok());

        assertFalse(ctx.aiBlock(HUMAN_ID).writable());
        expect(403, () -> ctx.aiUpdateBlock(ACTOR, HUMAN_ID, null, NEW_BODY));
    }

    @Test
    @DisplayName("kb.ai.write.human=true 是总开关，不需要任何逐条授权")
    void humanAllSwitchBypassesGrants() {
        enableWrite();
        set(ConfigKeys.KB_AI_WRITE_HUMAN, "true");

        assertEquals("written", ctx.aiUpdateBlock(ACTOR, HUMAN_ID, null, NEW_BODY).state());
        assertTrue(ctx.aiGrants().isEmpty());
    }

    @Test
    @DisplayName("kb.ai.grants.enabled=false 时授权文件整份不算数")
    void grantsDisabledIgnoresTheFile() {
        enableWrite();
        grantNote("mysql");
        set(ConfigKeys.KB_AI_GRANTS_ENABLED, "false");

        assertFalse(ctx.aiBlock(HUMAN_ID).writable());
        expect(403, () -> ctx.aiUpdateBlock(ACTOR, HUMAN_ID, null, NEW_BODY));
        assertFalse(ctx.aiWritePolicy().grantsEnabled());
    }

    @Test
    @DisplayName("过期授权按没授权处理，面板标 expired，agent 的策略清单里直接不出现")
    void expiredGrantIsDenied() throws Exception {
        enableWrite();
        writeGrantsFile("""
                version: 1
                notes:
                  - key: mysql
                    by: human
                    at: 2026-01-01 00:00:00
                    until: 2026-01-02 00:00:00
                blocks:
                  []
                """);

        assertFalse(ctx.aiBlock(HUMAN_ID).writable());
        expect(403, () -> ctx.aiUpdateBlock(ACTOR, HUMAN_ID, null, NEW_BODY));
        assertTrue(ctx.aiGrants().get(0).expired());
        assertTrue(ctx.aiWritePolicy().grants().isEmpty());
    }

    @Test
    @DisplayName("授权文件写坏了按无授权处理：退回只读，而不是放开")
    void corruptedGrantsFileFailsClosed() throws Exception {
        enableWrite();
        writeGrantsFile("version: 1\nnotes:\n  - key: mysql\n    bogus: 1\n");

        assertTrue(ctx.aiGrants().isEmpty());
        expect(403, () -> ctx.aiUpdateBlock(ACTOR, HUMAN_ID, null, NEW_BODY));
        assertEquals("written", ctx.aiUpdateBlock(ACTOR, AI_ID, null, NEW_BODY).state(),
                "坏的是授权文件，不该连 AI 自己的块一起锁死");
    }

    @Test
    @DisplayName("有效天数缺省取配置，负数拒收")
    void grantTtlComesFromConfig() {
        enableWrite();
        set(ConfigKeys.KB_AI_GRANT_TTL_DAYS, "7");
        long before = System.currentTimeMillis();

        AiGrantView g = grantNote("mysql");

        assertTrue(g.until() >= before + 7 * 86_400_000L - 5_000, "until=" + g.until());
        assertTrue(g.until() <= System.currentTimeMillis() + 7 * 86_400_000L + 5_000);
        assertEquals(7, ctx.aiWritePolicy().grantTtlDays());
        expect(400, () -> ctx.grantAiWrite(AiWriteGrants.KIND_NOTE, "mysql", "手滑", -1));
    }

    @Test
    @DisplayName("授权与撤销的目标必须存在，免得清单里攒下指向空气的条目")
    void grantAndRevokeUnknownTargetAre404() {
        expect(404, () -> ctx.grantAiWrite(AiWriteGrants.KIND_NOTE, "nope", null, null));
        expect(404, () -> ctx.grantAiWrite(AiWriteGrants.KIND_BLOCK, "ku_zzzzzzzz", null, null));
        expect(404, () -> ctx.revokeAiWrite(AiWriteGrants.KIND_NOTE, "mysql"));
        expect(400, () -> ctx.grantAiWrite(AiWriteGrants.KIND_NOTE, "  ", null, null));
    }

    // ==================== 可见性这道门在写权限之前 ====================

    @Test
    @DisplayName("human 笔记授权了也改不动：回 404「不存在」，不泄露它存在")
    void grantOnInvisibleNoteStillHidesIt() {
        enableWrite();
        grantNote("human");
        String before = body("human");
        String id = ctx.blocks("human").stream()
                .filter(b -> "部署".equals(b.title()))
                .map(BlockSummary::blockId).findFirst().orElseThrow();

        expect(404, () -> ctx.aiUpdateBlock(ACTOR, id, null, NEW_BODY));
        expect(404, () -> ctx.aiBlock(id));
        assertEquals(before, body("human"));
    }

    @Test
    @DisplayName("标了敏感的块授权了也取不到，策略清单里也不列它")
    void secretBlockIsNotFoundEvenWhenGranted() {
        enableWrite();
        ctx.setBlockSensitivity(SECRET_ID, true);
        ctx.grantAiWrite(AiWriteGrants.KIND_BLOCK, SECRET_ID, "以为授权了就能改", null);

        expect(404, () -> ctx.aiUpdateBlock(ACTOR, SECRET_ID, null, NEW_BODY));
        expect(404, () -> ctx.aiBlock(SECRET_ID));
        assertTrue(ctx.aiWritePolicy().grants().isEmpty(), "授权清单不能反过来当存在性探针");
        assertEquals(1, ctx.aiGrants().size(), "人看全量");
    }

    @Test
    @DisplayName("个人域与随笔即使标了 ai 也进不来，追加同样 404")
    void personalAndEssayNotesAreNotWritable() {
        enableWrite();
        set(ConfigKeys.KB_AI_APPEND_DIRECT, "true");
        String id = ctx.blocks("personal").stream()
                .filter(b -> "部署".equals(b.title()))
                .map(BlockSummary::blockId).findFirst().orElseThrow();

        expect(404, () -> ctx.aiUpdateBlock(ACTOR, id, null, NEW_BODY));
        expect(404, () -> append("essay"));
    }

    @Test
    @DisplayName("agent 看得到授权清单里只有自己够得着的目标，人看全量")
    void policyHidesInvisibleGrantsButPanelShowsThem() {
        enableWrite();
        grantNote("mysql");
        grantNote("human");
        grantNote("personal");

        AiWritePolicy policy = ctx.aiWritePolicy();

        assertEquals(List.of("mysql"), policy.grants().stream().map(AiGrantView::target).toList());
        assertEquals(3, ctx.aiGrants().size());
        assertTrue(policy.writeEnabled());
        assertTrue(policy.aiOwnWritable());
        assertFalse(policy.humanAllWritable());
    }

    // ==================== 改写正文的边界 ====================

    @Test
    @DisplayName("索引子块与没补 ID 的临时块都拒收，回 400 而不是 500")
    void subBlockAndTempIdsAreRejected() {
        enableWrite();
        grantNote("mysql");
        expect(400, () -> ctx.aiUpdateBlock(ACTOR, AI_ID + "#p1", null, NEW_BODY));

        set(ConfigKeys.KB_ID_AUTO_ASSIGN, "false");
        note("tmpnote", NoteDto.VISIBILITY_AI, "数据库", "MySQL", "知识",
                "# 部署\n\n先装包，再核对依赖与端口，最后跑一次连通性验证。\n");
        String tempId = ctx.blocks("tmpnote").get(0).blockId();
        assertFalse(tempId.startsWith(BlockIdCodec.MODEL_PREFIX), "前提：这块拿的是临时 ID " + tempId);

        expect(400, () -> ctx.aiUpdateBlock(ACTOR, tempId, null, NEW_BODY));
    }

    @Test
    @DisplayName("空正文与超长正文都拒收，上限可配")
    void emptyAndOversizedBodiesAreRejected() {
        enableWrite();
        grantNote("mysql");
        expect(400, () -> ctx.aiUpdateBlock(ACTOR, HUMAN_ID, null, "   "));

        set(ConfigKeys.KB_AI_WRITE_MAX_CHARS, "200");
        WebException e = expect(400, () -> ctx.aiUpdateBlock(ACTOR, HUMAN_ID, null, "字".repeat(201)));
        assertTrue(e.getMessage().contains("200"), e.getMessage());
        assertEquals(200, ctx.aiWritePolicy().maxChars());
        assertEquals(SAVED, body("mysql"));
    }

    @Test
    @DisplayName("一并改标题时保留原标题级别，ID 行原样不动")
    void retitleKeepsHeadingLevelAndIdLine() {
        enableWrite();
        grantNote("mysql");

        ctx.aiUpdateBlock(ACTOR, HUMAN_ID, "## 部署步骤", NEW_BODY);

        String text = body("mysql");
        assertTrue(text.contains("# 部署步骤\n"), "级别该跟着原来的一级标题: " + text);
        assertFalse(text.contains("## 部署步骤"));
        // 保存路径会给内容变化的块补 upd=，ID 与作者等身份属性必须保留
        String idLine = text.lines().filter(l -> l.contains("ku:aaaaaaaa")).findFirst().orElse("");
        assertTrue(idLine.startsWith("<!-- ku:aaaaaaaa"), "ID 行不能被改写抹掉: " + text);
        assertEquals("部署步骤", ctx.aiBlock(HUMAN_ID).title());
        assertEquals(NEW_BODY, ctx.aiBlock(HUMAN_ID).body());
    }

    @Test
    @DisplayName("整篇一个块里躺着两条 ID 行时拒绝整段改写：改了会抹掉别的块身份")
    void mergedSpanRefusesRewrite() {
        enableWrite();
        note("merged", NoteDto.VISIBILITY_AI, "数据库", "MySQL", NoteDto.TYPE_LOG,
                "# 主块\n<!-- ku:dddddddd -->\n\n这里是一段足够长的正文，超过三十个字，所以主块自己不会被合并掉。\n\n"
                        + "<!-- ku:eeeeeeee -->\n\n短。\n");
        grantNote("merged");
        List<BlockSummary> blocks = ctx.blocks("merged");
        assertEquals(1, blocks.size(), "前提：日志整篇一块，跨度里含着两条 ID 行 " + blocks);
        assertEquals("ku_dddddddd", blocks.get(0).blockId());

        WebException e = expect(409, () -> ctx.aiUpdateBlock(ACTOR, "ku_dddddddd", null, NEW_BODY));

        assertTrue(e.getMessage().contains("2 条 ID 行"), e.getMessage());
        assertTrue(body("merged").contains("<!-- ku:eeeeeeee -->"), "被拒的改写不能留下半截结果");
    }

    // ==================== 直接追加 ====================

    @Test
    @DisplayName("默认不许直接追加：403 说清没写进去，并指回提议通道，不悄悄改成提议")
    void appendIsDeniedWithoutGrant() {
        enableWrite();

        WebException e = expect(403, () -> append("mysql"));

        assertTrue(e.getMessage().contains("kb_propose_block"), e.getMessage());
        assertEquals(SAVED, body("mysql"));
        assertTrue(ctx.inbox().list().isEmpty(), "拒绝就是拒绝，不该偷偷塞进收件箱");
    }

    @Test
    @DisplayName("授权整篇后可以直接追加：新块 author=ai，AI 随后能自己维护它")
    void appendWithNoteGrantWritesAiDraftBlock() {
        enableWrite();
        grantNote("mysql");
        int v = version("mysql");

        AiWriteOutcome out = append("mysql");

        assertEquals("written", out.state());
        assertEquals("mysql", out.noteKey());
        assertEquals(v + 1, out.version());
        assertNotNull(out.blockId());
        AiBlock b = ctx.aiBlock(out.blockId());
        assertEquals("新结论", b.title());
        assertEquals(BlockIdCodec.AUTHOR_AI, b.author());
        assertTrue(b.writable(), "AI 追加的块归 AI，接着就能自己改");
        assertTrue(b.body().contains(NEW_BODY));
        assertTrue(b.body().contains("适用：生产 MySQL 8.0"));
        assertTrue(b.body().contains("来源：会话结论"));
        assertEquals(4, ctx.aiBlocks("mysql").size());
        assertEquals("written", ctx.aiUpdateBlock(ACTOR, out.blockId(), null, "再改一版").state());
    }

    @Test
    @DisplayName("追加时 scope 与块 ID 来源写成 ID 行属性；自由文本来源只留在脚注")
    void appendWritesStructuredScopeAndBlockSources() {
        enableWrite();
        grantNote("mysql");

        AiWriteOutcome out = ctx.aiAppendBlock(ACTOR, "mysql", "数据库", "MySQL", "新结论", NEW_BODY,
                "生产 MySQL 8.0", List.of("ku:aaaaaaaa", "会话结论"));

        String text = body("mysql");
        assertTrue(text.contains("author=ai"), text);
        assertTrue(text.contains("scope=\"生产 MySQL 8.0\""), text);
        assertTrue(text.contains("src=ku_aaaaaaaa"), text);
        assertFalse(text.contains("src=ku_aaaaaaaa,会话结论"), "自由文本不能混进 src=：" + text);
        assertTrue(text.contains("来源：ku:aaaaaaaa、会话结论"), "叙述性来源仍要给人看: " + text);
        assertEquals(List.of(HUMAN_ID), ctx.block(out.blockId()).sources());
        assertEquals("生产 MySQL 8.0", ctx.block(out.blockId()).scope());
    }

    @Test
    @DisplayName("kb.ai.append.direct=true 是总开关；不给 noteKey 时按 domain/topic 找落点")
    void appendDirectSwitchBypassesGrantAndResolvesTarget() {
        enableWrite();
        set(ConfigKeys.KB_AI_APPEND_DIRECT, "true");

        AiWriteOutcome out = ctx.aiAppendBlock(ACTOR, null, "数据库", "MySQL", "新结论", NEW_BODY, null, null);

        assertEquals("mysql", out.noteKey());
        assertEquals("written", out.state());
        assertTrue(ctx.aiGrants().isEmpty());
    }

    @Test
    @DisplayName("没有合适落点时回 409 让人指定，不硬塞进「待分类」")
    void appendWithoutAnyTargetIs409() {
        enableWrite();
        set(ConfigKeys.KB_AI_APPEND_DIRECT, "true");

        expect(409, () -> ctx.aiAppendBlock(ACTOR, null, "不存在域", "不存在主题", "新结论", NEW_BODY, null, null));
    }

    @Test
    @DisplayName("采纳提议落下来的块归 AI，不用另外授权就能继续改")
    void acceptedProposalBlockIsAiWritable() {
        enableWrite();
        AiInbox.Proposal p = ctx.aiPropose(ACTOR, "mysql", "数据库", "MySQL", "采纳来的结论", NEW_BODY,
                "生产 MySQL 8.0", List.of("会话结论"));

        AcceptOutcome accepted = ctx.acceptProposal(p.id(), null);

        assertNotNull(accepted.blockId());
        AiBlock b = ctx.aiBlock(accepted.blockId());
        assertEquals(BlockIdCodec.AUTHOR_AI, b.author());
        assertTrue(b.writable());
        assertEquals("written", ctx.aiUpdateBlock(ACTOR, accepted.blockId(), null, "采纳后再改一版").state());
        assertFalse(ctx.aiBlock(HUMAN_ID).writable(), "采纳一块不等于整篇都开放了");
    }

    @Test
    @DisplayName("策略自述与面板首屏给的是同一份判断，agent 不必靠试错摸边界")
    void overviewCarriesTheSamePolicy() {
        enableWrite();
        grantNote("mysql");

        AiWritePolicy policy = (AiWritePolicy) ctx.aiOverview().get("writePolicy");

        assertEquals(ctx.aiWritePolicy(), policy);
        assertTrue(policy.grantsEnabled());
        assertEquals(List.of("mysql"), policy.grants().stream().map(AiGrantView::target).toList());
    }

    @Test
    @DisplayName("授权清单带得上目标的人话描述，撤销后清单空下来")
    void grantViewsCarryDescriptions() {
        List<AiGrantView> grants = new ArrayList<>();
        grants.add(grantNote("mysql"));
        grants.add(ctx.grantAiWrite(AiWriteGrants.KIND_BLOCK, HUMAN_ID, "只开放部署", null));

        assertEquals("mysql 笔记", grants.get(0).desc());
        assertEquals("部署", grants.get(1).desc());
        assertEquals("human", grants.get(0).by());
        assertEquals(0, grants.get(0).until(), "缺省永久");
        assertEquals(2, ctx.aiGrants().size());

        ctx.revokeAiWrite(AiWriteGrants.KIND_BLOCK, HUMAN_ID);
        ctx.revokeAiWrite(AiWriteGrants.KIND_NOTE, "mysql");

        assertTrue(ctx.aiGrants().isEmpty());
    }
}