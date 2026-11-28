package com.gt.kb.chunk;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.kb.govern.AiWriteGrants;
import com.gt.kb.id.BlockIdAssigner;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.shard.NoteMeta;
import com.gt.kb.shard.ShardedNoteStore;
import com.gt.storage.NoteFileStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 切块 v3 迁移：只搬 ID 注释行、正文逐字不变；旧 ID 按行范围归属新块并提升属性；
 * dry-run 不落盘，apply 先备份，回退把正文还原。全部落在 @TempDir。
 */
public class ChunkMigrationV3Test {

    @TempDir
    Path tempDir;

    @BeforeEach
    public void pinV3Rules() {
        AppConfig cfg = AppConfig.getInstance();
        cfg.set(ConfigKeys.KB_CHUNK_HEADING_MAX_LEVEL, "1");
        cfg.set(ConfigKeys.KB_CHUNK_LOG_WHOLE_DOC, "true");
    }

    private Path notesDir() {
        return tempDir.resolve("notes");
    }

    private static NoteDto note(String key, String body) {
        NoteDto n = new NoteDto();
        n.id = UUID.randomUUID().toString();
        n.key = key;
        n.title = key;
        n.desc = key + " 描述";
        n.bodyMd = body;
        n.noteType = NoteDto.DEFAULT_NOTE_TYPE;
        n.createdAt = System.currentTimeMillis();
        n.updatedAt = n.createdAt;
        n.version = 1;
        return n;
    }

    private void saveV2(NoteDto... notes) {
        ShardedNoteStore store = new ShardedNoteStore(notesDir());
        for (NoteDto n : notes) {
            store.save(n, notesDir().resolve(n.key));
        }
    }

    private void saveV1(NoteDto... notes) {
        NoteFileStorage storage = new NoteFileStorage(tempDir.toString());
        for (NoteDto n : notes) {
            storage.saveToFile(n);
        }
    }

    private String bodyOf(String key) throws IOException {
        return new ShardedNoteStore(notesDir()).loadBody(notesDir().resolve(key));
    }

    private static ChunkMigrationV3.Options options(boolean apply) {
        ChunkMigrationV3.Options options = new ChunkMigrationV3.Options();
        options.apply = apply;
        options.out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        return options;
    }

    private static ChunkMigrationV3.NoteResult resultFor(ChunkMigrationV3.Summary s, String key) {
        return s.notes().stream().filter(r -> r.key().equals(key)).findFirst()
                .orElseThrow(() -> new AssertionError("缺少结果: " + key));
    }

    private static ChunkMigrationV3.NotePlan planOf(NoteDto note, String body, String... usedIds) {
        return ChunkMigrationV3.plan(note, body, new HashSet<>(Set.of(usedIds)));
    }

    private static int countOccurrences(String text, String needle) {
        return text.split(java.util.regex.Pattern.quote(needle), -1).length - 1;
    }

    // ==================== 纯规划 ====================

    @Test
    public void h2SectionsCollapseIntoOneH1BlockAndKeepFirstId() {
        String body = "# 手册\n"
                + "<!-- ku:aaaa2222 sensitivity=medium -->\n\n"
                + "## 部署\n<!-- ku:bbbb3333 -->\n\n部署内容。\n\n"
                + "## 回滚\n<!-- ku:cccc4444 -->\n\n回滚内容。\n";

        ChunkMigrationV3.NotePlan p = planOf(note("mysql", body), body,
                "ku_aaaa2222", "ku_bbbb3333", "ku_cccc4444");

        assertTrue(p.problems.isEmpty(), p.problems.toString());
        assertEquals(1, p.blocks.size());
        ChunkMigrationV3.BlockPlan block = p.blocks.get(0);
        assertEquals("ku_aaaa2222", block.blockId());
        assertEquals(List.of("ku_bbbb3333", "ku_cccc4444"), block.sweptIds());
        assertEquals(0, p.fresh);
        assertTrue(p.changed);

        assertEquals(List.of(
                        new ChunkMigrationV3.OldIdRef("ku_aaaa2222", 2, ChunkMigrationV3.DISPOSITION_SURVIVOR,
                                "ku_aaaa2222"),
                        new ChunkMigrationV3.OldIdRef("ku_bbbb3333", 5, ChunkMigrationV3.DISPOSITION_SWEPT,
                                "ku_aaaa2222"),
                        new ChunkMigrationV3.OldIdRef("ku_cccc4444", 10, ChunkMigrationV3.DISPOSITION_SWEPT,
                                "ku_aaaa2222")),
                p.ids);

        assertEquals("# 手册\n"
                + "<!-- ku:aaaa2222 sensitivity=medium -->\n\n"
                + "## 部署\n\n部署内容。\n\n"
                + "## 回滚\n\n回滚内容。\n", p.after);
        assertTrue(BlockIdAssigner.preservesText(body, p.after));
    }

