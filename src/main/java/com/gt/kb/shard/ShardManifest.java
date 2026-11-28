package com.gt.kb.shard;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code notes/<key>/.manifest.json}：分片与块的行号缓存，本机派生数据，不参与同步。
 *
 * 块 ID 本身写在正文里，manifest 丢了也能从分片重建，因此两端各存各的，
 * 不会被同步覆盖成对方的行号。
 */
public final class ShardManifest {

    private static final Logger logger = LogManager.getLogger(ShardManifest.class);
    public static final String FILE_NAME = ".manifest.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public int metaVersion;
    public Map<String, ShardInfo> shards = new LinkedHashMap<>();
    public Map<String, BlockInfo> blocks = new LinkedHashMap<>();

    public static final class ShardInfo {
        public String hash;
        public long size;
        public long mtime;
    }

    public static final class BlockInfo {
        /** 块所在分片名（不含 .md）。 */
        public String shard;
        /** 行号相对该分片，从 1 起。 */
        public int start;
        public int end;
        /** 行号相对整篇正文，供编辑器跳转。 */
        public int bodyStart;
        public int bodyEnd;
        public String hash;
    }

    public static ShardManifest read(Path folder) {
        Path file = folder.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            ShardManifest m = GSON.fromJson(json, ShardManifest.class);
            if (m == null) {
                return null;
            }
            if (m.shards == null) {
                m.shards = new LinkedHashMap<>();
            }
            if (m.blocks == null) {
                m.blocks = new LinkedHashMap<>();
            }
            return m;
        } catch (IOException | JsonSyntaxException e) {
            logger.warn("[ShardManifest] 读取失败，按缺失处理: {} - {}", file, e.getMessage());
            return null;
        }
    }

    public void write(Path folder) throws IOException {
        ShardFiles.atomicWrite(folder.resolve(FILE_NAME), GSON.toJson(this));
    }

    /** 块 ID → 分片名；manifest 缺失时返回空表，保存算法会退化为全部归入当前分片。 */
    public Map<String, String> blockShards() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, BlockInfo> e : blocks.entrySet()) {
            BlockInfo info = e.getValue();
            if (info != null && info.shard != null && !info.shard.isEmpty()) {
                out.put(e.getKey(), info.shard);
            }
        }
        return out;
    }
}