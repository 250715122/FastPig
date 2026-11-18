package com.gt.web;

import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import com.gt.kb.model.BlockSummary;
import com.gt.kb.search.BlockPrefixQuery;
import com.gt.web.WebDtos.SaveRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 首行「key/前缀」直达块：切分规则与接线后的候选查询。
 *
 * 桌面联想与网页命令面板共用 {@link BlockPrefixQuery} 与 {@code searchBlockTitlePrefix}，
 * 所以这里验的是两端共同的那条路径。全部跑在 @TempDir 上，不碰真实 notes / fastpig.db / config.properties。
 */
class BlockPrefixSearchTest {

    private static final String BODY = "# 索引\n\nB+ 树与最左前缀。\n\n# 慢查询\n\n先看执行计划。\n";

    @TempDir
    Path tempDir;

    private WebEvents events;
    private WebContext ctx;
    private String separatorSnapshot;
    private String limitSnapshot;

    @BeforeEach
    void setUp() {
        events = new WebEvents();
        ctx = new WebContext(tempDir, events);
        separatorSnapshot = AppConfig.getInstance().getString(ConfigKeys.SEARCH_BLOCK_SEPARATOR.key);
        limitSnapshot = AppConfig.getInstance().getString(ConfigKeys.SEARCH_BLOCK_PREFIX_LIMIT.key);
        AppConfig.getInstance().set(ConfigKeys.SEARCH_BLOCK_SEPARATOR, null);
        AppConfig.getInstance().set(ConfigKeys.SEARCH_BLOCK_PREFIX_LIMIT, null);
        note("mysql");
        note("redis");
    }

    @AfterEach
    void tearDown() {
        AppConfig.getInstance().set(ConfigKeys.SEARCH_BLOCK_SEPARATOR, separatorSnapshot);
        AppConfig.getInstance().set(ConfigKeys.SEARCH_BLOCK_PREFIX_LIMIT, limitSnapshot);
        ctx.close();
        events.close();
    }

    private void note(String key) {
        SaveRequest req = new SaveRequest();
        req.key = key;
        req.desc = key + " 笔记";
        req.bodyMd = BODY;
        req.domain = "数据库";
        req.topic = "MySQL";
        ctx.createNote(req);
    }

    private void encrypt(String key) {
        SaveRequest req = new SaveRequest();
        req.encrypted = true;
        req.bodyMd = "密文";
        req.cipherIv = "iv";
        req.pwdWrappedDek = "dek";
        ctx.saveNote(key, req);
    }

    @Test
    @DisplayName("第一个分隔符左边是 key，右边是前缀；两边空白都去掉，前缀可以为空")
    void parseSplitsAtFirstSeparator() {
        assertEquals(new BlockPrefixQuery("mysql", "sy"),
                BlockPrefixQuery.parse("mysql/sy", "/").orElseThrow());
        assertEquals(new BlockPrefixQuery("mysql", ""),
                BlockPrefixQuery.parse("mysql/", "/").orElseThrow());
        assertEquals(new BlockPrefixQuery("mysql", "sy"),
                BlockPrefixQuery.parse("  mysql / sy  ", "/").orElseThrow());
        assertEquals(new BlockPrefixQuery("mysql", "a/b"),
                BlockPrefixQuery.parse("mysql/a/b", "/").orElseThrow());
    }

    @Test
    @DisplayName("快捷命令的 : 与 ： 前缀先剥掉，再按分隔符切")
    void parseStripsCommandColon() {
        assertEquals(new BlockPrefixQuery("mysql", "sy"),
                BlockPrefixQuery.parse(":mysql/sy", "/").orElseThrow());
        assertEquals(new BlockPrefixQuery("mysql", "sy"),
                BlockPrefixQuery.parse("：mysql/sy", "/").orElseThrow());
    }

    @Test
    @DisplayName("分隔符走配置：改成 # 之后只认 #，留空则整条通道关闭")
    void parseUsesConfiguredSeparator() {
        assertEquals(new BlockPrefixQuery("mysql", "sy"),
                BlockPrefixQuery.parse("mysql#sy", "#").orElseThrow());
        assertTrue(BlockPrefixQuery.parse("mysql/sy", "#").isEmpty());
        assertTrue(BlockPrefixQuery.parse("mysql/sy", "").isEmpty());
        assertTrue(BlockPrefixQuery.parse("mysql/sy", null).isEmpty());
    }