    @Test
    public void strongestSensitivityAndStatusArePromoted() {
        String body = "# 手册\n"
                + "<!-- ku:aaaa2222 sensitivity=medium status=verified -->\n\n"
                + "## 部署\n<!-- ku:bbbb3333 sensitivity=high status=archived -->\n\n内容。\n";

        ChunkMigrationV3.NotePlan p = planOf(note("kb", body), body, "ku_aaaa2222", "ku_bbbb3333");

        assertEquals(1, p.blocks.size());
        ChunkMigrationV3.BlockPlan block = p.blocks.get(0);
        assertTrue(block.sensitivityPromoted());
        assertTrue(block.statusPromoted());
        assertEquals(List.of("status: verified / archived"), block.conflicts());

        String merged = p.after.split("\n", -1)[1];
        assertEquals("<!-- ku:aaaa2222 status=archived sensitivity=high -->", merged);
    }

    @Test
    public void authorAiSurvivesOnlyWhenAllMergedBlocksAreAi() {
        String allAi = "# AI 沉淀\n<!-- ku:aaaa2222 author=ai -->\n\n正文。\n"
                + "<!-- ku:bbbb3333 author=ai -->\n";
        ChunkMigrationV3.NotePlan kept = planOf(note("ai", allAi), allAi, "ku_aaaa2222", "ku_bbbb3333");
        assertTrue(kept.blocks.isEmpty() || kept.blocks.get(0).conflicts().stream()
                .noneMatch(c -> c.startsWith("author")), kept.blocks.toString());
        assertTrue(kept.after.contains("author=ai"));

        String mixed = "# 人工笔记\n<!-- ku:aaaa2222 -->\n\n正文。\n"
                + "<!-- ku:bbbb3333 author=ai -->\n";
        ChunkMigrationV3.NotePlan dropped = planOf(note("human", mixed), mixed, "ku_aaaa2222", "ku_bbbb3333");
        assertTrue(dropped.blocks.get(0).conflicts().contains("author: ai / 人工"));
        assertFalse(dropped.after.contains("author=ai"));
    }

    @Test
    public void conflictingTypeAndByAreDroppedWhileScopeSourcesAndUpdMerge() {
        String body = "# 标题\n"
                + "<!-- ku:aaaa2222 type=runbook scope=prod src=ku:dddd4444 by=ku:eeee5555 upd=20260101 -->\n\n"
                + "正文一。\n\n"
                + "<!-- ku:bbbb3333 type=note scope=prod src=ku:ffff6666 by=ku:dddd4444 upd=20260202 -->\n";
        String withId = body;

        ChunkMigrationV3.NotePlan p = planOf(note("attrs", withId), withId, "ku_aaaa2222", "ku_bbbb3333");

        assertEquals(1, p.blocks.size());
        List<String> conflicts = p.blocks.get(0).conflicts();
        assertTrue(conflicts.contains("type: runbook / note"), conflicts.toString());
        assertTrue(conflicts.contains("by: ku_eeee5555 / ku_dddd4444"), conflicts.toString());
        String merged = p.after.split("\n", -1)[1];
        assertEquals("<!-- ku:aaaa2222 scope=prod by=ku_eeee5555 src=ku_dddd4444,ku_ffff6666 upd=20260202 -->",
                merged);
    }

    @Test
    public void preambleKeepsItsIdAndHeadingGetsFreshOne() {
        String body = "前言第一段。\n<!-- ku:aaaa2222 -->\n\n# 甲\n\n甲正文。\n";

        ChunkMigrationV3.NotePlan p = planOf(note("pre", body), body, "ku_aaaa2222");

        assertTrue(p.problems.isEmpty(), p.problems.toString());
        assertEquals(2, p.blocks.size());
        assertEquals("ku_aaaa2222", p.blocks.get(0).blockId());
        assertTrue(BlockIdCodec.isValidId(p.blocks.get(1).blockId()));
        assertEquals(1, p.fresh);
        assertTrue(p.after.startsWith("<!-- ku:aaaa2222 -->\n前言第一段。\n"), p.after);
        assertTrue(BlockIdAssigner.preservesText(body, p.after));

        List<com.gt.kb.model.KnowledgeBlock> blocks = new DefaultChunker().chunk("pre", "pre 描述", p.after,
                new ChunkProfile(false, 1500, 800, 100, 1));
        assertEquals(List.of("ku_aaaa2222", p.blocks.get(1).blockId()),
                blocks.stream().map(com.gt.kb.model.KnowledgeBlock::id).toList());
    }

