package com.gt.kb.shard;

import com.gt.NoteDto;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.repo.BlockCatalog;
import com.gt.kb.repo.BlockLocation;
import com.gt.kb.repo.SingleFileBlockRepository;
import com.gt.storage.NoteFileStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 存储路由：整库格式标记 + 单篇 _meta.yaml 决定走 v1 还是 v2，
 * 以及块仓库在 v2 下的定位与正文写回。全部落在 @TempDir。
 */
public class ShardedStorageRoutingTest {

    @TempDir
    Path tempDir;

    private NoteFileStorage storage;
    private BlockCatalog catalog;
    private SingleFileBlockRepository repo;

    @BeforeEach
    public void setUp() {
        storage = new NoteFileStorage(tempDir.toString());
        catalog = new BlockCatalog(tempDir.resolve("kb.db").toString());
        repo = new SingleFileBlockRepository(storage, catalog);
    }

    @AfterEach
    public void tearDown() {
        catalog.close();
    }

    private static NoteDto note(String key, String body) {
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

    @Test
    public void newNoteUsesShardsAfterFormatFlag() throws IOException {
        Files.createDirectories(storage.getNotesDir().resolve(StorageFormat.KB_DIR));
        StorageFormat.writeV2(storage.getNotesDir());

        NoteDto note = note("demo", "# 甲\n<!-- ku:aaaa2222 -->\n\n正文一。\n");
        storage.saveToFile(note);
        Path folder = storage.getNoteFolderPath(note);

        assertTrue(ShardedNoteStore.isSharded(folder));
        assertFalse(Files.exists(folder.resolve("note.md")));
        assertEquals(note.bodyMd, storage.loadFromFile(folder).bodyMd);
        assertEquals(note.id, storage.loadById(note.id).id);
        assertEquals(1, storage.scanAllNotes().size());
    }

    @Test
    public void existingV1NoteStaysV1() throws IOException {
        NoteDto note = note("old", "# 旧笔记\n\n正文。\n");
        storage.saveToFile(note);
        StorageFormat.writeV2(storage.getNotesDir());

        NoteDto loaded = storage.loadFromFile(storage.getNoteFolderPath(note));
        loaded.bodyMd = loaded.bodyMd + "\n追加。\n";
        storage.saveToFile(loaded);

        Path folder = storage.getNoteFolderPath(note);
        assertTrue(Files.isRegularFile(folder.resolve("note.md")), "已有 v1 笔记在迁移前应保持单文件");
        assertFalse(ShardedNoteStore.isSharded(folder));
        // 新笔记同一时刻走 v2，两者可以在同一库内混存
        NoteDto fresh = note("fresh", "# 新笔记\n\n正文。\n");
        storage.saveToFile(fresh);
        assertTrue(ShardedNoteStore.isSharded(storage.getNoteFolderPath(fresh)));
    }

    @Test
    public void encryptedNoteStaysV1() throws IOException {
        StorageFormat.writeV2(storage.getNotesDir());
        NoteDto note = note("secret", "ENCRYPTED-BLOB");
        note.encrypted = true;
        note.visibility = NoteDto.VISIBILITY_PRIVATE;
        storage.saveToFile(note);
        Path folder = storage.getNoteFolderPath(note);

        assertFalse(ShardedNoteStore.isSharded(folder));
        assertTrue(Files.isRegularFile(folder.resolve("note.md")));
        NoteDto loaded = storage.loadFromFile(folder);
        assertTrue(loaded.encrypted);
        assertEquals("ENCRYPTED-BLOB", loaded.bodyMd);
    }

    @Test
    public void repositoryLocatesAndWritesBodyAcrossShards() throws IOException {
        StorageFormat.writeV2(storage.getNotesDir());
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            body.append("# 块").append(i).append('\n');
            body.append("<!-- ku:aaaa").append(idSuffix(i)).append(" -->\n\n");
            for (int j = 0; j < 150; j++) {
                body.append("正文行，用来把分片撑过上限。ABCDEFGHIJ0123456789\n");
            }
            body.append('\n');
        }
        NoteDto note = note("demo", body.toString());
        storage.saveToFile(note);
        repo.refreshNote("demo");

        List<String> shardTexts = storage.getShardStore().shardTexts(storage.getNoteFolderPath(note));
        assertNotNull(shardTexts);
        assertTrue(shardTexts.size() > 1, "16 块大正文应切成多片");
        assertEquals(note.bodyMd, String.join("", shardTexts));

        List<KnowledgeBlock> blocks = repo.listBlocks("demo");
        assertEquals(16, blocks.size());
        KnowledgeBlock last = blocks.get(blocks.size() - 1);
        BlockLocation loc = repo.locate(last.id()).orElseThrow();
        assertTrue(loc.file().getFileName().toString().matches("\\d{4}(-\\d+)?\\.md"),
                "v2 下应定位到分片文件: " + loc.file());
        assertEquals(last.startLine(), loc.startLine());
        assertEquals(last.endLine(), loc.endLine());

        String edited = body.toString() + "追加一行。\n";
        repo.saveNoteText("demo", edited);
        assertEquals(edited, storage.loadFromFile(storage.getNoteFolderPath(note)).bodyMd);
        assertEquals(16, catalog.listNote("demo").size());
    }

