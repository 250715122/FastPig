package com.gt.web;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.kb.govern.SensitiveScanner;
import com.gt.kb.id.BlockAuthor;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.model.BlockSummary;
import com.gt.kb.repo.AiInbox;
import com.gt.kb.repo.SearchLog;
import com.gt.web.WebDtos.AcceptOutcome;
import com.gt.web.WebDtos.AiBlock;
import com.gt.web.WebDtos.AiBlockRef;
import com.gt.web.WebDtos.AiTopics;
import com.gt.web.WebDtos.ProposalView;
import com.gt.web.WebDtos.SaveRequest;
import com.gt.web.WebDtos.SearchResponse;
import com.gt.web.WebDtos.WebException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AI 作用域与人工审核：agent 能读到什么、读不到什么，以及采纳提议怎么落盘。
 *
 * 全部跑在 @TempDir 上，不碰真实 notes / fastpig.db / config.properties。
 * 向量索引未启动，检索只验档位与过滤的拼装，命中内容由 Lucene 侧的单测与评测覆盖。
 */
class WebContextAiTest {

    private static final String BODY = "# 部署\n\n先装包，再核对依赖与端口。\n\n# 账号\n\n值班账号 hunter7。\n";
    private static final String ACTOR = "ai:cursor";

    @TempDir
    Path tempDir;

    private WebEvents events;
    private WebContext ctx;
    private String writeSnapshot;
    private String autoAssignSnapshot;
    private String scanOnSaveSnapshot;
    private String headingMaxSnapshot;

    @BeforeEach
    void setUp() {
        events = new WebEvents();
        ctx = new WebContext(tempDir, events);
        writeSnapshot = AppConfig.getInstance().getString(ConfigKeys.MCP_WRITE_ENABLED.key);
        autoAssignSnapshot = AppConfig.getInstance().getString(ConfigKeys.KB_ID_AUTO_ASSIGN.key);
        scanOnSaveSnapshot = AppConfig.getInstance().getString(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE.key);
        headingMaxSnapshot = AppConfig.getInstance().getString(ConfigKeys.KB_CHUNK_HEADING_MAX_LEVEL.key);
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, null);
        AppConfig.getInstance().set(ConfigKeys.KB_ID_AUTO_ASSIGN, null);
        AppConfig.getInstance().set(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE, null);
        AppConfig.getInstance().set(ConfigKeys.KB_CHUNK_HEADING_MAX_LEVEL, null);