    @Test
    public void headingAboveMaxLevelIsBodySoIdGoesToBlockHead() {
        // max=1 时 ## 不是边界；ID 若插到 ## 下会变成强制边界，把整篇劈成两块
        String body = "## 取消WPS拼写检查\n<!-- ku:aaaa2222 -->\n\n内容。\n";

        ChunkMigrationV3.NotePlan p = planOf(note("ppt", body), body, "ku_aaaa2222");

        assertTrue(p.problems.isEmpty(), p.problems.toString());
        assertEquals(1, p.blocks.size());
        assertEquals("ku_aaaa2222", p.blocks.get(0).blockId());
        assertTrue(p.after.startsWith("<!-- ku:aaaa2222 -->\n## 取消WPS拼写检查\n"), p.after);
        assertTrue(BlockIdAssigner.preservesText(body, p.after));

        List<com.gt.kb.model.KnowledgeBlock> blocks = new DefaultChunker().chunk("ppt", "ppt 描述", p.after,
                new ChunkProfile(false, 1500, 800, 100, 1));
        assertEquals(1, blocks.size());
        assertEquals("ku_aaaa2222", blocks.get(0).id());
    }

    @Test
    public void idWithoutOwningBlockIsOrphanedAndRemoved() {
        String body = "<!-- ku:aaaa2222 -->\n\n# 甲\n\n正文。\n";

        ChunkMigrationV3.NotePlan p = planOf(note("orphan", body), body, "ku_aaaa2222");

        assertEquals(1, p.blocks.size());
        assertEquals(List.of(new ChunkMigrationV3.OldIdRef("ku_aaaa2222", 1,
                ChunkMigrationV3.DISPOSITION_ORPHAN, "")), p.ids);
        assertEquals(1, p.fresh);
        assertFalse(p.after.contains("ku:aaaa2222"));
        assertTrue(BlockIdAssigner.preservesText(body, p.after));

        List<com.gt.kb.model.KnowledgeBlock> blocks = new DefaultChunker().chunk("orphan", "orphan 描述", p.after,
                new ChunkProfile(false, 1500, 800, 100, 1));
        assertEquals(p.blocks.get(0).blockId(), blocks.get(0).id());
    }

    @Test
    public void alreadyV3BodyIsLeftAlone() {
        String body = "# 甲\n<!-- ku:aaaa2222 status=verified -->\n\n正文。\n";

        ChunkMigrationV3.NotePlan p = planOf(note("v3", body), body, "ku_aaaa2222");

        assertFalse(p.changed);
        assertEquals(body, p.after);
        assertEquals(0, p.fresh);
        assertEquals(List.of(new ChunkMigrationV3.OldIdRef("ku_aaaa2222", 2,
                ChunkMigrationV3.DISPOSITION_SURVIVOR, "ku_aaaa2222")), p.ids);
    }

    @Test
    public void wholeDocLogMergesAllIdsIntoTheFirstOne() {
        String body = "2026-11-01 处理告警\n"
                + "<!-- ku:aaaa2222 -->\n\n内容一。\n\n"
                + "2026-11-02 重启从库\n<!-- ku:bbbb3333 sensitivity=high -->\n\n内容二。\n";
        NoteDto log = note("log", body);
        log.noteType = NoteDto.TYPE_LOG;

        ChunkMigrationV3.NotePlan p = planOf(log, body, "ku_aaaa2222", "ku_bbbb3333");

        assertTrue(p.wholeDoc);
        assertEquals(1, p.blocks.size());
        assertEquals("ku_aaaa2222", p.blocks.get(0).blockId());
        assertEquals(List.of("ku_bbbb3333"), p.blocks.get(0).sweptIds());
        assertEquals("<!-- ku:aaaa2222 sensitivity=high -->\n2026-11-01 处理告警\n\n内容一。\n\n"
                + "2026-11-02 重启从库\n\n内容二。\n", p.after);
        assertTrue(BlockIdAssigner.preservesText(body, p.after));
    }

