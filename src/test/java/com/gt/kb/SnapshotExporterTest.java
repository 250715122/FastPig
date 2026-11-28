package com.gt.kb;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.gt.NoteDto;
import com.gt.kb.SnapshotExporter.Counts;
import com.gt.kb.SnapshotExporter.ExportBlock;
import com.gt.kb.SnapshotExporter.ExportNote;
import com.gt.kb.SnapshotExporter.Result;
import com.gt.storage.NoteFileStorage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 知识快照导出：笔记全用内存里的 NoteDto 造，只往 @TempDir 写，不碰 fastpig.db 与 vector_index。
 */
class SnapshotExporterTest {

    @TempDir
    Path tempDir;

    /** 三个知识块：普通、已废弃、敏感。ID 只能是 a-z2-7 八个字符，且紧跟标题才会成为该块的 ID。 */
    private static final String THREE_BLOCKS = """
            # 部署地址
            <!-- ku:aaaaeeee -->

            网关监听在 10.0.0.1 的 8080 端口，改完配置要重启进程，重启前确认没有正在跑的备份。

            ## 已下线的入口
            <!-- ku:cccc4444 status=deprecated -->

            老入口 10.0.0.7 上个月已经拆掉了，脚本里还写着这个地址的都要改掉，否则会一直重试。

            ## 数据库口令
            <!-- ku:dddd5555 sensitivity=secret -->

            生产库口令是 zkchk7719，不要外传，也不要顺手写进脚本注释里。
            """;

    private static NoteDto ai(String key, String domain, String topic, String body) {
        NoteDto n = new NoteDto();
        n.key = key;
        n.title = key;
        n.desc = "MySQL 运维速查";
        n.domain = domain;
        n.topic = topic;
        n.noteType = NoteDto.DEFAULT_NOTE_TYPE;
        n.layer = NoteDto.LAYER_CURATED;
        n.visibility = NoteDto.VISIBILITY_AI;
        n.bodyMd = body;
        n.updatedAt = 1700000000000L;
        return n;
    }

    private Path out() {
        return tempDir.resolve("snapshot");
    }

    @Test
    @DisplayName("只有对 AI 开放可见性的笔记进快照，跳过原因分开计数")
    void onlyAiVisibleNotesAreSelected() {
        NoteDto human = ai("redis", "技术", "Redis", THREE_BLOCKS);
        human.visibility = NoteDto.VISIBILITY_HUMAN;
        NoteDto personalAi = ai("diary", "个人", "随手记", THREE_BLOCKS);   // front matter 写着 ai 也不给
        NoteDto priv = ai("vault", "技术", "MySQL", THREE_BLOCKS);
        priv.visibility = NoteDto.VISIBILITY_PRIVATE;
        NoteDto encrypted = ai("cipher", "技术", "MySQL", THREE_BLOCKS);
        encrypted.encrypted = true;
        NoteDto deleted = ai("gone", "技术", "MySQL", THREE_BLOCKS);
        deleted.deleted = true;
        NoteDto keyless = ai("", "技术", "MySQL", THREE_BLOCKS);

        Result r = SnapshotExporter.select(List.of(ai("mysql", "技术", "MySQL", THREE_BLOCKS),
                human, personalAi, priv, encrypted, deleted, keyless));

        assertEquals(List.of("mysql"), r.notes().stream().map(ExportNote::key).toList());
        Counts c = r.counts();
        assertEquals(6, c.scanned(), "无 key 的笔记不该算进扫描数");
        assertEquals(1, c.skipDeleted());
        assertEquals(1, c.skipEncrypted());
        assertEquals(3, c.skipVisibility(), "人用、私密、个人类三篇都该挡在可见性这一关");
    }