        note("mysql", "ai", "数据库", "MySQL", "知识", BODY);
        note("human", "human", "数据库", "MySQL", "知识", BODY);
        note("personal", "ai", NoteDto.DOMAIN_PERSONAL, "生活", "知识", BODY);
        note("essay", "ai", "数据库", "MySQL", NoteDto.TYPE_ESSAY, BODY);
    }

    @AfterEach
    void tearDown() {
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, writeSnapshot);
        AppConfig.getInstance().set(ConfigKeys.KB_ID_AUTO_ASSIGN, autoAssignSnapshot);
        AppConfig.getInstance().set(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE, scanOnSaveSnapshot);
        AppConfig.getInstance().set(ConfigKeys.KB_CHUNK_HEADING_MAX_LEVEL, headingMaxSnapshot);
        ctx.close();
        events.close();
    }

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

    private String blockId(String noteKey, String title) {
        return ctx.blocks(noteKey).stream()
                .filter(b -> title.equals(b.title()))
                .map(BlockSummary::blockId)
                .findFirst().orElseThrow(() -> new AssertionError(noteKey + " 里没有块 " + title));
    }

    private void enableWrite() {
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, "true");
    }

    private AiInbox.Proposal propose(String noteKey, String title) {
        return ctx.aiPropose(ACTOR, noteKey, "数据库", "MySQL", title, "结论正文 " + title,
                "生产 MySQL 8.0", List.of("会话结论"));
    }

    // ==================== 按 ID 直取的可见性 ====================

    @Test
    @DisplayName("human 笔记的块猜对 ID 也取不到，回的是「不存在」而不是「不给你看」")
    void humanNoteBlocksAreNotFound() {
        String id = blockId("human", "部署");

        WebException e = assertThrows(WebException.class, () -> ctx.aiBlock(id));
        assertEquals(404, e.status, e.getMessage());
        assertTrue(e.getMessage().contains("不存在"), "403 会泄露存在性: " + e.getMessage());
        assertThrows(WebException.class, () -> ctx.aiBlocks("human"));
    }

    @Test
    @DisplayName("标了敏感的块取不到，同篇干净块照常，正文不漏一个字")
    void secretBlockIsNotFoundButSiblingSurvives() {
        String secret = blockId("mysql", "账号");
        String clean = blockId("mysql", "部署");
        ctx.setBlockSensitivity(secret, true);

        WebException e = assertThrows(WebException.class, () -> ctx.aiBlock(secret));
        assertEquals(404, e.status, e.getMessage());

        AiBlock b = ctx.aiBlock(clean);
        assertEquals(clean, b.blockId());
        assertFalse(b.body().contains("hunter7"), b.body());
        assertEquals("draft", b.status());
        assertEquals("", b.author(), "人写的块不该带 author");
    }

    @Test
    @DisplayName("deprecated 与 archived 块取不到，改回 draft 又能取")
    void restrictedStatusBlocksAreNotFound() {
        String id = blockId("mysql", "部署");

        for (String status : new String[] {"deprecated", "archived"}) {
            ctx.setBlockStatus(id, status);
            WebException e = assertThrows(WebException.class, () -> ctx.aiBlock(id), status);
            assertEquals(404, e.status, status + ": " + e.getMessage());
        }

        ctx.setBlockStatus(id, "draft");
        assertEquals(id, ctx.aiBlock(id).blockId());
    }

    @Test
    @DisplayName("个人域与随笔类即使标了 ai 也被降级，块一律取不到")
    void personalAndEssayNotesAreDowngraded() {
        for (String key : new String[] {"personal", "essay"}) {
            // 落盘时就按 effectiveVisibility 归一，个人域/随笔的 ai 标记不会留在文件里
            assertEquals(NoteDto.VISIBILITY_HUMAN, ctx.getNote(key).meta().visibility(), key);
            assertEquals(NoteDto.VISIBILITY_HUMAN, ctx.noteService().loadByKey(key).effectiveVisibility(), key);

            String id = blockId(key, "部署");
            WebException e = assertThrows(WebException.class, () -> ctx.aiBlock(id), key);
            assertEquals(404, e.status, key);
            assertThrows(WebException.class, () -> ctx.aiBlocks(key), key);
        }
    }

    @Test
    @DisplayName("块清单只列 AI 可见的那些，敏感块连标题都不露")
    void blockListHidesInvisibleBlocks() {
        String secret = blockId("mysql", "账号");
        ctx.setBlockSensitivity(secret, true);

        List<AiBlockRef> refs = ctx.aiBlocks("mysql");
        assertEquals(1, refs.size(), refs.toString());
        assertEquals("部署", refs.get(0).title());
        assertTrue(refs.stream().noneMatch(r -> r.blockId().equals(secret)), refs.toString());
    }

    @Test
    @DisplayName("分类词表全给，数量只数 AI 可见的笔记与块")
    void topicsCountOnlyAiVisibleCorpus() {
        ctx.setBlockSensitivity(blockId("mysql", "账号"), true);

        AiTopics topics = ctx.aiTopics();
        assertEquals(1, topics.noteCount(), "只有 mysql 一篇真的开放了");
        assertEquals(1, topics.blockCount(), "敏感块不该被数进去");
        assertFalse(topics.topics().isEmpty(), "词表本身要全给，那是人定的分类口径");
        assertTrue(topics.topics().stream().anyMatch(t -> t.noteCount() == 0),
                "没有沉淀的主题也要列出来，计数 0: " + topics.topics());
    }

    // ==================== 分级敏感度 ====================

    @Test
    @DisplayName("high 块 AI 取不到、清单里不露，人这一侧照常取得到")
    void highBlockIsNotFoundButHumanStillSeesIt() {
        String id = blockId("mysql", "账号");
        String clean = blockId("mysql", "部署");
        ctx.setBlockSensitivityLevel(id, "high");

        WebException e = assertThrows(WebException.class, () -> ctx.aiBlock(id));
        assertEquals(404, e.status, e.getMessage());
        assertEquals(List.of("部署"), ctx.aiBlocks("mysql").stream().map(AiBlockRef::title).toList());

        // high 与 secret 的分界：人打开笔记还能看到这一段
        assertEquals("high", ctx.block(id).sensitivity());
        assertFalse(ctx.block(id).secret());
        assertTrue(ctx.block(id).body().contains("hunter7"), ctx.block(id).body());
        assertEquals(clean, ctx.aiBlock(clean).blockId());
    }

    @Test
    @DisplayName("medium 不排除只打码：标题、面包屑、正文都抹掉主机位，人这一侧是原文")
    void mediumIsMaskedOnEveryAiField() {
        note("topo", "ai", "数据库", "MySQL", "知识", "# 主库 192.168.1.10\n\n监听 192.168.1.10:3306，从库另算。\n");
        String id = blockId("topo", "主库 192.168.1.10");

        AiBlock b = ctx.aiBlock(id);
        assertEquals("主库 192.168.*.*", b.title());
        assertTrue(b.body().contains("192.168.*.*"), b.body());
        assertFalse(b.body().contains("192.168.1.10"), b.body());
        assertTrue(b.path().stream().noneMatch(p -> p.contains("192.168.1.10")), b.path().toString());

        AiBlockRef ref = ctx.aiBlocks("topo").get(0);
        assertEquals("主库 192.168.*.*", ref.title());
        assertTrue(ref.path().stream().noneMatch(p -> p.contains("192.168.1.10")), ref.path().toString());

        assertEquals("主库 192.168.1.10", ctx.block(id).title(), "人这一侧不该被打码");
        assertTrue(ctx.block(id).body().contains("192.168.1.10"), ctx.block(id).body());
    }

    @Test
    @DisplayName("分级只认 none/medium/high，大小写归一；secret 更强，不被分级覆盖或摘掉")
    void levelIsWhitelistedAndNeverWeakensSecret() {
        String id = blockId("mysql", "账号");

        WebException e = assertThrows(WebException.class, () -> ctx.setBlockSensitivityLevel(id, "secret"));
        assertEquals(400, e.status, e.getMessage());
        assertEquals("none", ctx.block(id).sensitivity());

        assertEquals("high", ctx.setBlockSensitivityLevel(id, " HIGH ").sensitivity());
        assertEquals("none", ctx.setBlockSensitivityLevel(id, "none").sensitivity());

        ctx.setBlockSensitivity(id, true);
        ctx.setBlockSensitivityLevel(id, "none");
        assertTrue(ctx.block(id).secret(), "secret 被分级摘掉了");
        assertTrue(ctx.getNote("mysql").bodyMd().contains("sensitivity=secret"), ctx.getNote("mysql").bodyMd());
    }

    @Test
    @DisplayName("只读扫描报出命中与生效级别，一个字都不落盘；样例已打码")
    void scanReportsWithoutWriting() {
        AppConfig.getInstance().set(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE, "false");
        note("creds", "ai", "数据库", "MySQL", "知识", "# 账号\n\npassword=hunter7\n");
        String before = ctx.getNote("creds").bodyMd();

        List<SensitiveScanner.Finding> findings = ctx.scanSensitive("creds");

        assertEquals(1, findings.size(), findings.toString());
        SensitiveScanner.Finding f = findings.get(0);
        assertEquals("high", f.scanned());
        assertEquals("none", f.marked());
        assertEquals("high", f.effective());
        assertTrue(f.changed());
        assertEquals("password=***", f.hits().get(0).sample(), "报告里不该抄进明文口令");
        assertEquals(before, ctx.getNote("creds").bodyMd(), "扫描不该落盘");

        // 人看过清单再决定写不写：写下去走的是同一条保存路径
        ctx.setBlockSensitivityLevel(f.blockId(), "high");
        assertTrue(ctx.getNote("creds").bodyMd().contains("sensitivity=high"), ctx.getNote("creds").bodyMd());
        assertThrows(WebException.class, () -> ctx.aiBlock(f.blockId()));

        WebException missing = assertThrows(WebException.class, () -> ctx.scanSensitive("no-such-note"));
        assertEquals(404, missing.status, missing.getMessage());
    }

    // ==================== 检索档位 ====================

    @Test
    @DisplayName("agent 检索写死 AI 档位，请求里带 tier=human 也被丢掉")
    void aiSearchCannotEscalateToHumanTier() {
        SearchResponse resp = ctx.aiSearch("部署", Map.of("tier", "human"), ACTOR);

        assertEquals("ai", resp.tier());
        assertFalse(resp.available(), "没起索引，这里只验档位拼装");
    }

    @Test
    @DisplayName("agent 想用 visibility=human 放宽白名单一律 400")
    void aiSearchRejectsForeignVisibility() {
        WebException e = assertThrows(WebException.class,
                () -> ctx.aiSearch("部署", Map.of("visibility", "human"), ACTOR));
        assertEquals(400, e.status, e.getMessage());
    }

    // ==================== 写入开关与存在性探针 ====================

    @Test
    @DisplayName("写入开关关着时提议与反馈都 403，收件箱一个字都不留")
    void writeToolsAreClosedByDefault() {
        WebException propose = assertThrows(WebException.class, () -> propose("mysql", "新结论"));
        assertEquals(403, propose.status, propose.getMessage());

        WebException feedback = assertThrows(WebException.class,
                () -> ctx.aiFeedback(ACTOR, blockId("mysql", "部署"), "wrong", "说明"));
        assertEquals(403, feedback.status, feedback.getMessage());

        assertEquals(List.of(), ctx.inbox().list());
        assertEquals(0, ctx.searchLog().feedbackCount());
    }

    @Test
    @DisplayName("往 human 笔记里提议等于绕过人的可见性决定，一律拒收")
    void proposeCannotTargetInvisibleNote() {
        enableWrite();

        WebException e = assertThrows(WebException.class, () -> propose("human", "塞进去"));
        assertEquals(404, e.status, e.getMessage());
        assertEquals(List.of(), ctx.inbox().list());
    }

    @Test
    @DisplayName("不可见的块连反馈都不收，否则反馈接口就成了存在性探针")
    void feedbackCannotProbeInvisibleBlocks() {
        enableWrite();
        String humanBlock = blockId("human", "部署");
        String secret = blockId("mysql", "账号");
        ctx.setBlockSensitivity(secret, true);

        for (String id : new String[] {humanBlock, secret}) {
            WebException e = assertThrows(WebException.class,
                    () -> ctx.aiFeedback(ACTOR, id, "wrong", "说明"), id);
            assertEquals(404, e.status, id + ": " + e.getMessage());
        }
        assertEquals(0, ctx.searchLog().feedbackCount());

        ctx.aiFeedback(ACTOR, blockId("mysql", "部署"), "outdated", "版本升级了");
        assertEquals(1, ctx.searchLog().feedbackCount());
        SearchLog.Feedback f = ctx.searchLog().recentFeedback(10, null).get(0);
        assertEquals(ACTOR, f.actor());
        assertEquals("outdated", f.verdict());
    }

    // ==================== 人工审核 ====================

    @Test
    @DisplayName("采纳落成 draft + author=ai，只多一个版本号，适用与来源写成脚注")
    void acceptWritesDraftBlockWithAiAuthorInOneVersion() {
        enableWrite();
        AiInbox.Proposal p = propose("mysql", "慢查询定位");
        int before = ctx.getNote("mysql").meta().version();

        AcceptOutcome out = ctx.acceptProposal(p.id(), null);

        assertEquals("mysql", out.noteKey());
        assertNotNull(out.blockId(), out.message());
        assertEquals(before + 1, out.version(), "先 save 再改 ID 行会多出一个版本: " + out.message());
        assertEquals(before + 1, ctx.getNote("mysql").meta().version());

        String body = ctx.getNote("mysql").bodyMd();
        assertTrue(body.contains("# 慢查询定位"), body);
        assertTrue(body.contains("> 适用：生产 MySQL 8.0"), body);
        assertTrue(body.contains("> 来源：会话结论"), body);

        AiBlock accepted = ctx.aiBlock(out.blockId());
        assertEquals("draft", accepted.status(), "采纳只是同意放进来，不是同意它已经对了");
        assertEquals(BlockIdCodec.AUTHOR_AI, accepted.author());
        assertEquals(BlockIdCodec.AUTHOR_AI, BlockAuthor.of(body, out.blockId()));
        assertEquals(List.of(), ctx.inbox().list(), "采纳后不该还留在待审里");
    }

    @Test
    @DisplayName("追加的块与笔记主切分级同级，原有块 ID 一个都不换")
    void acceptMatchesNoteHeadingLevelAndKeepsExistingIds() {
        // 主切分级只从边界里算：把上限放到 2，这篇的 H1 只出现一次、H2 出现两次，主切分级就是 H2
        AppConfig.getInstance().set(ConfigKeys.KB_CHUNK_HEADING_MAX_LEVEL, "2");
        note("guide", "ai", "数据库", "MySQL", "知识",
                "# 手册\n\n## 安装\n\n装包并核对依赖。\n\n## 配置\n\n改端口与字符集。\n");
        List<String> before = ctx.blocks("guide").stream().map(BlockSummary::blockId).toList();
        enableWrite();
        AiInbox.Proposal p = propose("guide", "排错");

        AcceptOutcome out = ctx.acceptProposal(p.id(), null);

        String body = ctx.getNote("guide").bodyMd();
        assertTrue(body.contains("## 排错"), "主切分级是 H2，追加成 H1 会把整篇重新切分: " + body);
        List<String> after = ctx.blocks("guide").stream().map(BlockSummary::blockId).toList();
        assertTrue(after.containsAll(before), "原有块 ID 被换掉了: " + before + " → " + after);
        assertEquals(before.size() + 1, after.size(), after.toString());
        assertEquals("排错", ctx.aiBlock(out.blockId()).title());
    }

    @Test
    @DisplayName("整篇单文档的日志笔记里，采纳的内容并进那一块，报的 ID 取得到")
    void acceptToWholeDocLogNoteJoinsTheSingleBlock() {
        note("opslog", "ai", "数据库", "MySQL", NoteDto.TYPE_LOG,
                "2026-11-01\n\n处理了连接数告警。\n\n2026-11-02\n\n重启了从库。\n");
        enableWrite();
        AiInbox.Proposal p = propose("opslog", "连接数上限");

        AcceptOutcome out = ctx.acceptProposal(p.id(), null);

        assertNotNull(out.blockId(), out.message());
        assertEquals(1, ctx.blocks("opslog").size(), "日志整篇只该有一个知识块");
        AiBlock b = ctx.aiBlock(out.blockId());
        assertTrue(b.body().contains("结论正文"), b.body());
        assertTrue(b.body().contains("重启了从库"), "整篇单文档，原有内容仍在同一块里: " + b.body());
    }

    @Test
    @DisplayName("按分类找落点：同主题 curated 最近更新的那篇；没有就要求人指定")
    void suggestTargetPicksNewestCuratedNote() {
        enableWrite();
        AiInbox.Proposal p = ctx.aiPropose(ACTOR, null, "数据库", "MySQL", "按主题落点", "正文", null, List.of());

        ProposalView view = ctx.proposals().get(0);
        assertEquals(p.id(), view.proposal().id());
        assertEquals("mysql", view.suggestedKey(), "human/personal/essay 都不该被选成落点");

        AcceptOutcome out = ctx.acceptProposal(p.id(), null);
        assertEquals("mysql", out.noteKey());

        AiInbox.Proposal orphan = ctx.aiPropose(ACTOR, null, "不存在的域", "不存在的主题", "没有落点", "正文", null, List.of());
        assertNull(ctx.proposals().get(0).suggestedKey());
        WebException e = assertThrows(WebException.class, () -> ctx.acceptProposal(orphan.id(), null));
        assertEquals(409, e.status, e.getMessage());
        assertEquals(1, ctx.inbox().list().size(), "采纳失败要把提议放回去");
    }

    @Test
    @DisplayName("提议自带落点时，面板建议与采纳写入的是同一篇，不被同主题更新的笔记抢走")
    void suggestedTargetHonoursExplicitNoteKey() {
        enableWrite();
        note("mysql-newer", "ai", "数据库", "MySQL", "知识", BODY);
        assertTrue(ctx.getNote("mysql-newer").meta().updatedAt() > ctx.getNote("mysql").meta().updatedAt(),
                "前置：同主题里得有一篇比 mysql 更新的 curated 笔记，否则测不出优先级");
        AiInbox.Proposal p = propose("mysql", "指定落点");

        assertEquals("mysql", ctx.proposals().get(0).suggestedKey(),
                "面板建议要与 resolveTarget 同一优先级，否则人看着建议点采纳会落到别处");
        assertEquals("mysql", ctx.acceptProposal(p.id(), null).noteKey());
    }

    @Test
    @DisplayName("采纳到 human 笔记时明确提醒「AI 检索不到它」，块照样落盘")
    void acceptToHumanNoteWarnsAndStaysInvisible() {
        enableWrite();
        AiInbox.Proposal p = propose(null, "人来决定放哪");

        AcceptOutcome out = ctx.acceptProposal(p.id(), "human");

        assertEquals("human", out.noteKey());
        assertTrue(out.message().contains("AI 检索不到"), out.message());
        assertTrue(ctx.getNote("human").bodyMd().contains("# 人来决定放哪"));
        assertThrows(WebException.class, () -> ctx.aiBlock(out.blockId()));
    }

    @Test
    @DisplayName("落点不存在或已加密时拒收，提议退回队列而不是丢掉")
    void acceptRejectsBadTargetAndRestoresProposal() {
        enableWrite();
        AiInbox.Proposal p = propose("mysql", "会被退回");

        WebException e = assertThrows(WebException.class, () -> ctx.acceptProposal(p.id(), "no-such-note"));
        assertEquals(404, e.status, e.getMessage());
        assertEquals(List.of(p), ctx.inbox().list(), "一次落盘异常不该把 agent 提的内容弄丢");

        assertEquals(p, ctx.inbox().find(p.id()));
        ctx.rejectProposal(p.id());
        assertEquals(List.of(), ctx.inbox().list());
    }

    @Test
    @DisplayName("驳回只清队列，不动笔记；同一条处理两次是 404")
    void rejectOnlyClearsQueue() {
        enableWrite();
        AiInbox.Proposal p = propose("mysql", "不要的提议");
        String bodyBefore = ctx.getNote("mysql").bodyMd();

        assertTrue(ctx.rejectProposal(p.id()).ok());
        assertEquals(bodyBefore, ctx.getNote("mysql").bodyMd());
        assertEquals(List.of(), ctx.inbox().list());

        WebException e = assertThrows(WebException.class, () -> ctx.rejectProposal(p.id()));
        assertEquals(404, e.status, e.getMessage());
    }

    @Test
    @DisplayName("面板首屏报出开关、待审、待处理反馈与 AI 语料规模")
    void overviewReportsStateAndCorpusSize() {
        enableWrite();
        propose("mysql", "待审的一条");
        ctx.aiFeedback(ACTOR, blockId("mysql", "部署"), "wrong", "写错了");

        Map<String, Object> overview = ctx.aiOverview();
        assertEquals(true, overview.get("writeEnabled"));
        assertEquals(1, overview.get("pending"));
        assertEquals(1, overview.get("feedbackWrong"));
        assertEquals(0, overview.get("feedbackOutdated"));
        assertEquals(1, overview.get("aiNoteCount"));
        assertEquals(2, overview.get("aiBlockCount"));
        assertEquals(tempDir.resolve(AiInbox.FILE_NAME).toString(), overview.get("inboxFile"));
    }
}