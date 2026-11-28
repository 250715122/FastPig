package com.gt.kb.shard;

import com.gt.NoteDto;
import com.gt.storage.NoteFileStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 崩溃安全：正文只认 _meta.yaml 的清单，清单外的残留分片不影响读取，
 * 下次保存时被清理；落盘全过程不留临时文件与 v1 单文件，冲突副本不被误删。
 */
public class CrashSafetyTest {

    @TempDir
    Path tempDir;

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
    public void unlistedShardsAreIgnoredOnLoadAndPrunedOnSave() throws IOException {
        NoteFileStorage storage = new NoteFileStorage(tempDir.resolve("home").toString());
        NoteDto n = note("demo", "# 甲\n<!-- ku:aaaa2222 -->\n\n正文。\n");
        Path folder = storage.getNoteFolderPath(n);
        storage.getShardStore().save(n, folder);

        // 模拟上次保存/下载中途崩溃留下的清单外分片
        Path orphan = folder.resolve("9999.md");
        Files.writeString(orphan, "# 被中断的块\n<!-- ku:zzzz7777 -->\n\n不该出现在正文里。\n",
                StandardCharsets.UTF_8);
        assertEquals(n.bodyMd, storage.getShardStore().loadBody(folder), "读取只能按清单拼接");

        // 冲突副本不是分片，清理时也不能动
        Path conflict = folder.resolve("0010.conflict-device-20260101010101.md");
        Files.writeString(conflict, "落败的版本\n", StandardCharsets.UTF_8);

        NoteDto again = storage.getShardStore().load(folder);
        again.bodyMd = again.bodyMd + "追加。\n";
        storage.getShardStore().save(again, folder);

        assertFalse(Files.exists(orphan), "清单外的残留分片应在下次保存时清理");
        assertTrue(Files.exists(conflict), "冲突副本不是分片，不能被清理");
        assertEquals(again.bodyMd, storage.getShardStore().loadBody(folder));
    }

    @Test
    public void saveLeavesNoTempFilesOrV1FileBehind() throws IOException {
        NoteFileStorage storage = new NoteFileStorage(tempDir.resolve("home").toString());
        StringBuilder body = new StringBuilder();
        final String alphabet = "abcdefghjkmnpqrstuvwxyz234567";
        for (int i = 0; i < 10; i++) {
            body.append("# 块").append(i).append('\n');
            body.append("<!-- ku:aaaa").append(alphabet.charAt(i)).append("a22 -->\n\n");
            for (int j = 0; j < 150; j++) {
                body.append("正文行，用来把分片撑过上限。ABCDEFGHIJ0123456789\n");
            }
            body.append('\n');
        }
        NoteDto n = note("demo", body.toString());
        Path folder = storage.getNoteFolderPath(n);
        storage.getShardStore().save(n, folder);
        assertTrue(NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME)).shards.size() > 1,
                "这份正文应该切成多片");

        // 再存一次只剩一个小块：旧分片要消失，正文与清单对齐
        NoteDto small = storage.getShardStore().load(folder);
        small.bodyMd = "# 只留一块\n<!-- ku:dddd5555 -->\n\n短正文。\n";
        storage.getShardStore().save(small, folder);

        List<String> shards = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME)).shards;
        assertEquals(1, shards.size());
        try (Stream<Path> files = Files.list(folder)) {
            List<String> names = files.map(f -> f.getFileName().toString()).toList();
            assertTrue(names.stream().noneMatch(name -> name.endsWith(".tmp")), names.toString());
            assertFalse(names.contains("note.md"));
            assertFalse(names.contains(".manifest.json.tmp"));
        }
        assertEquals(small.bodyMd, storage.getShardStore().loadBody(folder));
    }
}