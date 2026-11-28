package com.gt.service;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.NoteRepository;
import com.gt.config.ConfigKeys;
import com.gt.crypto.NoteEncryptionService;
import com.gt.kb.chunk.ChunkProfile;
import com.gt.kb.chunk.DefaultChunker;
import com.gt.kb.id.BlockIdAssigner;
import com.gt.kb.id.BlockSensitivity;
import com.gt.kb.model.KnowledgeBlock;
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
 * 保存路径顺手补敏感标记。全部落在 @TempDir，不碰真实 notes / fastpig.db / config.properties。
 *
 * 这一层的方向是单向的：只升级不降级，人工标高的级自动扫描不许撤掉；
 * 且任何情况下都不许改动正文——标记只写在块 ID 注释行上。
 */
public class NoteServiceSensitiveTest {

    private static final DefaultChunker CHUNKER = new DefaultChunker();

    @TempDir
    Path tempDir;

    private NoteFileStorage storage;
    private NoteService service;
    private String autoAssignSnapshot;
    private String scanSnapshot;

    @BeforeEach
    public void setUp() {
        String db = tempDir.resolve("fastpig.db").toString();
        storage = new NoteFileStorage(tempDir.toString());
        service = new NoteService(new NoteRepository(db), storage);
        autoAssignSnapshot = AppConfig.getInstance().getString(ConfigKeys.KB_ID_AUTO_ASSIGN.key);
        scanSnapshot = AppConfig.getInstance().getString(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE.key);
        AppConfig.getInstance().set(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE, null);
    }

    @AfterEach
    public void tearDown() {
        AppConfig.getInstance().setString(ConfigKeys.KB_ID_AUTO_ASSIGN.key, autoAssignSnapshot);
        AppConfig.getInstance().setString(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE.key, scanSnapshot);
        service.close();
    }

    private NoteDto note(String key, String body) {
        NoteDto n = new NoteDto();
        n.id = UUID.randomUUID().toString();
        n.key = key;
        n.title = "MySQL 运维";
        n.desc = "MySQL 运维";
        n.bodyMd = body;
        n.createdAt = System.currentTimeMillis();
        n.updatedAt = n.createdAt;
        n.version = 1;
        return n;
    }

    private static String levelOf(NoteDto n, String title) {
        List<KnowledgeBlock> blocks = CHUNKER.chunk(n.key, n.desc, n.bodyMd,
                ChunkProfile.forNote(n.noteType, n.layer));
        KnowledgeBlock b = blocks.stream().filter(x -> title.equals(x.title())).findFirst()
                .orElseThrow(() -> new AssertionError("没有块 " + title + ": " + blocks));
        return BlockSensitivity.levelOf(n.bodyMd, b.id());
    }

    @Test
    @DisplayName("口令块补 high、内网地址块补 medium，正文一个字都不改")
    public void saveMarksEachBlockAtItsOwnLevel() {
        String body = "# 账号\n\npassword=hunter7\n\n# 拓扑\n\n主库 192.168.1.10，从库另算。\n";
        NoteDto n = note("mysql", body);

        service.save(n);

        assertEquals("high", levelOf(n, "账号"));
        assertEquals("medium", levelOf(n, "拓扑"));
        assertTrue(BlockIdAssigner.preservesText(body, n.bodyMd), "补标记改动了正文:\n" + n.bodyMd);
        assertTrue(n.bodyMd.contains("password=hunter7"), "明文口令该原样留在笔记里，只加标记");
        assertTrue(n.bodyMd.contains("192.168.1.10"), n.bodyMd);
    }

    @Test
    @DisplayName("同一块命中多条规则时取最强的那条")
    public void strongestRuleWinsWithinOneBlock() {
        NoteDto n = note("mysql", "# 账号\n\n主库 192.168.1.10，password=hunter7\n");

        service.save(n);

        assertEquals("high", levelOf(n, "账号"));
    }

    @Test
    @DisplayName("人工标高的级不被自动扫描降下来，标低的级会被升上去")
    public void humanMarkIsOnlyEverUpgraded() {
        NoteDto high = note("keep", "# 账号\n<!-- ku:aaaa2222 sensitivity=high -->\n\n这一段其实很干净。\n");
        service.save(high);
        assertEquals("high", levelOf(high, "账号"), "自动扫描把人工标的 high 撤掉了");

        NoteDto upgrade = note("rise", "# 账号\n<!-- ku:bbbb3333 sensitivity=medium -->\n\npassword=hunter7\n");
        service.save(upgrade);
        assertEquals("high", levelOf(upgrade, "账号"));
    }

    @Test
    @DisplayName("secret 比分级更强，自动扫描既不覆盖也不摘掉它")
    public void secretIsNeverOverwritten() {
        NoteDto n = note("mysql", "# 账号\n<!-- ku:aaaa2222 sensitivity=secret -->\n\npassword=hunter7\n");

        service.save(n);

        assertTrue(n.bodyMd.contains("sensitivity=secret"), n.bodyMd);
        assertTrue(BlockSensitivity.isSecret(n.bodyMd, "ku_aaaa2222"));
    }

    @Test
    @DisplayName("干净笔记保存后正文一字不变，再保存一次也不抖动")
    public void cleanNoteIsUntouchedAndIdempotent() {
        String body = "# 索引\n\n正文一\n\n# 慢查询\n\n正文二\n";
        NoteDto n = note("mysql", body);
        service.save(n);
        String first = n.bodyMd;

        service.save(n);

        assertEquals(first, n.bodyMd, "第二次保存又改了正文");
        assertFalse(first.contains("sensitivity="), first);
    }

    @Test
    @DisplayName("开关关掉后不扫描，正文与标记都保持原样")
    public void switchOffLeavesBodyUntouched() {
        AppConfig.getInstance().set(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE, "false");
        NoteDto n = note("mysql", "# 账号\n\npassword=hunter7\n");

        service.save(n);

        assertEquals("none", levelOf(n, "账号"));
        assertFalse(n.bodyMd.contains("sensitivity="), n.bodyMd);
    }

    @Test
    @DisplayName("没有 ID 行时标记无处可写，关掉补 ID 就不该硬塞一行进去")
    public void blockWithoutIdLineCannotBeMarked() {
        AppConfig.getInstance().set(ConfigKeys.KB_ID_AUTO_ASSIGN, "false");
        String body = "# 账号\n\npassword=hunter7\n";
        NoteDto n = note("mysql", body);

        service.save(n);

        assertEquals(body, n.bodyMd);
    }

    @Test
    @DisplayName("私密笔记不扫描：正文是密文，扫出来的东西没有意义")
    public void encryptedNoteIsSkipped() throws Exception {
        String body = "# 账号\n\npassword=hunter7\n";
        NoteDto n = note("vault", body);
        NoteEncryptionService.enable(n, "note-pwd".toCharArray(), "master-pwd".toCharArray());

        service.save(n);

        assertEquals(body, n.bodyMd, "私密笔记被写进了标记");
        NoteDto loaded = service.loadByKey("vault");
        assertTrue(loaded.encrypted);
        NoteEncryptionService.unlock(loaded, "note-pwd".toCharArray(), false);
        assertFalse(loaded.bodyMd.contains("sensitivity="), loaded.bodyMd);
    }
}