    @Test
    @DisplayName("废弃块与敏感块既不进块清单，也不混进分类正文")
    void restrictedAndSecretBlocksLeaveTheSnapshot() {
        Result r = SnapshotExporter.select(List.of(ai("mysql", "技术", "MySQL", THREE_BLOCKS)));
        ExportNote note = r.notes().get(0);

        // 笔记名文档不占一行，剩下只有那个普通块
        assertEquals(List.of("ku_aaaaeeee"), note.blocks().stream().map(ExportBlock::blockId).toList());
        assertEquals(1, r.counts().dropRestrictedBlocks());
        assertEquals(1, r.counts().secretMarks());
        assertEquals(1, r.counts().exportedBlocks());

        assertTrue(note.body().contains("10.*.*.*"), note.body());
        assertFalse(note.body().contains("10.0.0.1"), "内网地址该打码后再进快照: " + note.body());
        assertFalse(note.body().contains("10.0.0.7"), "废弃块借着全文回源混进了快照");
        assertFalse(note.body().contains("zkchk7719"), "敏感块借着全文回源混进了快照");
    }

    @Test
    @DisplayName("一篇笔记的块全被剔掉时整篇不进快照，留一个空文件比不留更误导人")
    void noteWithNothingLeftToGiveIsSkipped() {
        String onlyDeprecated = """
                # 已下线的入口
                <!-- ku:cccc4444 status=deprecated -->

                老入口 10.0.0.7 上个月已经拆掉了，脚本里还写着这个地址的都要改掉。
                """;
        Result r = SnapshotExporter.select(List.of(ai("mysql", "技术", "MySQL", onlyDeprecated)));

        assertTrue(r.notes().isEmpty(), r.toString());
        assertEquals(1, r.counts().skipNoBlocks());
        assertEquals(1, r.counts().dropRestrictedBlocks());
    }

    @Test
    @DisplayName("high 块不进快照：它留在索引里给人搜，但快照是给 AI 的")
    void highBlocksLeaveTheSnapshot() {
        String body = """
                # 部署地址
                <!-- ku:aaaaeeee -->

                网关监听在 10.0.0.1 的 8080 端口，改完配置要重启进程。

                ## 值班账号
                <!-- ku:bbbbffff sensitivity=high -->

                值班口令 hunter7 只给值班人，别写进脚本注释里。
                """;
        Result r = SnapshotExporter.select(List.of(ai("mysql", "技术", "MySQL", body)));
        ExportNote note = r.notes().get(0);

        assertEquals(List.of("ku_aaaaeeee"), note.blocks().stream().map(ExportBlock::blockId).toList());
        assertEquals(1, r.counts().dropHighBlocks());
        assertEquals(1, r.counts().exportedBlocks());
        assertFalse(note.body().contains("hunter7"), note.body());
        assertTrue(note.body().contains("10.*.*.*"), note.body());
    }

    @Test
    @DisplayName("一篇笔记只剩 high 块时整篇不进快照，计数落在 high 而不是敏感标记上")
    void noteWithOnlyHighBlocksIsSkipped() {
        String body = """
                # 值班账号
                <!-- ku:bbbbffff sensitivity=high -->

                值班口令 hunter7 只给值班人，别写进脚本注释里。
                """;
        Result r = SnapshotExporter.select(List.of(ai("mysql", "技术", "MySQL", body)));

        assertTrue(r.notes().isEmpty(), r.toString());
        assertEquals(1, r.counts().skipNoBlocks());
        assertEquals(1, r.counts().dropHighBlocks());
        assertEquals(0, r.counts().secretMarks());
    }

