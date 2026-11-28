package com.gt.kb.shard;

import com.gt.NoteDto;
import com.gt.kb.chunk.ChunkProfile;
import com.gt.kb.chunk.DefaultChunker;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.repo.BlockLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分片保存算法的核心约束：拼回逐字一致、单片不超上限、只重写变化的分片、
 * 按年切分不丢前导内容、墓碑只在块消失时出现。全部落在 @TempDir。
 */
public class ShardSaveAlgorithmTest {

    @TempDir
    Path tempDir;

    private static final int CAP = 60 * 1024;

    private Path notesDir() throws IOException {
        Path dir = tempDir.resolve("notes");
        Files.createDirectories(dir);
        return dir;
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

    private static String block(String title, String id, int chars) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(title).append('\n');
        sb.append("<!-- ku:").append(id).append(" -->\n\n");
        for (int i = 0; i < chars / 40; i++) {
            sb.append("这是正文内容，用来把分片撑大。ABCDEFGHIJ0123456789\n");
        }
        sb.append('\n');
        return sb.toString();
    }

    /** 合法的块 ID：8 位 base32（去掉 0/1/8/9）。 */
    private static String id(int i) {
        final String alphabet = "abcdefghjkmnpqrstuvwxyz234567";
        char a = alphabet.charAt(i % alphabet.length());
        char b = alphabet.charAt((i / alphabet.length()) % alphabet.length());
        return "" + a + b + a + b + "2222";
    }

    private static List<Path> shardFiles(Path folder) throws IOException {
        try (Stream<Path> s = Files.list(folder)) {
            return s.filter(p -> p.getFileName().toString().matches("\\d{4}(-\\d+)?\\.md"))
                    .sorted()
                    .toList();
        }
    }

