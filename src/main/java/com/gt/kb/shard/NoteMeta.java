package com.gt.kb.shard;

import com.gt.NoteDto;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * v2 笔记元数据，落在 {@code notes/<key>/_meta.yaml}。
 *
 * 取代 v1 的 front matter：字段与 {@link NoteDto} 一一对应，另加分片清单、策略与删除墓碑。
 * 刻意不用通用 YAML 库：字段固定、值只有标量与字符串数组，手写解析与现有 front matter
 * 口径一致，出错时也能容忍整行缺省。
 */
public final class NoteMeta {

    public static final String FILE_NAME = "_meta.yaml";
    public static final int FORMAT = 2;

    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 元数据格式版本；高于本机 SUPPORTED_MAX 时存储层拒绝读写，避免旧代码改坏新格式。 */
    public int format = FORMAT;
    public String id = "";
    public String key = "";
    public String title = "";
    public String desc = "";
    public List<String> tags = new ArrayList<>();
    public int version = 1;
    public boolean deleted;
    public long createdAt;
    public long updatedAt;
    public String domain = NoteDto.DEFAULT_DOMAIN;
    public String topic = NoteDto.DEFAULT_TOPIC;
    public String noteType = NoteDto.DEFAULT_NOTE_TYPE;
    public String layer = NoteDto.DEFAULT_LAYER;
    public String visibility = NoteDto.DEFAULT_VISIBILITY;
    public List<String> aliases = new ArrayList<>();
    public ShardPolicy shardPolicy = ShardPolicy.SIZE;
    /** 权威分片清单，按顺序拼接；未列出的 .md 视为已删除。 */
    public List<String> shards = new ArrayList<>();
    /** 首个块之前的散文所在分片。 */
    public String preamble = "";
    /** 最近被删掉的块 ID（{@code ku_xxx@epochMillis}），块级合并用来区分「新增」与「删除」。 */
    public List<String> deletedBlocks = new ArrayList<>();

    public static NoteMeta read(Path file) throws IOException {
        return parse(Files.readString(file, StandardCharsets.UTF_8));
    }

