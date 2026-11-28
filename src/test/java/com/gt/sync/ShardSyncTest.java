package com.gt.sync;

import com.gt.NoteDto;
import com.gt.cloud.InMemoryCloudProvider;
import com.gt.kb.shard.NoteMeta;
import com.gt.kb.shard.ShardManifest;
import com.gt.kb.shard.ShardedNoteStore;
import com.gt.storage.NoteFileStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分片笔记的云同步：上传先分片后元数据、清理云端旧分片、下载先分片后元数据，
 * 以及块级合并、墓碑、v1/v2 格式保护与本地派生文件（.manifest.json、冲突副本、format.yaml）的同步边界。
 */
public class ShardSyncTest {

    private static final String BASE_BODY = "# 手册\n"
            + "<!-- ku:aaaa2222 upd=20260101 -->\n\n甲版本一。\n\n"
            + "# 乙\n"
            + "<!-- ku:bbbb3333 -->\n\n乙的内容。\n";

    private static final String REMOTE_BODY = "# 手册\n"
            + "<!-- ku:aaaa2222 upd=20260301 -->\n\n甲版本二。\n\n"
            + "# 丙\n"
            + "<!-- ku:cccc4444 -->\n\n丙的内容。\n";

    @TempDir
    Path tempDir;

    private NoteFileStorage local;
    private NoteFileStorage remote;
    private InMemoryCloudProvider cloud;
    private NoteFileSync sync;

    @BeforeEach
    public void setUp() {
        local = new NoteFileStorage(tempDir.resolve("local").toString());
        remote = new NoteFileStorage(tempDir.resolve("remote").toString());
        cloud = new InMemoryCloudProvider();
        sync = new NoteFileSync(local, cloud);
    }

    private static NoteDto note(String key, String body, int version) {
        NoteDto n = new NoteDto();
        n.id = UUID.randomUUID().toString();
        n.key = key;
        n.title = key;
        n.desc = key;
        n.bodyMd = body;
        n.version = version;
        n.createdAt = System.currentTimeMillis() - 60_000;
        n.updatedAt = System.currentTimeMillis() - 60_000;
        return n;
    }

    private Path saveSharded(NoteFileStorage storage, String key, String body, int version) {
        NoteDto n = note(key, body, version);
        Path folder = storage.getNoteFolderPath(n);
        storage.getShardStore().save(n, folder);
        return folder;
    }

