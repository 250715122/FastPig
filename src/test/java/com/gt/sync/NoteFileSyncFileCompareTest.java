package com.gt.sync;

import com.gt.cloud.CloudFileInfo;
import com.gt.cloud.CloudStorageProvider;
import com.gt.storage.NoteFileStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 上传按文件比较：整篇里只有变化的文件才重传，meta 零变化不 PUT。
 */
public class NoteFileSyncFileCompareTest {

    private static final long MINUTE = 60_000L;

    @TempDir
    Path tempDir;

    private NoteFileStorage storage;
    private Path notesDir;
    private FakeCloud cloud;
    private NoteFileSync sync;

    @BeforeEach
    public void setUp() throws Exception {
        storage = new NoteFileStorage(tempDir.toString());
        notesDir = storage.getNotesDir();
        Files.createDirectories(notesDir);
        cloud = new FakeCloud();
        sync = new NoteFileSync(storage, cloud);
    }

    private Path writeFile(String relative, String content, long modified) throws Exception {
        Path file = notesDir.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(modified));
        return file;
    }

    /** 真实 note.md 带 front matter，版本号参与上传冲突检测。 */
    private static String noteContent(int version, String extra) {
        return "---\nkey: \"notea\"\nversion: " + version + "\n---\n\n# note\n" + extra;
    }

    private static String noteContent(String key, int version) {
        return "---\nkey: \"" + key + "\"\nversion: " + version + "\n---\n\n# note\n";
    }

    @Test
    public void assetsAreNotReuploadedWhenNoteChanges() throws Exception {
        long t0 = System.currentTimeMillis() - MINUTE;
        writeFile("notea/note.md", noteContent(1, ""), t0);
        writeFile("notea/assets/pic.bin", "0123456789", t0);

        assertTrue(sync.syncToCloud());
        assertEquals(1, cloud.uploadCount("notea/note.md"));
        assertEquals(1, cloud.uploadCount("notea/assets/pic.bin"));

        writeFile("notea/note.md", noteContent(2, "\nmore\n"), t0 + MINUTE);
        assertTrue(sync.syncToCloud());
        assertEquals(2, cloud.uploadCount("notea/note.md"));
        assertEquals(1, cloud.uploadCount("notea/assets/pic.bin"));
    }

    @Test
    public void touchedButUnchangedNoteIsNotReuploaded() throws Exception {
        long t0 = System.currentTimeMillis() - MINUTE;
        Path note = writeFile("notea/note.md", noteContent(1, ""), t0);

        assertTrue(sync.syncToCloud());
        assertEquals(1, cloud.uploadCount("notea/note.md"));

        // 只动时间戳，不改内容：不该再传
        Files.setLastModifiedTime(note, FileTime.fromMillis(t0 + MINUTE));
        assertTrue(sync.syncToCloud());
        assertEquals(1, cloud.uploadCount("notea/note.md"));
    }

    @Test
    public void metaIsNotReuploadedWhenNothingChanges() throws Exception {
        writeFile("notea/note.md", noteContent(1, ""), System.currentTimeMillis() - MINUTE);

        assertTrue(sync.syncToCloud());
        assertEquals(1, cloud.uploadCount(SyncMetadata.META_FILE_NAME));

        assertTrue(sync.syncToCloud());
        assertEquals(1, cloud.uploadCount(SyncMetadata.META_FILE_NAME));
    }

    /** all 聚合已退役为派生视图：本地那份不再上传。 */
    @Test
    public void aggregateNoteIsNotUploaded() throws Exception {
        long t0 = System.currentTimeMillis() - MINUTE;
        writeFile("all/note.md", noteContent("all", 1), t0);
        writeFile("notea/note.md", noteContent(1, ""), t0);

        assertTrue(sync.syncToCloud());
        assertEquals(0, cloud.uploadCount("all/note.md"));
        assertEquals(1, cloud.uploadCount("notea/note.md"));
    }

    /** 云端残留的 all 不再下载；同批其他笔记照常拉回。 */
    @Test
    public void aggregateNoteIsNotDownloaded() throws Exception {
        long t0 = System.currentTimeMillis() - MINUTE;
        cloud.put("all/note.md", noteContent("all", 3), t0);
        cloud.put("oldnote/note.md", noteContent("oldnote", 1), t0);

        assertTrue(sync.syncFromCloud(null));

        assertFalse(Files.exists(notesDir.resolve("all")), "云端的 all 不该再拉回本地");
        assertTrue(Files.exists(notesDir.resolve("oldnote/note.md")));
    }

    @Test
    public void kbConfigIsNotReuploadedWhenCloudTimeLooksOlder() throws Exception {
        long t0 = System.currentTimeMillis() - MINUTE;
        writeFile("_kb/taxonomy.yaml", "version: 1\n", t0);

        assertTrue(sync.syncToCloud());
        assertEquals(1, cloud.uploadCount("_kb/taxonomy.yaml"));

        // 线上 WebDAV 返回的修改时间不可靠；内容没变就不该再传
        cloud.put("_kb/taxonomy.yaml", "version: 1\n", t0 - 8 * 60 * MINUTE);
        assertTrue(sync.syncToCloud());
        assertEquals(1, cloud.uploadCount("_kb/taxonomy.yaml"));
    }

    /** 内存版云盘，按路径统计上传次数。 */
    private static final class FakeCloud implements CloudStorageProvider {
        private final Map<String, byte[]> files = new LinkedHashMap<>();
        private final Map<String, Long> times = new LinkedHashMap<>();
        private final Map<String, Integer> uploads = new HashMap<>();

        void put(String path, String content, long modified) {
            files.put(path, content.getBytes(StandardCharsets.UTF_8));
            times.put(path, modified);
        }

        int uploadCount(String path) {
            return uploads.getOrDefault(path, 0);
        }

        @Override public boolean upload(String remotePath, byte[] data) {
            uploads.merge(remotePath, 1, Integer::sum);
            files.put(remotePath, data);
            times.put(remotePath, System.currentTimeMillis());
            return true;
        }

        @Override public byte[] download(String remotePath) {
            return files.get(remotePath);
        }

        @Override public boolean delete(String remotePath) {
            files.remove(remotePath);
            times.remove(remotePath);
            return true;
        }

        @Override public boolean exists(String remotePath) {
            return files.containsKey(remotePath);
        }

        @Override public List<CloudFileInfo> listFiles(String remoteDir) {
            List<CloudFileInfo> out = new ArrayList<>();
            String prefix = remoteDir.isEmpty() ? "" : remoteDir + "/";
            List<String> seen = new ArrayList<>();
            for (String path : files.keySet()) {
                if (!path.startsWith(prefix)) continue;
                String rest = path.substring(prefix.length());
                int slash = rest.indexOf('/');
                String name = slash < 0 ? rest : rest.substring(0, slash);
                if (seen.contains(name)) continue;
                seen.add(name);
                out.add(new CloudFileInfo(prefix + name, name, 0, times.getOrDefault(path, 0L), slash >= 0));
            }
            return out;
        }

        @Override public List<CloudFileInfo> listFilesRecursive(String remoteDir) {
            List<CloudFileInfo> out = new ArrayList<>();
            String prefix = remoteDir.isEmpty() ? "" : remoteDir + "/";
            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                if (!e.getKey().startsWith(prefix)) continue;
                String name = e.getKey().substring(e.getKey().lastIndexOf('/') + 1);
                out.add(new CloudFileInfo(e.getKey(), name, e.getValue().length,
                        times.getOrDefault(e.getKey(), 0L), false));
            }
            return out;
        }

        @Override public boolean createDirectory(String remotePath) {
            return true;
        }

        @Override public CloudFileInfo getFileInfo(String remotePath) {
            return null;
        }

        @Override public boolean isEnabled() {
            return true;
        }

        @Override public String getProviderName() {
            return "fake";
        }

        @Override public String getSyncRootUrl() {
            return "memory://";
        }
    }
}