    @Test
    public void previewRangePicksShardUnderCaret() {
        String fullMd = "demo 演示\n第一块\n内容一\n第二块\n内容二\n";
        List<String> shards = List.of("第一块\n内容一\n", "第二块\n内容二\n");

        int[] range = ShardedNoteStore.previewRange(fullMd, fullMd.indexOf("内容二"), shards);
        assertNotNull(range);
        assertEquals("第二块\n内容二\n", fullMd.substring(range[0], range[1]));

        int[] first = ShardedNoteStore.previewRange(fullMd, fullMd.indexOf("内容一"), shards);
        assertNotNull(first);
        assertEquals("第一块\n内容一\n", fullMd.substring(first[0], first[1]));

        // 光标还在首行时没有正文行可对齐
        assertNull(ShardedNoteStore.previewRange(fullMd, 0, shards));
        // 编辑区与磁盘分片对不上（有未落盘的修改）就交回 H1 分节
        assertNull(ShardedNoteStore.previewRange(fullMd + "多出来一行\n", fullMd.indexOf("内容二"), shards));
    }

    @Test
    public void previewRangeHandlesLeadingBlankLine() {
        // 分片开头是空行时，首行「key desc」会把那个换行吃掉，偏移要减 1
        List<String> shards = List.of("\n第一块\n内容一\n", "第二块\n内容二\n");
        String fullMd = "demo 演示\n第一块\n内容一\n第二块\n内容二\n";

        int[] range = ShardedNoteStore.previewRange(fullMd, fullMd.indexOf("内容二"), shards);
        assertNotNull(range);
        assertEquals("第二块\n内容二\n", fullMd.substring(range[0], range[1]));
    }

    private static String idSuffix(int i) {
        final String alphabet = "abcdefghjkmnpqrstuvwxyz234567";
        char a = alphabet.charAt(i % alphabet.length());
        char b = alphabet.charAt((i / alphabet.length()) % alphabet.length());
        return "" + a + b + "22";
    }

    @Test
    public void assetsCleanupUsesWholeBody() throws IOException {
        StorageFormat.writeV2(storage.getNotesDir());
        Path folder = storage.getNoteFolderPath(note("demo", ""));
        Files.createDirectories(folder.resolve("assets"));
        Path image = folder.resolve("assets").resolve("keep.png");
        Files.write(image, new byte[]{1, 2, 3});
        Path stale = folder.resolve("assets").resolve("stale.png");
        Files.write(stale, new byte[]{4, 5, 6});

        NoteDto note = note("demo", "# 图\n\n![图](assets/keep.png)\n");
        storage.saveToFile(note);
        assertTrue(Files.exists(image));
        assertFalse(Files.exists(stale), "未被正文引用的图片应被清理");

        note.bodyMd = "# 图\n\n没有图片了。\n";
        storage.saveToFile(note);
        assertFalse(Files.exists(image));
    }
}