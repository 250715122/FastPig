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
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 保存路径维护块更新日期 upd。全部落在 @TempDir，不碰真实 notes / fastpig.db。
 *
 * upd 只在块内容真的变了时写：第一次保存不写（没有「变更」可言），
 * 没改的块不写，同一天重复保存不抖动；开关关掉就完全不碰。
 */
public class NoteServiceUpdatedAtTest {

    @TempDir
    Path tempDir;

    private NoteService service;
    private String autoAssignSnapshot;
    private String autoUpdSnapshot;
    private String scanSnapshot;

    @BeforeEach
    public void setUp() {
        String db = tempDir.resolve("fastpig.db").toString();
        service = new NoteService(new NoteRepository(db), new NoteFileStorage(tempDir.toString()));
        autoAssignSnapshot = AppConfig.getInstance().getString(ConfigKeys.KB_ID_AUTO_ASSIGN.key);
        autoUpdSnapshot = AppConfig.getInstance().getString(ConfigKeys.KB_BLOCK_AUTO_UPD.key);
        scanSnapshot = AppConfig.getInstance().getString(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE.key);
        // 只测 upd：敏感扫描关掉，免得口令样例顺手改了 ID 行干扰断言
        AppConfig.getInstance().set(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE, null);
    }

    @AfterEach
    public void tearDown() {
        AppConfig.getInstance().setString(ConfigKeys.KB_ID_AUTO_ASSIGN.key, autoAssignSnapshot);
        AppConfig.getInstance().setString(ConfigKeys.KB_BLOCK_AUTO_UPD.key, autoUpdSnapshot);
        AppConfig.getInstance().setString(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE.key, scanSnapshot);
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

    private static String today() {
        return LocalDate.now().format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
    }

    @Test
    @DisplayName("第一次保存不写 upd，改了一个块再保存只给那个块写当天日期")
    public void onlyChangedBlocksGetStamp() {
        NoteDto n = note("kafka", "# 索引\n\n原文 A\n\n# 慢查询\n\n原文 B\n");
        service.save(n);
        String first = n.bodyMd;
        assertFalse(first.contains("upd="), "第一次保存就写 upd 了:\n" + first);

        n.bodyMd = first.replace("原文 A", "改过的 A");
        service.save(n);

        List<String> idLines = idLines(n.bodyMd);
        assertEquals(2, idLines.size(), n.bodyMd);
        assertTrue(idLines.get(0).contains("upd=" + today()), "改过的块没写当天日期:\n" + n.bodyMd);
        assertFalse(idLines.get(1).contains("upd="), "没改的块被顺带写了日期:\n" + n.bodyMd);
        assertTrue(n.bodyMd.contains("改过的 A") && n.bodyMd.contains("原文 B"));
    }

    @Test
    @DisplayName("没有内容变化时重复保存，正文逐字不变")
    public void unchangedSaveIsStable() {
        NoteDto n = note("kafka", "# 索引\n\n原文 A\n\n# 慢查询\n\n原文 B\n");
        service.save(n);
        n.bodyMd = n.bodyMd.replace("原文 A", "改过的 A");
        service.save(n);
        String stamped = n.bodyMd;

        service.save(n);

        assertEquals(stamped, n.bodyMd, "无改动保存又动了正文");
        assertEquals(1, count(stamped, "upd="), stamped);
    }

    @Test
    @DisplayName("开关关掉后内容再变也不写 upd")
    public void switchOffSkipsStamp() {
        NoteDto n = note("kafka", "# 索引\n\n原文 A\n");
        service.save(n);

        AppConfig.getInstance().set(ConfigKeys.KB_BLOCK_AUTO_UPD, "false");
        n.bodyMd = n.bodyMd.replace("原文 A", "改过的 A");
        service.save(n);

        assertFalse(n.bodyMd.contains("upd="), n.bodyMd);
    }

    @Test
    @DisplayName("type/by/src 属性落进块目录，供健康报告与检索结果使用")
    public void governanceAttrsReachCatalog() {
        String body = "# 建集群\n"
                + "<!-- ku:aaaa2222 type=cmd by=ku:22222222 src=ku:33333333,ku:44444444 -->\n\n"
                + "先装 JDK。\n\n# 另一块\n<!-- ku:bbbb2222 -->\n\n正文。\n";
        NoteDto n = note("kafka", body);

        service.save(n);

        List<BlockCatalog.BlockRow> rows = service.blockRepository().allCatalogRows();
        BlockCatalog.BlockRow a = rows.stream().filter(r -> r.blockId().equals("ku_aaaa2222"))
                .findFirst().orElseThrow();
        assertEquals("cmd", a.type());
        assertEquals("ku_22222222", a.supersededBy());
        assertEquals(List.of("ku_33333333", "ku_44444444"), a.sources());
        assertTrue(a.updatedAt() > 0);

        BlockCatalog.BlockRow b = rows.stream().filter(r -> r.blockId().equals("ku_bbbb2222"))
                .findFirst().orElseThrow();
        assertEquals("", b.type());
        assertEquals("", b.supersededBy());
        assertEquals(List.of(), b.sources());
    }

    private static List<String> idLines(String body) {
        return java.util.Arrays.stream(body.split("\n"))
                .filter(line -> line.startsWith("<!-- ku:"))
                .toList();
    }

    private static int count(String text, String needle) {
        int n = 0;
        int i = 0;
        while ((i = text.indexOf(needle, i)) >= 0) {
            n++;
            i += needle.length();
        }
        return n;
    }
}