    @Test
    public void crlfAndMixedLineEndingsArePreserved() {
        String body = "# 手册\r\n<!-- ku:aaaa2222 -->\r\n\r\n## 部署\r\n<!-- ku:bbbb3333 -->\r\n\r\n内容。\r\n";

        ChunkMigrationV3.NotePlan p = planOf(note("crlf", body), body, "ku_aaaa2222", "ku_bbbb3333");

        assertEquals(1, p.blocks.size());
        assertTrue(BlockIdAssigner.preservesText(body, p.after));
        assertTrue(p.after.contains("<!-- ku:aaaa2222 -->\r\n"));
        assertFalse(p.after.replace("\r\n", "").contains("\n"), "CRLF 被换成了孤立 LF");
        assertFalse(p.after.replace("\r\n", "").contains("\r"), "出现了孤立 CR");
    }

    // ==================== 磁盘：dry-run / apply / 回退 ====================

    private NoteDto h2Note(String key) {
        return note(key, "# MySQL 手册\n<!-- ku:aaaa2222 -->\n\n## 索引\n<!-- ku:bbbb3333 -->\n\n索引内容。\n");
    }

    @Test
    public void dryRunPlansButWritesNothing() throws Exception {
        saveV2(h2Note("mysql"));
        NoteDto encrypted = note("secret", "ENCRYPTED-CIPHERTEXT");
        encrypted.encrypted = true;
        encrypted.visibility = NoteDto.VISIBILITY_PRIVATE;
        encrypted.cipherIv = "iv";
        encrypted.pwdSalt = "salt";
        saveV1(encrypted, note("legacy", "# 旧笔记\n\n还没有分片。\n"), note("all", "# 派生\n\n聚合视图。\n"));

        String before = bodyOf("mysql");
        ChunkMigrationV3.Options options = options(false);
        options.reportDir = tempDir.resolve("report");
        ChunkMigrationV3.Summary s = ChunkMigrationV3.run(notesDir(), options);
        ChunkMigrationV3.writeReports(options.reportDir, s);

        assertEquals(4, s.scanned());
        assertEquals(1, s.changed());
        assertEquals(0, s.failed());
        assertNull(s.backupDir());
        assertFalse(s.blocked());
        assertEquals(before, bodyOf("mysql"));

        assertEquals(ChunkMigrationV3.STATUS_WOULD_CHANGE, resultFor(s, "mysql").status());
        assertEquals(ChunkMigrationV3.STATUS_SKIP_ENCRYPTED, resultFor(s, "secret").status());
        assertEquals(ChunkMigrationV3.STATUS_SKIP_NOT_V2, resultFor(s, "legacy").status());
        assertEquals(ChunkMigrationV3.STATUS_SKIP_AGGREGATE, resultFor(s, "all").status());

        String plan = Files.readString(options.reportDir.resolve("chunk-v3-plan.csv"), StandardCharsets.UTF_8);
        assertTrue(plan.startsWith("key,desc,status,old_ids,new_blocks"));
        assertTrue(plan.contains("mysql,mysql 描述,would-change,2,1,1,0,0"));

        String ids = Files.readString(options.reportDir.resolve("chunk-v3-ids.csv"), StandardCharsets.UTF_8);
        assertTrue(ids.contains("ku_aaaa2222,2,survivor,ku_aaaa2222"),
                ids);
        assertTrue(ids.contains("ku_bbbb3333,5,swept,ku_aaaa2222"), ids);
    }

    @Test
    public void applyBacksUpAndSecondRunIsIdempotent() throws Exception {
        saveV2(h2Note("mysql"));
        int versionBefore = new ShardedNoteStore(notesDir()).load(notesDir().resolve("mysql")).version;
        String before = bodyOf("mysql");

        ChunkMigrationV3.Options options = options(true);
        options.reportDir = tempDir.resolve("report");
        ChunkMigrationV3.Summary s = ChunkMigrationV3.run(notesDir(), options);
        ChunkMigrationV3.writeReports(options.reportDir, s);

        assertEquals(1, s.changed());
        assertEquals(0, s.failed());
        assertNotNull(s.backupDir());
        assertTrue(s.backupDir().getFileName().toString().startsWith("notes_backup_v3_"));
        assertEquals(ChunkMigrationV3.STATUS_CHANGED, resultFor(s, "mysql").status());

        String after = bodyOf("mysql");
        assertTrue(BlockIdAssigner.preservesText(before, after));
        assertEquals(1, countOccurrences(after, "<!-- ku:"));
        assertTrue(after.contains("ku:aaaa2222"));
        assertFalse(after.contains("ku:bbbb3333"));
        assertEquals(versionBefore + 1,
                new ShardedNoteStore(notesDir()).load(notesDir().resolve("mysql")).version);
        // 备份里必须是迁移前的正文
        assertEquals(before, new ShardedNoteStore(s.backupDir()).loadBody(s.backupDir().resolve("mysql")));

        ChunkMigrationV3.Summary again = ChunkMigrationV3.run(notesDir(), options(true));
        assertEquals(0, again.changed());
        assertEquals(0, again.failed());
        assertEquals(ChunkMigrationV3.STATUS_UNCHANGED, resultFor(again, "mysql").status());
        assertEquals(after, bodyOf("mysql"));
        assertEquals(versionBefore + 1,
                new ShardedNoteStore(notesDir()).load(notesDir().resolve("mysql")).version);
    }