    @Test
    @DisplayName("三个产物都落在导出目录，清单里能读回口径与计数")
    void writesManifestBlocksAndTopicFiles() throws IOException {
        Result r = SnapshotExporter.select(List.of(
                ai("mysql", "技术", "MySQL", THREE_BLOCKS),
                ai("kafka", "技术", "Kafka", """
                        # 分区扩容
                        <!-- ku:eeee6666 -->

                        先加 broker 再做 reassign，限流到 50MB，观察一天再动下一批。
                        """)));
        assertEquals(0, SnapshotExporter.write(out(), tempDir, r));

        String jsonl = Files.readString(out().resolve(SnapshotExporter.BLOCKS), StandardCharsets.UTF_8);
        List<JsonObject> rows = jsonl.lines().filter(s -> !s.isBlank()).map(JsonParser::parseString)
                .map(JsonObject.class::cast).toList();
        assertEquals(2, rows.size(), jsonl);
        assertEquals(List.of("ku_aaaaeeee", "ku_eeee6666"),
                rows.stream().map(o -> o.get("blockId").getAsString()).sorted().toList());
        // 笔记按 key 排序导出，kafka 在 mysql 之前
        JsonObject first = rows.get(1);
        assertEquals("ku_aaaaeeee", first.get("blockId").getAsString());
        assertEquals("mysql", first.get("noteKey").getAsString());
        assertEquals("draft", first.get("status").getAsString());
        assertEquals("notes/mysql/note.md", first.get("source").getAsString());
        assertEquals("技术", first.get("domain").getAsString());
        assertTrue(first.get("body").getAsString().contains("10.*.*.*"), first.toString());
        assertFalse(first.get("body").getAsString().contains("10.0.0.1"), first.toString());

        Path topic = out().resolve(SnapshotExporter.TOPIC_DIR).resolve("技术").resolve("MySQL.md");
        String md = Files.readString(topic, StandardCharsets.UTF_8);
        assertTrue(md.contains("note=mysql"), md);
        assertTrue(md.contains("10.*.*.*"), md);
        assertFalse(md.contains("10.0.0.1"), md);
        assertFalse(md.contains("zkchk7719"), md);
        assertTrue(Files.isRegularFile(
                out().resolve(SnapshotExporter.TOPIC_DIR).resolve("技术").resolve("Kafka.md")));

        JsonObject manifest = JsonParser.parseString(
                Files.readString(out().resolve(SnapshotExporter.MANIFEST), StandardCharsets.UTF_8)).getAsJsonObject();
        assertEquals(2, manifest.getAsJsonObject("counts").get("exportedNotes").getAsInt());
        assertEquals("ai", manifest.getAsJsonObject("rule").get("noteVisibility").getAsString());
        assertEquals(2, manifest.getAsJsonArray("notes").size());
        assertEquals("kafka", manifest.getAsJsonArray("notes").get(0).getAsJsonObject()
                .get("title").getAsString());
        assertEquals(2, manifest.getAsJsonArray("topics").size(), manifest.toString());
    }

    @Test
    @DisplayName("分类名里的路径字符被吃掉，产物出不了 by-topic 目录")
    void categoryNamesCannotEscapeTheExportDir() throws IOException {
        Result r = SnapshotExporter.select(List.of(ai("mysql", "../../逃逸", "..\\..\\越界", THREE_BLOCKS)));
        SnapshotExporter.write(out(), tempDir, r);

        Path topicRoot = out().resolve(SnapshotExporter.TOPIC_DIR).toAbsolutePath().normalize();
        List<Path> files;
        try (var walk = Files.walk(topicRoot)) {
            files = walk.filter(Files::isRegularFile).toList();
        }
        assertEquals(1, files.size(), files.toString());
        for (Path p : files) {
            assertTrue(p.toAbsolutePath().normalize().startsWith(topicRoot), "写到了目录外: " + p);
        }
        String name = SnapshotExporter.sanitize("../越界");
        assertFalse(name.contains("/") || name.contains("\\") || name.contains("."), name);
        assertFalse(Files.exists(tempDir.resolve("越界.md")));
    }

    @Test
    @DisplayName("v2 分片笔记经 scanAllNotes 进快照，正文由分片拼接而来")
    void shardedNoteIsExportedFromShardStore() throws IOException {
        NoteFileStorage storage = new NoteFileStorage(tempDir.resolve("home").toString());
        NoteDto note = ai("mysql", "技术", "MySQL", THREE_BLOCKS);
        note.id = java.util.UUID.randomUUID().toString();
        storage.getShardStore().save(note, storage.getNoteFolderPath(note));

        List<NoteDto> scanned = storage.scanAllNotes();
        assertEquals(1, scanned.size());
        assertEquals(THREE_BLOCKS, scanned.get(0).bodyMd);

        Result r = SnapshotExporter.select(scanned);
        ExportNote exported = r.notes().get(0);
        assertEquals(List.of("ku_aaaaeeee"), exported.blocks().stream().map(ExportBlock::blockId).toList());
        assertTrue(exported.body().contains("10.*.*.*"));
        assertFalse(exported.body().contains("zkchk7719"));
    }