    private static String concatShards(Path folder, List<String> names) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String name : names) {
            sb.append(Files.readString(folder.resolve(name + ".md"), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    @Test
    public void roundTripSplitsAndReassemblesByteForByte() throws IOException {
        Path dir = notesDir();
        Path folder = dir.resolve("demo");
        StringBuilder body = new StringBuilder();
        body.append("开头散文。\n\n");
        char[] ids = {'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'j', 'k', 'm', 'n',
                'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z'};
        for (int i = 0; i < 24; i++) {
            String id = "" + ids[i % ids.length] + ids[i % ids.length] + ids[i % ids.length]
                    + ids[i % ids.length] + "2222";
            body.append(block("块" + i, id, 4000));
        }
        NoteDto note = note("demo", "知识", body.toString());

        ShardedNoteStore store = new ShardedNoteStore(dir);
        store.save(note, folder);

        assertFalse(Files.exists(folder.resolve("note.md")), "v2 保存后不应留下 note.md");
        List<Path> files = shardFiles(folder);
        assertTrue(files.size() >= 2, "96KB 正文应拆成至少两个分片");
        for (Path file : files) {
            assertTrue(Files.size(file) <= CAP, "分片超过上限: " + file);
        }
        NoteMeta meta = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME));
        assertEquals(ShardPolicy.SIZE, meta.shardPolicy);
        assertEquals(files.size(), meta.shards.size());
        assertEquals(body.toString(), concatShards(folder, meta.shards));

        NoteDto loaded = store.load(folder);
        assertEquals(body.toString(), loaded.bodyMd);
        assertEquals("demo", loaded.key);
        assertEquals(note.id, loaded.id);
    }

    @Test
    public void secondSaveRewritesOnlyChangedShard() throws IOException {
        Path dir = notesDir();
        Path folder = dir.resolve("demo");
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            body.append(block("块" + i, id(i), 4000));
        }
        NoteDto note = note("demo", "知识", body.toString());
        ShardedNoteStore store = new ShardedNoteStore(dir);
        store.save(note, folder);

        NoteMeta meta = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME));
        assertTrue(meta.shards.size() >= 2);
        String first = meta.shards.get(0);
        String last = meta.shards.get(meta.shards.size() - 1);
        Path firstFile = folder.resolve(first + ".md");
        Path lastFile = folder.resolve(last + ".md");
        byte[] firstBefore = Files.readAllBytes(firstFile);
        byte[] lastBefore = Files.readAllBytes(lastFile);
        FileTime firstMtime = Files.getLastModifiedTime(firstFile);

        note.bodyMd = note.bodyMd + "追加一行。\n";
        note.version = 2;
        store.save(note, folder);

        assertEquals(meta.shards.size(), NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME)).shards.size());
        assertTrue(java.util.Arrays.equals(firstBefore, Files.readAllBytes(firstFile)), "首片不应被重写");
        assertEquals(firstMtime, Files.getLastModifiedTime(firstFile), "首片 mtime 不应变化");
        assertFalse(java.util.Arrays.equals(lastBefore, Files.readAllBytes(lastFile)), "末片应被重写");
    }

    @Test
    public void twoSizeShardsGetFourDigitNames() {
        String body = "# 甲\n<!-- ku:aaaa2222 -->\n\n" + "甲内容。".repeat(3000)
                + "\n\n# 乙\n<!-- ku:bbbb3333 -->\n\n" + "乙内容。".repeat(3000) + "\n";

        ShardPlanner.Plan plan = ShardPlanner.plan("demo", "描述", "知识", null, body,
                ShardPolicy.SIZE, List.of(), Map.of(), CAP, 200);

        assertEquals(2, plan.shards().size());
        for (ShardPlanner.PlannedShard shard : plan.shards()) {
            assertTrue(shard.name().matches("\\d{4}"), "size 分片名必须是 4 位数字: " + shard.name());
        }
        StringBuilder joined = new StringBuilder();
        for (ShardPlanner.PlannedShard shard : plan.shards()) {
            joined.append(shard.text());
        }
        assertEquals(body, joined.toString());
    }

    @Test
    public void oversizedWholeDocLogIsHardSplit() throws IOException {
        Path dir = notesDir();
        Path folder = dir.resolve("log");
        StringBuilder body = new StringBuilder("# 工作日志\n<!-- ku:aaaa2222 -->\n\n");
        for (int i = 0; i < 4000; i++) {
            body.append("第").append(i).append("行：普通日志内容，不写年份，不触发按年切分。\n");
        }
        NoteDto note = note("log", "日志", body.toString());

        ShardedNoteStore store = new ShardedNoteStore(dir);
        store.save(note, folder);

        NoteMeta meta = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME));
        assertEquals(ShardPolicy.YEAR, meta.shardPolicy);
        List<Path> files = shardFiles(folder);
        assertTrue(files.size() >= 3, "整篇一个知识块的日志也必须被硬切开: " + files.size());
        for (Path file : files) {
            assertTrue(Files.size(file) <= CAP, "日志分片超过上限: " + file + " size=" + Files.size(file));
        }
        assertEquals(body.toString(), concatShards(folder, meta.shards));
        assertEquals(body.toString(), store.load(folder).bodyMd);
    }

    @Test
    public void yearPolicyKeepsLeadingContentAndView() throws IOException {
        Path dir = notesDir();
        Path folder = dir.resolve("log");
        String body = "# 年度日志\n<!-- ku:aaaa2222 -->\n前言\n"
                + "## 2024 年\n2024-01-01 记录\n"
                + "## 2025 年\n2025-01-01 记录\n";
        NoteDto note = note("log", "日志", body);
        ShardedNoteStore store = new ShardedNoteStore(dir);
        store.save(note, folder);

        NoteMeta meta = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME));
        assertEquals(List.of("2024", "2025"), meta.shards);
        assertEquals(body, concatShards(folder, meta.shards));

        String view2024 = store.loadView(folder, "2024");
        String view2025 = store.loadView(folder, "2025");
        assertTrue(view2024.startsWith("# 年度日志"), "第一个年份标题之前的内容不能丢");
        assertEquals(body, view2024 + view2025);
        assertEquals(body, store.loadView(folder, "all"));

        store.saveView(folder, "2025", "2025-01-01 记录\n2025-02-02 新增\n");
        String merged = store.loadBody(folder);
        assertTrue(merged.startsWith(view2024));
        assertTrue(merged.endsWith("2025-02-02 新增\n"));
    }

    @Test
    public void tombstonesTrackRemovedBlocks() throws IOException {
        Path dir = notesDir();
        Path folder = dir.resolve("demo");
        ShardedNoteStore store = new ShardedNoteStore(dir);
        String both = "# 甲\n<!-- ku:aaaa2222 -->\n\n甲正文。\n\n# 乙\n<!-- ku:bbbb3333 -->\n\n乙正文。\n";
        NoteDto note = note("demo", "知识", both);
        store.save(note, folder);
        assertTrue(NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME)).deletedBlocks.isEmpty());

        note.bodyMd = "# 甲\n<!-- ku:aaaa2222 -->\n\n甲正文。\n";
        note.version = 2;
        store.save(note, folder);
        List<String> tombstones = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME)).deletedBlocks;
        assertEquals(1, tombstones.size());
        assertTrue(tombstones.get(0).startsWith("ku_bbbb3333@"), tombstones.toString());

        note.bodyMd = both;
        note.version = 3;
        store.save(note, folder);
        assertTrue(NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME)).deletedBlocks.isEmpty(),
                "块重新出现后墓碑应被摘掉");
    }

    @Test
    public void locateFindsShardEvenWithoutManifest() throws IOException {
        Path dir = notesDir();
        Path folder = dir.resolve("demo");
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            body.append(block("块" + i, id(i), 6000));
        }
        NoteDto note = note("demo", "知识", body.toString());
        ShardedNoteStore store = new ShardedNoteStore(dir);
        store.save(note, folder);

        List<KnowledgeBlock> blocks = new DefaultChunker().chunk("demo", note.desc, body.toString(),
                ChunkProfile.forNote(note.noteType, note.layer));
        KnowledgeBlock last = blocks.get(blocks.size() - 1);
        BlockLocation withManifest = store.locate(folder, last.id()).orElseThrow();
        assertNotNull(withManifest.file());
        assertEquals(last.startLine(), withManifest.startLine());
        assertEquals(last.endLine(), withManifest.endLine());
        assertTrue(withManifest.file().getFileName().toString().matches("\\d{4}(-\\d+)?\\.md"));

        Files.delete(folder.resolve(ShardManifest.FILE_NAME));
        BlockLocation without = store.locate(folder, last.id()).orElseThrow();
        assertEquals(withManifest.file(), without.file(), "manifest 丢失后仍应按实际分片行数定位");
        assertEquals(withManifest.startLine(), without.startLine());
    }

    @Test
    public void countBodyLinesMatchesShardBoundaries() {
        assertEquals(0, ShardedNoteStore.countBodyLines(""));
        assertEquals(1, ShardedNoteStore.countBodyLines("没有换行"));
        assertEquals(2, ShardedNoteStore.countBodyLines("a\nb\n"));
        assertEquals(2, ShardedNoteStore.countBodyLines("a\nb"));
    }
}