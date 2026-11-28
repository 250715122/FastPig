package com.gt.web;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.web.WebDtos.BlockAttrsRequest;
import com.gt.web.WebDtos.BlockDetail;
import com.gt.web.WebDtos.BlockHistoryEntry;
import com.gt.web.WebDtos.BlockRollbackOutcome;
import com.gt.web.WebDtos.SaveRequest;
import com.gt.web.WebDtos.WebException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 块属性落盘与块历史回滚的网页端口径。全部跑在 @TempDir，不碰真实 notes / fastpig.db。
 */
class WebContextBlockGovernanceTest {

    private static final String BODY = "# 连接池\n<!-- ku:aaaaaaaa -->\n\n上限按核数配，压测之后再定，不要照抄默认值。\n\n"
            + "# 慢查询\n<!-- ku:bbbbbbbb -->\n\n先看执行计划，再看锁等待，最后才动参数。\n";
    private static final String POOL = "ku_aaaaaaaa";
    private static final String SLOW = "ku_bbbbbbbb";

    private static final List<ConfigKeys> KEYS = List.of(
            ConfigKeys.KB_ID_AUTO_ASSIGN, ConfigKeys.KB_CHUNK_HEADING_MAX_LEVEL,
            ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE, ConfigKeys.KB_BLOCK_AUTO_UPD,
            ConfigKeys.KB_BLOCK_HISTORY_MAX);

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
        // upd 关掉：回滚后的正文才与快照逐字一致
        AppConfig.getInstance().set(ConfigKeys.KB_BLOCK_AUTO_UPD, "false");
        events = new WebEvents();
        ctx = new WebContext(tempDir, events);
        SaveRequest req = new SaveRequest();
        req.key = "mysql";
        req.desc = "mysql 笔记";
        req.bodyMd = BODY;
        req.visibility = NoteDto.VISIBILITY_AI;
        req.domain = "数据库";
        req.topic = "MySQL";
        req.noteType = "知识";
        req.layer = NoteDto.LAYER_CURATED;
        ctx.createNote(req);
    }

    @AfterEach
    void tearDown() {
        ctx.close();
        events.close();
        snapshot.forEach((k, v) -> AppConfig.getInstance().set(k, v));
    }

    private String body() {
        return ctx.noteService().loadByKey("mysql").bodyMd;
    }

    private int version() {
        return ctx.noteService().loadByKey("mysql").version;
    }

    private WebException expect(int status, Executable call) {
        WebException e = assertThrows(WebException.class, call);
        assertEquals(status, e.status, e.getMessage());
        return e;
    }

    private static BlockAttrsRequest attrs(String type, String scope, String by, List<String> sources) {
        BlockAttrsRequest req = new BlockAttrsRequest();
        req.type = type;
        req.scope = scope;
        req.supersededBy = by;
        req.sources = sources;
        return req;
    }

    @Test
    @DisplayName("属性写在 ID 行上，详情与正文都读得到；重复保存不涨版本号")
    void attributesRoundTripWithoutNoopVersionBump() {
        BlockDetail before = ctx.block(POOL);
        BlockDetail d = ctx.setBlockAttributes(POOL, attrs("速查", "生产 MySQL 8.0", "ku:bbbbbbbb",
                List.of("ku:bbbbbbbb", SLOW)));

        assertEquals("速查", d.type());
        assertEquals("生产 MySQL 8.0", d.scope());
        assertEquals(SLOW, d.supersededBy());
        assertEquals(List.of(SLOW), d.sources());
        assertEquals(before.body(), d.body(), "属性只改 ID 行，不动正文");
        assertEquals("ku_aaaaaaaa", d.blockId());
        assertTrue(body().contains("type=速查"), body());
        assertTrue(body().contains("scope=\"生产 MySQL 8.0\""), body());
        // 属性里的引用统一写成模型形态（ku_xxx），解析时两种写法都认
        assertTrue(body().contains("by=ku_bbbbbbbb"), body());
        assertTrue(body().contains("src=ku_bbbbbbbb"), body());

        int v = version();
        BlockDetail same = ctx.setBlockAttributes(POOL, attrs("速查", "生产 MySQL 8.0", "ku:bbbbbbbb",
                List.of(SLOW)));
        assertEquals(v, version(), "同一组属性再存一次不该多一个版本号");
        assertEquals(d.sources(), same.sources());
    }

    @Test
    @DisplayName("传空串摘掉属性；#pN 归回所属知识块")
    void attributesClearAndNormalizeSubBlockId() {
        ctx.setBlockAttributes(POOL, attrs("速查", "生产", "", List.of()));
        BlockDetail cleared = ctx.setBlockAttributes(POOL + "#p1", attrs("", "", "", List.of()));

        assertEquals("", cleared.type());
        assertEquals("", cleared.scope());
        assertFalse(body().contains("type="), body());
        assertFalse(body().contains("scope="), body());
    }

    @Test
    @DisplayName("认不出的类型、非块 ID 的来源，都按 400 拒绝且不落盘")
    void rejectsBadAttributes() {
        int v = version();
        expect(400, () -> ctx.setBlockAttributes(POOL, attrs("随便", "", "", List.of())));
        expect(400, () -> ctx.setBlockAttributes(POOL, attrs("", "", "", List.of("会话结论"))));
        expect(400, () -> ctx.setBlockAttributes(POOL, attrs("", "", "不是块ID", List.of())));
        assertEquals(v, version());
    }

    @Test
    @DisplayName("改正文留历史；回滚恢复旧正文并保留当前治理状态")
    void historyAndRollback() {
        ctx.setBlockStatus(POOL, "verified");
        int versionBeforeEdit = version();

        // 网页端每次保存的是整篇正文：从当前正文改，状态标记才不会被测试自己抹掉
        SaveRequest edit = new SaveRequest();
        edit.bodyMd = body().replace("上限按核数配", "上限改成 16");
        ctx.saveNote("mysql", edit);

        List<BlockHistoryEntry> rows = ctx.blockHistory(POOL);
        assertEquals(1, rows.size());
        assertTrue(rows.get(0).body().contains("上限按核数配"), rows.get(0).body());
        assertEquals("连接池", rows.get(0).title());
        assertEquals(versionBeforeEdit, rows.get(0).noteVersion());

        int beforeVersion = version();
        BlockRollbackOutcome out = ctx.rollbackBlock(POOL, rows.get(0).id());
        assertTrue(out.changed());
        assertTrue(out.version() > beforeVersion);
        assertTrue(body().contains("上限按核数配"), body());
        assertFalse(body().contains("上限改成 16"), body());
        assertTrue(body().contains("status=verified"), "ID 行上的治理状态不能跟着回滚: " + body());

        assertFalse(ctx.rollbackBlock(POOL, rows.get(0).id()).changed());
    }

    @Test
    @DisplayName("历史版本不属于这个块时按 404 拒绝")
    void rollbackRejectsForeignHistory() {
        SaveRequest edit = new SaveRequest();
        edit.bodyMd = BODY.replace("上限按核数配", "上限改成 16");
        ctx.saveNote("mysql", edit);
        long poolHistory = ctx.blockHistory(POOL).get(0).id();

        expect(404, () -> ctx.rollbackBlock(SLOW, poolHistory));
    }

    @Test
    @DisplayName("保留代数设 0 时端口不再暴露历史")
    void historyHiddenWhenDisabled() {
        SaveRequest edit = new SaveRequest();
        edit.bodyMd = BODY.replace("上限按核数配", "上限改成 16");
        ctx.saveNote("mysql", edit);
        assertFalse(ctx.blockHistory(POOL).isEmpty());

        AppConfig.getInstance().set(ConfigKeys.KB_BLOCK_HISTORY_MAX, "0");
        assertTrue(ctx.blockHistory(POOL).isEmpty());
    }
}