    /** 把一篇笔记的文件照搬到云端，模拟另一台设备已经上传过。 */
    private void seedCloud(String key, Path folder) throws IOException {
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String relative = folder.relativize(file).toString().replace("\\", "/");
                if (relative.equals(ShardManifest.FILE_NAME)) {
                    continue;
                }
                cloud.put(key + "/" + relative, Files.readAllBytes(file),
                        Files.getLastModifiedTime(file).toMillis());
            }
        }
    }

    /** 云端 .sync_meta.json 按文件记录 hash 与版本，分歧判定靠它。 */
    private void seedCloudMeta(String key, Path folder) throws IOException {
        SyncMetadata meta = SyncMetadata.loadFromStringForTest("{}");
        NoteMeta noteMeta = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME));
        List<Path> files = new ArrayList<>();
        files.add(folder.resolve(NoteMeta.FILE_NAME));
        for (String shard : noteMeta.shards) {
            files.add(folder.resolve(shard + ".md"));
        }
        for (Path file : files) {
            byte[] data = Files.readAllBytes(file);
            String relative = folder.relativize(file).toString().replace("\\", "/");
            String path = key + "/" + relative;
            meta.updateFile(path, Files.getLastModifiedTime(file).toMillis(), data.length,
                    SyncUploadState.sha256(data));
            meta.getFiles().get(path).version = noteMeta.version;
        }
        byte[] json = meta.toJson().getBytes(StandardCharsets.UTF_8);
        cloud.put(SyncMetadata.META_FILE_NAME, json, System.currentTimeMillis());
    }

    @Test
    public void uploadWritesShardsThenMetaAndRemovesStaleCloudFiles() throws Exception {
        Path folder = saveSharded(local, "notea", BASE_BODY, 1);
        Path localConflict = folder.resolve("0010.conflict-other-20260101010101.md");
        Files.writeString(localConflict, "旧冲突副本", StandardCharsets.UTF_8);
        cloud.put("notea/9999.md", "stale".getBytes(StandardCharsets.UTF_8), 1);
        cloud.put("notea/note.md", "old".getBytes(StandardCharsets.UTF_8), 1);
        cloud.put("notea/0010.conflict-other-20260101010101.md", "cloud".getBytes(StandardCharsets.UTF_8), 1);

        assertTrue(sync.syncToCloud());

        assertTrue(cloud.exists("notea/_meta.yaml"));
        assertTrue(cloud.exists("notea/0010.md"));
        assertEquals(BASE_BODY, new String(cloud.download("notea/0010.md"), StandardCharsets.UTF_8));
        assertFalse(cloud.exists("notea/9999.md"), "云端清单外的旧分片应删除");
        assertFalse(cloud.exists("notea/note.md"), "云端残留的 v1 单文件应删除");
        assertFalse(cloud.exists("notea/.manifest.json"), "本机派生缓存不上传");
        assertTrue(cloud.exists("notea/0010.conflict-other-20260101010101.md"),
                "冲突副本不是分片，不该删也不该被本地覆盖");
        assertEquals(0, cloud.uploadCount("notea/0010.conflict-other-20260101010101.md"),
                "本机冲突副本不上传");

        int shardAt = cloud.indexUpload("notea/0010.md");
        int metaAt = cloud.indexUpload("notea/_meta.yaml");
        assertTrue(shardAt >= 0 && metaAt > shardAt, "元数据必须在分片之后上传");
    }

    @Test
    public void unchangedShardNoteIsNotUploadedAgain() throws Exception {
        saveSharded(local, "notea", BASE_BODY, 1);

        assertTrue(sync.syncToCloud());
        int shardUploads = cloud.uploadCount("notea/0010.md");
        int metaUploads = cloud.uploadCount("notea/_meta.yaml");
        assertEquals(1, shardUploads);

        assertTrue(sync.syncToCloud());
        assertEquals(shardUploads, cloud.uploadCount("notea/0010.md"));
        assertEquals(metaUploads, cloud.uploadCount("notea/_meta.yaml"));
    }

    @Test
    public void downloadNewShardNoteThenUploadDoesNotSendItBack() throws Exception {
        Path folder = saveSharded(remote, "notea", BASE_BODY, 1);
        seedCloud("notea", folder);

        assertTrue(sync.syncFromCloud());

        Path localFolder = local.getNotesDir().resolve("notea");
        assertTrue(ShardedNoteStore.isSharded(localFolder));
        assertFalse(Files.exists(localFolder.resolve("note.md")), "v2 下载不应留下 v1 单文件");
        assertEquals(BASE_BODY, local.loadFromFile(localFolder).bodyMd);

        assertTrue(sync.syncToCloud());
        assertEquals(0, cloud.uploadCount("notea/0010.md"), "刚下载的文件不该再传回去");
        assertEquals(0, cloud.uploadCount("notea/_meta.yaml"));
    }

    @Test
    public void equalVersionDivergenceMergesBlocksAndKeepsLoserAsConflictFile() throws Exception {
        Path localFolder = saveSharded(local, "notea", BASE_BODY, 1);
        Path remoteFolder = saveSharded(remote, "notea", REMOTE_BODY, 1);
        seedCloud("notea", remoteFolder);
        seedCloudMeta("notea", remoteFolder);

        assertTrue(sync.syncToCloud());

        NoteDto merged = local.loadFromFile(localFolder);
        assertTrue(merged.bodyMd.contains("甲版本二"), "upd 更新的远端块应胜出");
        assertTrue(merged.bodyMd.contains("乙的内容"), "只在本机的块应保留");
        assertTrue(merged.bodyMd.contains("丙的内容"), "只在远端的块应保留");
        assertEquals(2, merged.version, "合并结果应带新版本号");
        try (Stream<Path> files = Files.list(localFolder)) {
            assertTrue(files.anyMatch(p -> ShardedNoteStore.isConflictFile(p.getFileName().toString())),
                    "落败的本地块应写成本机冲突副本");
        }
        assertEquals(0, cloud.uploadCount("notea/_meta.yaml"), "本轮只做合并，不上传");
    }

    @Test
    public void downloadSkipsCloudShardsWhenLocalIsStillV1() throws Exception {
        Path remoteFolder = saveSharded(remote, "notea", BASE_BODY, 3);
        seedCloud("notea", remoteFolder);

        NoteDto v1 = note("notea", "# 本地\n\n本地内容。\n", 2);
        local.saveToFile(v1);
        Path localFolder = local.getNoteFolderPath(v1);
        assertFalse(ShardedNoteStore.isSharded(localFolder));

        assertTrue(sync.syncFromCloud());

        assertFalse(ShardedNoteStore.isSharded(localFolder), "本机 v1 不能被云端分片目录覆盖");
        assertTrue(local.loadFromFile(localFolder).bodyMd.contains("本地内容"));
    }

    @Test
    public void localV2ReplacesCloudV1OfSameNote() throws Exception {
        saveSharded(local, "notea", BASE_BODY, 1);
        String v1 = "---\nkey: \"notea\"\nversion: 1\n---\n\n# 旧\n\n旧内容。\n";
        cloud.put("notea/note.md", v1.getBytes(StandardCharsets.UTF_8), System.currentTimeMillis());

        assertTrue(sync.syncToCloud());

        assertTrue(cloud.exists("notea/_meta.yaml"));
        assertFalse(cloud.exists("notea/note.md"), "v2 上传完成后云端 v1 单文件应清理");
    }

    @Test
    public void cloudFormatAboveSupportedAbortsSync() throws Exception {
        cloud.put("notea/_meta.yaml",
                "format: 3\nkey: \"notea\"\nversion: 1\nshards: [\"0010\"]\n".getBytes(StandardCharsets.UTF_8),
                System.currentTimeMillis());
        cloud.put("notea/0010.md", BASE_BODY.getBytes(StandardCharsets.UTF_8), System.currentTimeMillis());

        assertFalse(sync.syncFromCloud(), "云端格式高于本机支持时应中止同步");
        assertFalse(Files.exists(local.getNotesDir().resolve("notea")), "中止时不应落盘任何分片");
    }

    @Test
    public void formatMarkerIsNotSyncedInEitherDirection() throws Exception {
        Path kb = local.getNotesDir().resolve("_kb");
        Files.createDirectories(kb);
        Files.writeString(kb.resolve("taxonomy.yaml"), "version: 1\n", StandardCharsets.UTF_8);
        Files.writeString(kb.resolve("format.yaml"), "storage_format: 2\n", StandardCharsets.UTF_8);

        assertTrue(sync.syncToCloud());
        assertTrue(cloud.exists("_kb/taxonomy.yaml"));
        assertFalse(cloud.exists("_kb/format.yaml"), "格式标记是本机迁移状态，不能同步");

        Files.deleteIfExists(kb.resolve("format.yaml"));
        cloud.put("_kb/format.yaml", "storage_format: 2\n".getBytes(StandardCharsets.UTF_8),
                System.currentTimeMillis() + 60_000);
        assertTrue(sync.syncFromCloud());
        assertFalse(Files.exists(kb.resolve("format.yaml")), "云端格式标记也不该拉回本机");
    }

    @Test
    public void uploadProgressIsPersistedMidPass() throws Exception {
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            keys.add("note" + (char) ('a' + i));
        }
        for (String key : keys) {
            saveSharded(local, key, BASE_BODY, 1);
        }
        Path stateFile = local.getNotesDir().resolve(SyncUploadState.STATE_FILE_NAME);
        boolean[] persistedBeforeEleventh = {false};
        InMemoryCloudProvider probing = new InMemoryCloudProvider() {
            @Override
            public boolean upload(String remotePath, byte[] data) {
                // 每篇分片笔记恰好两个 PUT（分片 + _meta.yaml）；第 21 个 PUT 时前 10 篇已传完
                if (uploadCount() == 20 && Files.exists(stateFile)) {
                    persistedBeforeEleventh[0] = true;
                }
                return super.upload(remotePath, data);
            }
        };
        NoteFileSync probingSync = new NoteFileSync(local, probing);

        assertTrue(probingSync.syncToCloud());

        assertTrue(persistedBeforeEleventh[0],
                "传完 10 篇应在轮中途落盘基线；否则进程中途退出会把已传的笔记全部重传");
    }

    @Test
    public void uploadStopsAfterConsecutiveFailures() throws Exception {
        List<String> keys = List.of("notea", "noteb", "notec", "noted", "notee");
        for (String key : keys) {
            saveSharded(local, key, BASE_BODY, 1);
        }
        cloud.setFailUploads(true);

        assertFalse(sync.syncToCloud());

        int attempted = 0;
        for (String key : keys) {
            if (cloud.uploadCount(key + "/0010.md") > 0) {
                attempted++;
            }
        }
        assertEquals(3, attempted, "连续失败 3 篇后应中止本轮，其余笔记留给下轮，不能把剩下的都撞一遍");
    }

    @Test
    public void dailyEditUploadsAtMostFiveRequests() throws Exception {
        Path folder = saveSharded(local, "notea", BASE_BODY, 1);
        assertTrue(sync.syncToCloud());
        int uploadsBefore = cloud.uploadCount();
        int deletesBefore = cloud.deleteCount();

        // 块级编辑：版本号不变，只有分片内容变
        local.getShardStore().saveBody(folder, BASE_BODY + "追加一行。\n");
        assertTrue(sync.syncToCloud());

        int mutations = (cloud.uploadCount() - uploadsBefore) + (cloud.deleteCount() - deletesBefore);
        assertTrue(mutations <= 5, "一次日常编辑的写请求应 ≤ 5，实际 " + mutations);
        assertEquals(BASE_BODY + "追加一行。\n",
                new String(cloud.download("notea/0010.md"), StandardCharsets.UTF_8));
    }
}
