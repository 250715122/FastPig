package com.gt.kb.shard;

import com.gt.NoteDto;
import com.gt.NoteRepository;
import com.gt.kb.id.BlockIdAssigner;
import com.gt.service.NoteService;
import com.gt.storage.NoteFileStorage;
import com.gt.sync.SyncMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 迁移工具：dry-run 不落盘、正文逐字保留、加密跳过、--only 不翻转格式标记、
 * 无 ID 的笔记被拦下、回退能还原 v1。全部落在 @TempDir，不碰真实 notes。
 */
public class StorageMigrationV2Test {

    @TempDir
    Path tempDir;

    private Path notesDir() {
        return tempDir.resolve("notes");
    }

    private static NoteDto note(String key, String noteType, String body) {
        NoteDto n = new NoteDto();
        n.id = UUID.randomUUID().toString();
        n.key = key;
        n.title = key;
        n.desc = key + " 描述";
        n.bodyMd = body;
        n.noteType = noteType;
        n.createdAt = System.currentTimeMillis();
        n.updatedAt = n.createdAt;
        n.version = 1;
        return n;
    }

    private void saveViaService(NoteDto... notes) {
        try (NoteService service = new NoteService(
                new NoteRepository(tempDir.resolve("fastpig.db").toString()),
                new NoteFileStorage(tempDir.toString()))) {
            for (NoteDto n : notes) {
                service.save(n);
            }
        }
    }

    private void saveRaw(NoteDto n) {
        new NoteFileStorage(tempDir.toString()).saveToFile(n);
    }

    private static StorageMigrationV2.Options options(boolean dryRun) {
        StorageMigrationV2.Options options = new StorageMigrationV2.Options();
        options.dryRun = dryRun;
        options.out = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        return options;
    }

    private static String rawBody(Path folder) throws Exception {
        String content = Files.readString(folder.resolve("note.md"), StandardCharsets.UTF_8);
        return content.substring(NoteFileStorage.bodyOffset(content));
    }

    private static StorageMigrationV2.NoteResult resultFor(StorageMigrationV2.Summary s, String key) {
        return s.notes().stream().filter(r -> r.key().equals(key)).findFirst()
                .orElseThrow(() -> new AssertionError("缺少结果: " + key));
    }

    private static List<Path> shards(Path folder) throws Exception {
        try (Stream<Path> stream = Files.list(folder)) {
            return stream.filter(p -> p.getFileName().toString().matches("\\d{4}(-\\d+)?\\.md"))
                    .sorted().toList();
        }
    }

    @Test
    public void dryRunPlansButWritesNothing() throws Exception {
        saveViaService(
                note("mysql", NoteDto.DEFAULT_NOTE_TYPE,
                        "# 索引\n\n" + "索引内容。".repeat(50) + "\n\n# 慢查询\n\n" + "慢查询内容。".repeat(50) + "\n"),
                note("redis", NoteDto.DEFAULT_NOTE_TYPE, "# 缓存\n\n" + "缓存内容。".repeat(80) + "\n"));

        StorageMigrationV2.Summary s = StorageMigrationV2.run(notesDir(), options(true));

        assertEquals(2, s.scanned());
        assertEquals(0, s.migrated());
        assertEquals(0, s.failed());
        assertNull(s.backupDir());
        assertFalse(s.formatWritten());
        for (String key : List.of("mysql", "redis")) {
            Path folder = notesDir().resolve(key);
            assertTrue(Files.isRegularFile(folder.resolve("note.md")));
            assertFalse(Files.exists(folder.resolve(NoteMeta.FILE_NAME)));
            assertEquals(StorageMigrationV2.STATUS_DRY_RUN, resultFor(s, key).status());
            assertTrue(resultFor(s, key).shards() >= 1);
        }
        assertFalse(Files.exists(StorageFormat.formatFile(notesDir())));
    }