    @Test
    public void rollbackRestoresTheOriginalBody() throws Exception {
        saveV2(h2Note("mysql"));
        String before = bodyOf("mysql");

        ChunkMigrationV3.Summary s = ChunkMigrationV3.run(notesDir(), options(true));
        assertNotNull(s.backupDir());
        assertFalse(before.equals(bodyOf("mysql")));

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        assertTrue(ChunkMigrationV3.rollback(notesDir(), s.backupDir(),
                new PrintStream(buf, true, StandardCharsets.UTF_8)));
        assertEquals(before, bodyOf("mysql"));
    }

    @Test
    public void referencesAndBlockGrantsAreReported() throws Exception {
        String refs = "# 引用笔记\n<!-- ku:dddd4444 src=ku_bbbb3333 -->\n\n引用内容。\n";
        saveV2(h2Note("mysql"), note("refs", refs));
        new AiWriteGrants(notesDir()).grant(AiWriteGrants.KIND_BLOCK, "ku_bbbb3333", "human", "测试", 0);

        ChunkMigrationV3.Options options = options(false);
        options.reportDir = tempDir.resolve("report");
        ChunkMigrationV3.Summary s = ChunkMigrationV3.run(notesDir(), options);
        ChunkMigrationV3.writeReports(options.reportDir, s);

        assertEquals(ChunkMigrationV3.STATUS_UNCHANGED, resultFor(s, "refs").status());
        assertEquals(1, s.referencedSwept());
        assertEquals(1, s.grantedSwept());
        assertEquals(1, resultFor(s, "mysql").referencedSwept());
        assertEquals(1, resultFor(s, "mysql").grantedSwept());
        assertEquals(List.of("refs:ku_dddd4444"), s.references().get("ku_bbbb3333"));

        String ids = Files.readString(options.reportDir.resolve("chunk-v3-ids.csv"), StandardCharsets.UTF_8);
        assertTrue(ids.contains("ku_bbbb3333,5,swept,ku_aaaa2222,refs:ku_dddd4444"), ids);
    }

    @Test
    public void onlyFilterSkipsOtherNotes() {
        saveV2(h2Note("mysql"),
                note("redis", "# Redis\n<!-- ku:eeee5555 -->\n\n## 缓存\n<!-- ku:ffff6666 -->\n\n缓存内容。\n"));

        ChunkMigrationV3.Options options = options(false);
        options.only = Set.of("mysql");
        ChunkMigrationV3.Summary s = ChunkMigrationV3.run(notesDir(), options);

        assertEquals(1, s.changed());
        assertEquals(ChunkMigrationV3.STATUS_WOULD_CHANGE, resultFor(s, "mysql").status());
        assertEquals(ChunkMigrationV3.STATUS_SKIP_FILTER, resultFor(s, "redis").status());
    }

    @Test
    public void missingNotesDirIsBlocked() {
        ChunkMigrationV3.Summary s = ChunkMigrationV3.run(tempDir.resolve("missing"), options(false));

        assertTrue(s.blocked());
        assertFalse(s.problems().isEmpty());
        assertTrue(s.problems().get(0).contains("不存在"), s.problems().toString());
    }

    @Test
    public void directoryNotNamedNotesIsBlocked() throws Exception {
        Files.createDirectories(tempDir.resolve("kb"));
        ChunkMigrationV3.Summary s = ChunkMigrationV3.run(tempDir.resolve("kb"), options(false));

        assertTrue(s.blocked());
        assertTrue(s.problems().get(0).contains("必须名为 notes"), s.problems().toString());
    }

    @Test
    public void metaVersionIsNotTouchedOnDryRun() throws Exception {
        saveV2(h2Note("mysql"));
        NoteMeta before = NoteMeta.read(notesDir().resolve("mysql").resolve(NoteMeta.FILE_NAME));

        ChunkMigrationV3.run(notesDir(), options(false));

        NoteMeta after = NoteMeta.read(notesDir().resolve("mysql").resolve(NoteMeta.FILE_NAME));
        assertEquals(before.version, after.version);
    }
}