    @Test
    @DisplayName("没有分隔符、key 为空、整行为空都不算块直达")
    void parseNeedsBothSides() {
        assertTrue(BlockPrefixQuery.parse("mysql", "/").isEmpty());
        assertTrue(BlockPrefixQuery.parse("/sy", "/").isEmpty());
        assertTrue(BlockPrefixQuery.parse("   /sy", "/").isEmpty());
        assertTrue(BlockPrefixQuery.parse("", "/").isEmpty());
        assertTrue(BlockPrefixQuery.parse(null, "/").isEmpty());
    }

    @Test
    @DisplayName("描述里本来带斜杠的笔记不受影响：切出来的 key 查不到就退回笔记联想")
    void slashInsideDescFallsBackToNoteSuggest() {
        BlockPrefixQuery q = BlockPrefixQuery.parse("mysql 主从/复制", "/").orElseThrow();
        assertEquals("mysql 主从", q.noteKey());
        assertEquals("复制", q.prefix());
        assertTrue(ctx.suggestBlocks("mysql 主从/复制").isEmpty());
    }

    @Test
    @DisplayName("首字母与全拼命中同一批块，候选带标题与行号可直接跳转")
    void pinyinInitialsAndFullPinyinHitSameBlocks() {
        List<BlockSummary> hits = ctx.suggestBlocks("mysql/sy");
        assertEquals(1, hits.size(), hits.toString());
        BlockSummary hit = hits.get(0);
        assertEquals("索引", hit.title());
        assertEquals("mysql", hit.noteKey());
        assertTrue(hit.startLine() > 0, "行号必须能直接用于跳转: " + hit);
        assertTrue(hit.endLine() >= hit.startLine(), hit.toString());
        assertEquals(hits, ctx.suggestBlocks("mysql/suoyin"));
        assertEquals(hits, ctx.suggestBlocks("mysql/SY"));
        assertTrue(ctx.suggestBlocks("mysql/zzz").isEmpty());
    }

    @Test
    @DisplayName("候选只来自 key 指定的那篇；前缀为空列出该篇全部块")
    void candidatesAreScopedToTheNote() {
        assertEquals("redis", ctx.suggestBlocks("redis/sy").get(0).noteKey());
        List<BlockSummary> all = ctx.suggestBlocks("mysql/");
        assertEquals(2, all.size(), all.toString());
        assertTrue(all.stream().allMatch(b -> "mysql".equals(b.noteKey())), all.toString());
    }

    @Test
    @DisplayName("key 不存在、笔记已删除、笔记是私密的一律不给候选")
    void unknownDeletedAndEncryptedNotesGiveNothing() {
        assertTrue(ctx.suggestBlocks("nosuch/sy").isEmpty());

        ctx.deleteNote("redis");
        assertTrue(ctx.suggestBlocks("redis/sy").isEmpty());

        note("locked");
        encrypt("locked");
        assertTrue(ctx.suggestBlocks("locked/").isEmpty());
    }

    @Test
    @DisplayName("条数上限与分隔符都读配置，改完立刻生效不用重启")
    void limitAndSeparatorComeFromConfig() {
        AppConfig.getInstance().set(ConfigKeys.SEARCH_BLOCK_PREFIX_LIMIT, "1");
        assertEquals(1, ctx.suggestBlocks("mysql/").size());

        AppConfig.getInstance().set(ConfigKeys.SEARCH_BLOCK_SEPARATOR, "#");
        assertTrue(ctx.suggestBlocks("mysql/sy").isEmpty());
        assertEquals(1, ctx.suggestBlocks("mysql#sy").size());

        AppConfig.getInstance().set(ConfigKeys.SEARCH_BLOCK_SEPARATOR, "");
        assertTrue(ctx.suggestBlocks("mysql#sy").isEmpty());
        assertTrue(ctx.suggestBlocks("mysql/sy").isEmpty());
    }
}