    @Test
    public void migratesByteExactAndWritesFormatLast() throws Exception {
        saveViaService(
                note("mysql", NoteDto.DEFAULT_NOTE_TYPE,
                        "# 索引\n\n" + "索引内容。".repeat(200) + "\n\n# 慢查询\n\n" + "慢查询内容。".repeat(200) + "\n"),
                note("spark", NoteDto.DEFAULT_NOTE_TYPE, "# 调度\n\n" + "调度内容。".repeat(160) + "\n"));
        Map<String, String> before = Map.of(
                "mysql", rawBody(notesDir().resolve("mysql")),
                "spark", rawBody(notesDir().resolve("spark")));

        StorageMigrationV2.Summary s = StorageMigrationV2.run(notesDir(), options(false));

        assertEquals(2, s.migrated());
        assertEquals(0, s.failed());
        assertTrue(s.formatWritten());
        assertEquals(StorageFormat.V2, StorageFormat.read(notesDir()));
        assertNotNull(s.backupDir());
        assertTrue(s.backupDir().getFileName().toString().startsWith("notes_backup_v1_"));

        ShardedNoteStore store = new ShardedNoteStore(notesDir());
        for (String key : List.of("mysql", "spark")) {
            Path folder = notesDir().resolve(key);
            assertFalse(Files.exists(folder.resolve("note.md")));
            assertTrue(Files.isRegularFile(folder.resolve(NoteMeta.FILE_NAME)));
            assertEquals(before.get(key), store.loadBody(folder));
            assertFalse(shards(folder).isEmpty());
            NoteMeta meta = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME));
            assertEquals(ShardPolicy.SIZE, meta.shardPolicy);
            assertEquals(shards(folder).size(), meta.shards.size());
            // 备份里必须还有迁移前的 v1 文件
            Path backedUp = s.backupDir().resolve(key).resolve("note.md");
            assertTrue(Files.isRegularFile(backedUp));
            assertEquals(before.get(key), rawBody(s.backupDir().resolve(key)));
        }
        assertEquals(StorageMigrationV2.STATUS_MIGRATED, resultFor(s, "mysql").status());
    }

    @Test
    public void encryptedNoteIsSkippedButDoesNotBlockFormatFlag() throws Exception {
        saveViaService(note("mysql", NoteDto.DEFAULT_NOTE_TYPE,
                "# 索引\n\n" + "索引内容。".repeat(100) + "\n"));
        NoteDto secret = note("secret", NoteDto.DEFAULT_NOTE_TYPE, "ENCRYPTED-CIPHERTEXT");
        secret.encrypted = true;
        secret.visibility = NoteDto.VISIBILITY_PRIVATE;
        secret.cipherIv = "iv";
        secret.pwdSalt = "salt";
        saveRaw(secret);

        StorageMigrationV2.Summary s = StorageMigrationV2.run(notesDir(), options(false));

        assertEquals(1, s.encrypted());
        assertEquals(1, s.migrated());
        assertEquals(0, s.failed());
        assertTrue(s.formatWritten());
        assertTrue(Files.isRegularFile(notesDir().resolve("secret").resolve("note.md")));
        assertFalse(Files.exists(notesDir().resolve("secret").resolve(NoteMeta.FILE_NAME)));
        assertEquals(StorageMigrationV2.STATUS_SKIP_ENCRYPTED, resultFor(s, "secret").status());
    }

    @Test
    public void onlyMigratesSelectedNotesAndLeavesFormatFlagAlone() throws Exception {
        saveViaService(
                note("mysql", NoteDto.DEFAULT_NOTE_TYPE, "# 索引\n\n" + "索引内容。".repeat(100) + "\n"),
                note("redis", NoteDto.DEFAULT_NOTE_TYPE, "# 缓存\n\n" + "缓存内容。".repeat(100) + "\n"));

        StorageMigrationV2.Options options = options(false);
        options.only = Set.of("mysql");
        StorageMigrationV2.Summary s = StorageMigrationV2.run(notesDir(), options);

        assertEquals(1, s.migrated());
        assertEquals(1, s.filtered());
        assertFalse(s.formatWritten());
        assertFalse(Files.exists(StorageFormat.formatFile(notesDir())));
        assertTrue(Files.isRegularFile(notesDir().resolve("mysql").resolve(NoteMeta.FILE_NAME)));
        assertFalse(Files.exists(notesDir().resolve("mysql").resolve("note.md")));
        assertTrue(Files.isRegularFile(notesDir().resolve("redis").resolve("note.md")));
        assertFalse(Files.exists(notesDir().resolve("redis").resolve(NoteMeta.FILE_NAME)));
    }

    @Test
    public void noteWithoutBlockIdsIsReportedAndLeftUntouched() throws Exception {
        saveRaw(note("raw-id-missing", NoteDto.DEFAULT_NOTE_TYPE,
                "# 标题\n\n这里没有任何块 ID。\n"));

        StorageMigrationV2.Options options = options(false);
        options.assignIds = false;
        StorageMigrationV2.Summary s = StorageMigrationV2.run(notesDir(), options);

        assertEquals(0, s.migrated());
        assertEquals(1, s.failed());
        assertEquals(0, s.idsAssigned());
        assertFalse(s.formatWritten());
        assertTrue(Files.isRegularFile(notesDir().resolve("raw-id-missing").resolve("note.md")));
        assertFalse(Files.exists(notesDir().resolve("raw-id-missing").resolve(NoteMeta.FILE_NAME)));
        assertTrue(resultFor(s, "raw-id-missing").detail().contains("无 ID"));
        assertEquals(3, StorageMigrationV2.exitCode(s));
    }

    @Test
    public void missingIdsAreAssignedInMemoryBeforeMigration() throws Exception {
        String body = "前言没有标题。\n\n# 正文章节\n\n正文内容。\n";
        saveRaw(note("legacy", NoteDto.DEFAULT_NOTE_TYPE, body));

        StorageMigrationV2.Summary s = StorageMigrationV2.run(notesDir(), options(false));

        assertEquals(1, s.migrated());
        assertEquals(0, s.failed());
        assertEquals(2, s.idsAssigned());
        Path folder = notesDir().resolve("legacy");
        assertFalse(Files.exists(folder.resolve("note.md")));
        String migrated = new ShardedNoteStore(notesDir()).loadBody(folder);
        assertEquals(2, migrated.split("<!-- ku:", -1).length - 1);
        // 补 ID 只增注释行，正文其余部分逐字不变
        assertTrue(BlockIdAssigner.preservesText(body, migrated));
        // 备份里仍是无 ID 的原始版本
        String backedUp = Files.readString(s.backupDir().resolve("legacy").resolve("note.md"),
                StandardCharsets.UTF_8);
        assertTrue(backedUp.endsWith(body));
    }

    @Test
    public void crlfAndMixedLineEndingsRoundTripByteExact() throws Exception {
        String body = "# 标题\r\n<!-- ku:cccc2222 -->\r\n\r\n内容一。\n\n# 第二节\r<!-- ku:aaaa2222 -->\r内容二。\n";
        saveRaw(note("crlf", NoteDto.DEFAULT_NOTE_TYPE, body));
        assertEquals(body, rawBody(notesDir().resolve("crlf")));

        StorageMigrationV2.Summary s = StorageMigrationV2.run(notesDir(), options(false));

        assertEquals(1, s.migrated());
        assertEquals(0, s.failed());
        assertEquals(0, s.idsAssigned());
        Path folder = notesDir().resolve("crlf");
        assertEquals(body, new ShardedNoteStore(notesDir()).loadBody(folder));
        StringBuilder joined = new StringBuilder();
        for (Path shard : shards(folder)) {
            joined.append(Files.readString(shard, StandardCharsets.UTF_8));
        }
        assertEquals(body, joined.toString());
        assertTrue(joined.toString().contains("\r\n"));
    }

    @Test
    public void logNotesUseYearPolicy() throws Exception {
        String body = "# 2024 年总结\n<!-- ku:aaaa2222 -->\n\n2024 的内容。\n\n"
                + "# 2025 年总结\n<!-- ku:bbbb2222 -->\n\n2025 的内容。\n";
        saveRaw(note("worklog", NoteDto.TYPE_LOG, body));

        StorageMigrationV2.Summary s = StorageMigrationV2.run(notesDir(), options(false));

        assertEquals(1, s.migrated());
        assertEquals(0, s.failed());
        Path folder = notesDir().resolve("worklog");
        NoteMeta meta = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME));
        assertEquals(ShardPolicy.YEAR, meta.shardPolicy);
        assertEquals(List.of("2024", "2025"), meta.shards);
        ShardedNoteStore store = new ShardedNoteStore(notesDir());
        assertEquals(body, store.loadBody(folder));
        assertEquals(store.loadView(folder, "2024") + store.loadView(folder, "2025"), body);
    }

    @Test
    public void unsyncedLocalChangeBlocksMigrationUntilOverridden() throws Exception {
        saveViaService(note("mysql", NoteDto.DEFAULT_NOTE_TYPE,
                "# 索引\n\n" + "索引内容。".repeat(100) + "\n"));
        SyncMetadata syncMeta = new SyncMetadata();
        syncMeta.updateFile("mysql", 1L, 1L, "stale");
        syncMeta.save(notesDir());

        StorageMigrationV2.Summary blocked = StorageMigrationV2.run(notesDir(), options(false));
        assertTrue(blocked.blocked());
        assertEquals(0, blocked.migrated());
        assertNull(blocked.backupDir());
        assertTrue(Files.isRegularFile(notesDir().resolve("mysql").resolve("note.md")));
        assertTrue(blocked.problems().stream().anyMatch(p -> p.contains("未同步")));
        assertEquals(1, StorageMigrationV2.exitCode(blocked));

        StorageMigrationV2.Options forced = options(false);
        forced.allowUnsynced = true;
        StorageMigrationV2.Summary migrated = StorageMigrationV2.run(notesDir(), forced);
        assertEquals(1, migrated.migrated());
        assertEquals(0, migrated.failed());
    }

    @Test
    public void rollbackRestoresOriginalNoteAndKeepsNewFolders() throws Exception {
        saveViaService(
                note("mysql", NoteDto.DEFAULT_NOTE_TYPE, "# 索引\n\n" + "索引内容。".repeat(100) + "\n"),
                note("redis", NoteDto.DEFAULT_NOTE_TYPE, "# 缓存\n\n" + "缓存内容。".repeat(100) + "\n"));
        String mysqlBody = rawBody(notesDir().resolve("mysql"));
        StorageMigrationV2.Summary s = StorageMigrationV2.run(notesDir(), options(false));
        assertTrue(s.formatWritten());

        Path extra = notesDir().resolve("after-migration");
        Files.createDirectories(extra);
        Files.writeString(extra.resolve("note.md"), "---\nid: \"x\"\n---\n\n新目录\n", StandardCharsets.UTF_8);

        assertTrue(StorageMigrationV2.rollback(notesDir(), s.backupDir(),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8)));

        Path folder = notesDir().resolve("mysql");
        assertTrue(Files.isRegularFile(folder.resolve("note.md")));
        assertEquals(mysqlBody, rawBody(folder));
        assertFalse(Files.exists(folder.resolve(NoteMeta.FILE_NAME)));
        assertFalse(Files.exists(folder.resolve(ShardManifest.FILE_NAME)));
        assertTrue(shards(folder).isEmpty());
        assertFalse(Files.exists(StorageFormat.formatFile(notesDir())));
        assertTrue(Files.isRegularFile(extra.resolve("note.md")));

        try (NoteService service = new NoteService(
                new NoteRepository(tempDir.resolve("fastpig.db").toString()),
                new NoteFileStorage(tempDir.toString()))) {
            NoteDto restored = service.loadByKey("mysql");
            assertNotNull(restored);
            assertEquals(mysqlBody.strip(), restored.bodyMd.strip());
        }
    }
}