package com.gt.sync;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

public class SyncUploadStateTest {

    @TempDir
    Path dir;

    @Test
    public void roundTrips() {
        SyncUploadState state = new SyncUploadState();
        state.setMetaHash("meta-hash");
        state.recordFile("笔记 一/note.md", 12, 34, "file-hash");
        state.save(dir);

        SyncUploadState loaded = SyncUploadState.load(dir);
        assertEquals("meta-hash", loaded.getMetaHash());
        assertNotNull(loaded.getFile("笔记 一/note.md"));
        assertEquals(12, loaded.getFile("笔记 一/note.md").size);
        assertEquals(34, loaded.getFile("笔记 一/note.md").mtime);
        assertEquals("file-hash", loaded.getFile("笔记 一/note.md").hash);
    }

    @Test
    public void missingFileGivesEmptyState() {
        SyncUploadState state = SyncUploadState.load(dir);
        assertNull(state.getMetaHash());
        assertNull(state.getFile("x/note.md"));
    }

    @Test
    public void corruptFileGivesEmptyState() throws Exception {
        Files.writeString(dir.resolve(SyncUploadState.STATE_FILE_NAME), "{not json", StandardCharsets.UTF_8);
        SyncUploadState state = SyncUploadState.load(dir);
        assertNull(state.getMetaHash());
        assertNull(state.getFile("x/note.md"));
    }

    @Test
    public void sha256MatchesKnownVector() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                SyncUploadState.sha256("abc".getBytes(StandardCharsets.UTF_8)));
    }
}