    /** 从 YAML 文本解析；同步下载时可先读到内存再决定是否落盘。 */
    public static NoteMeta parse(String content) {
        NoteMeta meta = new NoteMeta();
        for (String raw : (content == null ? "" : content).split("\r\n|\r|\n", -1)) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            switch (key) {
                case "format" -> meta.format = intOr(value, FORMAT);
                case "id" -> meta.id = scalar(value);
                case "key" -> meta.key = scalar(value);
                case "title" -> meta.title = scalar(value);
                case "desc" -> meta.desc = scalar(value);
                case "tags" -> meta.tags = array(value);
                case "version" -> meta.version = intOr(value, 1);
                case "deleted" -> meta.deleted = "true".equalsIgnoreCase(scalar(value));
                case "created" -> meta.createdAt = timestamp(value, 0);
                case "updated" -> meta.updatedAt = timestamp(value, 0);
                case "domain" -> meta.domain = NoteDto.orDefault(scalar(value), NoteDto.DEFAULT_DOMAIN);
                case "topic" -> meta.topic = NoteDto.orDefault(scalar(value), NoteDto.DEFAULT_TOPIC);
                case "noteType" -> meta.noteType = NoteDto.normalizeNoteType(scalar(value));
                case "layer" -> meta.layer = NoteDto.normalizeLayer(scalar(value));
                case "visibility" -> meta.visibility = NoteDto.normalizeVisibility(scalar(value));
                case "aliases" -> meta.aliases = array(value);
                case "shardPolicy" -> meta.shardPolicy = ShardPolicy.of(scalar(value));
                case "shards" -> meta.shards = array(value);
                case "preamble" -> meta.preamble = scalar(value);
                case "deletedBlocks" -> meta.deletedBlocks = array(value);
                default -> {
                    // format 等字段由存储层自行校验，不认识的键忽略，允许未来扩展
                }
            }
        }
        return meta;
    }

    public void write(Path file) throws IOException {
        ShardFiles.atomicWrite(file, toYaml());
    }

    public String toYaml() {
        StringBuilder sb = new StringBuilder();
        sb.append("# 笔记元数据（存储格式 2）。分片清单是权威顺序，未列出的 .md 视为已删除。\n");
        sb.append("format: ").append(FORMAT).append('\n');
        sb.append("id: \"").append(escape(id)).append("\"\n");
        sb.append("key: \"").append(escape(key)).append("\"\n");
        sb.append("title: \"").append(escape(title)).append("\"\n");
        sb.append("desc: \"").append(escape(desc)).append("\"\n");
        appendArray(sb, "tags", tags);
        sb.append("version: ").append(version).append('\n');
        sb.append("deleted: ").append(deleted).append('\n');
        sb.append("created: ").append(formatTimestamp(createdAt)).append('\n');
        sb.append("updated: ").append(formatTimestamp(updatedAt)).append('\n');
        sb.append("domain: \"").append(escape(domain)).append("\"\n");
        sb.append("topic: \"").append(escape(topic)).append("\"\n");
        sb.append("noteType: \"").append(escape(noteType)).append("\"\n");
        sb.append("layer: \"").append(escape(layer)).append("\"\n");
        sb.append("visibility: \"").append(escape(visibility)).append("\"\n");
        appendArray(sb, "aliases", aliases);
        sb.append("shardPolicy: \"").append(shardPolicy.value).append("\"\n");
        appendArray(sb, "shards", shards);
        sb.append("preamble: \"").append(escape(preamble)).append("\"\n");
        appendArray(sb, "deletedBlocks", deletedBlocks);
        return sb.toString();
    }

    public static NoteMeta from(NoteDto note) {
        NoteMeta meta = new NoteMeta();
        meta.id = note.id == null ? "" : note.id;
        meta.key = note.key == null ? "" : note.key;
        meta.title = note.title == null ? "" : note.title;
        meta.desc = note.desc == null ? "" : note.desc;
        meta.tags = note.tags == null ? new ArrayList<>() : new ArrayList<>(note.tags);
        meta.version = note.version;
        meta.deleted = note.deleted;
        meta.createdAt = note.createdAt;
        meta.updatedAt = note.updatedAt;
        meta.domain = NoteDto.orDefault(note.domain, NoteDto.DEFAULT_DOMAIN);
        meta.topic = NoteDto.orDefault(note.topic, NoteDto.DEFAULT_TOPIC);
        meta.noteType = NoteDto.normalizeNoteType(note.noteType);
        meta.layer = NoteDto.normalizeLayer(note.layer);
        meta.visibility = NoteDto.normalizeVisibility(note.effectiveVisibility());
        meta.aliases = note.aliases == null ? new ArrayList<>() : new ArrayList<>(note.aliases);
        meta.shardPolicy = ShardPolicy.of(note.shardPolicy);
        return meta;
    }

    public NoteDto toDto() {
        NoteDto note = new NoteDto();
        note.id = id;
        note.key = key;
        note.title = title;
        note.desc = desc;
        note.tags = new ArrayList<>(tags);
        note.version = version;
        note.deleted = deleted;
        note.createdAt = createdAt;
        note.updatedAt = updatedAt;
        note.domain = domain;
        note.topic = topic;
        note.noteType = noteType;
        note.layer = layer;
        note.visibility = visibility;
        note.aliases = new ArrayList<>(aliases);
        note.shardPolicy = shardPolicy.value;
        note.encrypted = false;
        note.locked = false;
        note.frontMatter = null;
        return note;
    }

    private static void appendArray(StringBuilder sb, String key, List<String> values) {
        sb.append(key).append(": [");
        if (values != null) {
            for (int i = 0; i < values.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append('"').append(escape(values.get(i))).append('"');
            }
        }
        sb.append("]\n");
    }

    private static String scalar(String value) {
        String v = value == null ? "" : value.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            v = v.substring(1, v.length() - 1);
        }
        return unescape(v);
    }

    private static List<String> array(String value) {
        List<String> out = new ArrayList<>();
        String v = value == null ? "" : value.trim();
        if (v.startsWith("[")) {
            v = v.substring(1);
        }
        if (v.endsWith("]")) {
            v = v.substring(0, v.length() - 1);
        }
        if (v.isBlank()) {
            return out;
        }
        for (String part : splitOutsideQuotes(v)) {
            String item = part.trim();
            if (item.length() >= 2 && item.startsWith("\"") && item.endsWith("\"")) {
                item = item.substring(1, item.length() - 1);
            }
            item = unescape(item);
            if (!item.isEmpty()) {
                out.add(item);
            }
        }
        return out;
    }

    private static List<String> splitOutsideQuotes(String text) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
            } else if (c == '\\') {
                current.append(c);
                escaped = true;
            } else if (c == '"') {
                inQuotes = !inQuotes;
                current.append(c);
            } else if (c == ',' && !inQuotes) {
                parts.add(current.toString());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        parts.add(current.toString());
        return parts;
    }

    private static int intOr(String raw, int fallback) {
        try {
            return Integer.parseInt(scalar(raw));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static String formatTimestamp(long millis) {
        if (millis <= 0) {
            return Instant.now().toString();
        }
        return Instant.ofEpochMilli(millis).toString();
    }

    static long timestamp(String raw, long fallback) {
        String v = scalar(raw);
        if (v.isEmpty()) {
            return fallback;
        }
        try {
            return Instant.parse(v).toEpochMilli();
        } catch (Exception ignored) {
            // 旧手写文件可能是本地时间格式
        }
        try {
            return LocalDateTime.parse(v, LOCAL).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (Exception ignored) {
            // 也接受纯毫秒数
        }
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }

    private static String unescape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\n", "\n")
                .replace("\\r", "\r")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\");
    }
}