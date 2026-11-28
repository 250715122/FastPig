package com.gt.service;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.NoteRepository;
import com.gt.config.ConfigKeys;
import com.gt.kb.repo.BlockCatalog;
import com.gt.storage.NoteFileStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 保存路径留块历史：只在块内容真的变了时留，快照是「用户上次看到的那一版」；
 * 回滚只恢复标题与正文，ID 行上的治理状态保持当前值。全部落在 @TempDir。
 */
class NoteServiceBlockHistoryTest {

    private static final String BODY = "# 连接池\n<!-- ku:aaaaaaaa -->\n\n上限按核数配，压测之后再定，不要照抄默认值。\n\n"
            + "# 慢查询\n<!-- ku:bbbbbbbb -->\n\n先看执行计划，再看锁等待，最后才动参数。\n";

    @TempDir
    Path tempDir;

    private NoteService service;
    private String autoAssign;
    private String autoUpd;
    private String scan;
    private String historyMax;

    @BeforeEach
    void setUp() {
        service = new NoteService(new NoteRepository(tempDir.resolve("fastpig.db").toString()),
                new NoteFileStorage(tempDir.toString()));
        autoAssign = AppConfig.getInstance().getString(ConfigKeys.KB_ID_AUTO_ASSIGN.key);
        autoUpd = AppConfig.getInstance().getString(ConfigKeys.KB_BLOCK_AUTO_UPD.key);
        scan = AppConfig.getInstance().getString(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE.key);
        historyMax = AppConfig.getInstance().getString(ConfigKeys.KB_BLOCK_HISTORY_MAX.key);
        // upd 关掉：回滚后的正文才与快照逐字一致，断言不用绕开自动维护的日期
        AppConfig.getInstance().set(ConfigKeys.KB_BLOCK_AUTO_UPD, "false");
        AppConfig.getInstance().set(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE, null);
        AppConfig.getInstance().set(ConfigKeys.KB_BLOCK_HISTORY_MAX, "20");
    }

    @AfterEach
    void tearDown() {
        AppConfig.getInstance().setString(ConfigKeys.KB_ID_AUTO_ASSIGN.key, autoAssign);
        AppConfig.getInstance().setString(ConfigKeys.KB_BLOCK_AUTO_UPD.key, autoUpd);
        AppConfig.getInstance().setString(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE.key, scan);
        AppConfig.getInstance().setString(ConfigKeys.KB_BLOCK_HISTORY_MAX.key, historyMax);
        service.close();
    }

    private NoteDto note(String key, String body) {
        NoteDto n = new NoteDto();
        n.id = UUID.randomUUID().toString();
        n.key = key;
        n.title = key;
        n.desc = key;
        n.bodyMd = body;
        n.createdAt = System.currentTimeMillis();
        n.updatedAt = n.createdAt;
        n.version = 1;
        return n;
    }

    private String body(String key) {
        return service.loadByKey(key).bodyMd;
    }

    private void edit(String key, java.util.function.UnaryOperator<String> change) {
        NoteDto n = service.loadByKey(key);
        n.bodyMd = change.apply(n.bodyMd);
        service.save(n);
    }

    @Test
    @DisplayName("首次保存不留历史，内容变了才留旧的标题与正文")
    void recordsOnlyChangedBlocks() {
        service.save(note("mysql", BODY));
        assertTrue(service.blockRepository().history("ku_aaaaaaaa", 20).isEmpty());

        edit("mysql", b -> b.replace("上限按核数配", "上限改成 16"));
        List<BlockCatalog.HistoryRow> rows = service.blockRepository().history("ku_aaaaaaaa", 20);
        assertEquals(1, rows.size());
        assertTrue(rows.get(0).body().contains("上限按核数配"), rows.get(0).body());
        assertEquals(1, rows.get(0).noteVersion());
        assertEquals("连接池", rows.get(0).title());
        // 没动的块不陪跑
        assertTrue(service.blockRepository().history("ku_bbbbbbbb", 20).isEmpty());
    }

    @Test
    @DisplayName("只改治理属性或正文没变，都不产生历史")
    void governanceChangesAreNotContentHistory() {
        service.save(note("mysql", BODY));
        edit("mysql", b -> b.replace("上限按核数配", "上限改成 16"));
        int rows = service.blockRepository().history("ku_aaaaaaaa", 20).size();

        service.updateBlockAttributes("ku_aaaaaaaa", "", "生产 MySQL", "", List.of());
        assertEquals(rows, service.blockRepository().history("ku_aaaaaaaa", 20).size());

        edit("mysql", b -> b); // 正文一字未改
        assertEquals(rows, service.blockRepository().history("ku_aaaaaaaa", 20).size());
    }

    @Test
    @DisplayName("回滚恢复旧正文，保留当前 ID 行上的状态；再滚同一版不再改动")
    void rollbackRestoresBodyAndKeepsGovernance() {
        service.save(note("mysql", BODY));
        edit("mysql", b -> b.replace("上限按核数配", "上限改成 16")
                .replace("<!-- ku:aaaaaaaa -->", "<!-- ku:aaaaaaaa status=verified -->"));
        long historyId = service.blockRepository().history("ku_aaaaaaaa", 20).get(0).id();

        int beforeVersion = service.loadByKey("mysql").version;
        NoteService.RollbackOutcome out = service.rollbackBlock("ku_aaaaaaaa", historyId);
        assertTrue(out.changed());
        assertTrue(out.version() > beforeVersion, "回滚是一次普通保存，版本号要往前走");
        String text = body("mysql");
        assertTrue(text.contains("上限按核数配"), text);
        assertFalse(text.contains("上限改成 16"), text);
        assertTrue(text.contains("status=verified"), "治理状态不能跟着正文一起回滚: " + text);
        assertTrue(text.contains("<!-- ku:aaaaaaaa"), text);

        NoteService.RollbackOutcome again = service.rollbackBlock("ku_aaaaaaaa", historyId);
        assertFalse(again.changed());
    }

    @Test
    @DisplayName("保留代数设 0 时保存不留历史，回滚也没有历史可回")
    void zeroMaxTurnsHistoryOff() {
        AppConfig.getInstance().set(ConfigKeys.KB_BLOCK_HISTORY_MAX, "0");
        service.save(note("mysql", BODY));
        edit("mysql", b -> b.replace("上限按核数配", "上限改成 16"));
        assertTrue(service.blockRepository().history("ku_aaaaaaaa", 20).isEmpty());
    }
}