    @Test
    @DisplayName("同样内容导两次，块清单与分类正文逐字节一致")
    void knowledgeArtifactsAreStableAcrossRuns() throws IOException {
        Result r = SnapshotExporter.select(List.of(ai("mysql", "技术", "MySQL", THREE_BLOCKS)));
        SnapshotExporter.write(out(), tempDir, r);
        String blocks = Files.readString(out().resolve(SnapshotExporter.BLOCKS), StandardCharsets.UTF_8);
        String topic = Files.readString(
                out().resolve(SnapshotExporter.TOPIC_DIR).resolve("技术").resolve("MySQL.md"), StandardCharsets.UTF_8);
        JsonObject first = JsonParser.parseString(
                Files.readString(out().resolve(SnapshotExporter.MANIFEST), StandardCharsets.UTF_8)).getAsJsonObject();

        SnapshotExporter.write(out(), tempDir, r);

        assertEquals(blocks, Files.readString(out().resolve(SnapshotExporter.BLOCKS), StandardCharsets.UTF_8));
        assertEquals(topic, Files.readString(
                out().resolve(SnapshotExporter.TOPIC_DIR).resolve("技术").resolve("MySQL.md"), StandardCharsets.UTF_8));
        JsonObject again = JsonParser.parseString(
                Files.readString(out().resolve(SnapshotExporter.MANIFEST), StandardCharsets.UTF_8)).getAsJsonObject();
        first.remove("generatedAt");
        again.remove("generatedAt");
        assertEquals(first, again, "清单里除了时间戳不该有任何东西随导出而变");
    }

    @Test
    @DisplayName("改了主题之后重导，旧主题文件会被清掉，下线的知识不该还能被翻到")
    void staleTopicFileIsRemovedOnRewrite() throws IOException {
        Path oldFile = out().resolve(SnapshotExporter.TOPIC_DIR).resolve("技术").resolve("MySQL.md");
        SnapshotExporter.write(out(), tempDir,
                SnapshotExporter.select(List.of(ai("mysql", "技术", "MySQL", THREE_BLOCKS))));
        assertTrue(Files.isRegularFile(oldFile));

        Result moved = SnapshotExporter.select(List.of(ai("mysql", "技术", "消息队列", THREE_BLOCKS)));
        int removed = SnapshotExporter.write(out(), tempDir, moved);

        assertEquals(1, removed);
        assertFalse(Files.exists(oldFile), "旧主题文件还留在快照里");
        assertTrue(Files.isRegularFile(
                out().resolve(SnapshotExporter.TOPIC_DIR).resolve("技术").resolve("消息队列.md")));
    }

    @Test
    @DisplayName("没填标题和描述的笔记用 key 顶上，产物里不留 null")
    void missingTitleAndDescFallBackToKey() throws IOException {
        NoteDto bare = ai("mysql", "技术", "MySQL", THREE_BLOCKS);
        bare.title = null;
        bare.desc = null;
        SnapshotExporter.write(out(), tempDir, SnapshotExporter.select(List.of(bare)));

        String md = Files.readString(
                out().resolve(SnapshotExporter.TOPIC_DIR).resolve("技术").resolve("MySQL.md"), StandardCharsets.UTF_8);
        assertTrue(md.contains("desc=mysql"), "描述空着该回落到 key: " + md);
        assertFalse(md.contains("null"), md);
        assertFalse(Files.readString(out().resolve(SnapshotExporter.BLOCKS), StandardCharsets.UTF_8).contains("null"));
    }

    @Test
    @DisplayName("导出目录看着像笔记库就拒绝落盘")
    void refusesToTargetANoteBase() throws IOException {
        Files.createDirectories(tempDir.resolve("notes"));

        assertTrue(SnapshotExporter.isNoteBase(tempDir));
        Path copy = tempDir.resolve("副本");
        Files.createDirectories(copy);
        Files.writeString(copy.resolve("fastpig.db"), "", StandardCharsets.UTF_8);
        assertTrue(SnapshotExporter.isNoteBase(copy));
        assertFalse(SnapshotExporter.isNoteBase(tempDir.resolve("snapshot")));
    }
}
