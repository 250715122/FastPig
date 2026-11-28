package com.gt.sync;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

/**
 * 本机上传状态：记录每个文件上次上传成功时的 size/mtime/hash，
 * 以及云端 .sync_meta.json 最近一次上传的内容 hash。
 *
 * 只存本机、不上云——它描述的是"这台机器传过什么"，跨设备没有意义。
 * 文件损坏或丢失时按空状态处理，最坏情况只是多传一次。
 */
public class SyncUploadState {

    public static final String STATE_FILE_NAME = ".sync_upload_state.json";

    private static final Logger logger = LogManager.getLogger(SyncUploadState.class);
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private String metaHash;
    private Map<String, FileState> files = new HashMap<>();

    public static SyncUploadState load(Path notesDir) {
        Path file = notesDir.resolve(STATE_FILE_NAME);
        if (!Files.exists(file)) {
            return new SyncUploadState();
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            SyncUploadState state = GSON.fromJson(json, SyncUploadState.class);
            if (state == null) {
                return new SyncUploadState();
            }
            if (state.files == null) {
                state.files = new HashMap<>();
            }
            return state;
        } catch (Exception e) {
            logger.warn("[SyncUploadState] 读取失败，按空状态处理: {}", e.getMessage());
            return new SyncUploadState();
        }
    }

    public void save(Path notesDir) {
        Path file = notesDir.resolve(STATE_FILE_NAME);
        try {
            Path tmp = Files.createTempFile(notesDir, STATE_FILE_NAME, ".tmp");
            try {
                Files.writeString(tmp, GSON.toJson(this), StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (Exception e) {
            logger.warn("[SyncUploadState] 保存失败: {}", e.getMessage());
        }
    }

    public String getMetaHash() {
        return metaHash;
    }

    public void setMetaHash(String metaHash) {
        this.metaHash = metaHash;
    }

    public FileState getFile(String relativePath) {
        return files.get(relativePath);
    }

    public void recordFile(String relativePath, long size, long mtime, String hash) {
        FileState st = new FileState();
        st.size = size;
        st.mtime = mtime;
        st.hash = hash;
        files.put(relativePath, st);
    }

    /** 内容 hash 没变时刷新时间戳，下次就不用再读一遍 */
    public void touchFile(String relativePath, long size, long mtime) {
        FileState st = files.get(relativePath);
        if (st != null) {
            st.size = size;
            st.mtime = mtime;
        }
    }

    public static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    public static class FileState {
        public long size;
        public long mtime;
        public String hash;
    }
}