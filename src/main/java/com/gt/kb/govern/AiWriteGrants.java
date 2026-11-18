package com.gt.kb.govern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * AI 直接写入的授权清单：{@code notes/_kb/ai-grants.yaml}，随笔记云同步。
 *
 * 人工创建的知识默认只给 AI 读，要让它直接改必须有人在这里点名授权（整篇或单块）。
 * AI 自己沉淀的块（{@code author=ai}）不走这份清单，归属本身就是写权限。
 *
 * 与 {@code taxonomy.yaml} 同一套做法：只解析本项目用到的 YAML 子集，不引依赖。
 * 解析失败一律当「没有任何授权」——授权文件坏了应该退回只读，而不是把整库放开。
 * 文件按 mtime+size 失效重读，所以手改文件或对端同步下来的授权都能即时生效。
 */
public final class AiWriteGrants {

    private static final Logger logger = LogManager.getLogger(AiWriteGrants.class);

    public static final String FILE_NAME = "ai-grants.yaml";
    public static final String KIND_NOTE = "note";
    public static final String KIND_BLOCK = "block";

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final long DAY_MS = 86_400_000L;

    /** until=0 表示永久授权。 */
    public record Grant(String kind, String target, String by, long at, long until, String reason) {

        public boolean expired(long now) {
            return until > 0 && now > until;
        }
    }

    private final Path file;
    private long stamp = -1;
    private long size = -1;
    private List<Grant> cached = List.of();

    public AiWriteGrants(Path notesDir) {
        this.file = notesDir.resolve(com.gt.kb.Taxonomy.KB_DIR).resolve(FILE_NAME);
    }

    public Path file() {
        return file;
    }

    public synchronized List<Grant> list() {
        return current();
    }

    /** 这篇笔记是否被授权给 AI 直接写（含追加新块）。 */
    public synchronized boolean allowsNote(String noteKey) {
        return allows(KIND_NOTE, noteKey);
    }

    /** 这个块是否被单独授权给 AI 直接写。 */
    public synchronized boolean allowsBlock(String blockId) {
        return allows(KIND_BLOCK, blockId);
    }

    private boolean allows(String kind, String target) {
        if (target == null || target.isBlank()) {
            return false;
        }
        long now = System.currentTimeMillis();
        for (Grant g : current()) {
            if (g.kind().equals(kind) && g.target().equals(target) && !g.expired(now)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 授予一条授权并落盘。同一目标重复授予按覆盖处理（刷新时间与有效期）。
     * days ≤ 0 表示永久。
     */
    public synchronized Grant grant(String kind, String target, String by, String reason, int days) {
        String k = normalizeKind(kind);
        String t = requireTarget(target);
        long now = System.currentTimeMillis();
        Grant g = new Grant(k, t, by == null || by.isBlank() ? "human" : by.strip(), now,
                days > 0 ? now + days * DAY_MS : 0L, reason == null ? "" : reason.strip());
        List<Grant> next = new ArrayList<>();
        for (Grant old : current()) {
            if (!(old.kind().equals(k) && old.target().equals(t))) {
                next.add(old);
            }
        }
        next.add(g);
        write(next);
        logger.info("[AI] 授予写入权限 {}={} by={} 有效期={}", k, t, g.by(), days > 0 ? days + " 天" : "永久");
        return g;
    }

    /** 撤销一条授权；不存在返回 false。 */
    public synchronized boolean revoke(String kind, String target) {
        String k = normalizeKind(kind);
        String t = requireTarget(target);
        List<Grant> next = new ArrayList<>();
        boolean removed = false;
        for (Grant old : current()) {
            if (old.kind().equals(k) && old.target().equals(t)) {
                removed = true;
            } else {
                next.add(old);
            }
        }
        if (removed) {
            write(next);
            logger.info("[AI] 撤销写入权限 {}={}", k, t);
        }
        return removed;
    }

    // ==================== 读写 ====================

    private List<Grant> current() {
        long mtime;
        long bytes;
        try {
            if (!Files.isRegularFile(file)) {
                stamp = -1;
                size = -1;
                cached = List.of();
                return cached;
            }
            mtime = Files.getLastModifiedTime(file).toMillis();
            bytes = Files.size(file);
        } catch (IOException e) {
            logger.warn("[AI] 授权文件读不到，按无授权处理: {} - {}", file, e.getMessage());
            cached = List.of();
            return cached;
        }
        if (mtime == stamp && bytes == size) {
            return cached;
        }
        try {
            cached = parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (RuntimeException | IOException e) {
            logger.warn("[AI] 授权文件不可用，按无授权处理（退回只读）: {} - {}", file, e.getMessage());
            cached = List.of();
        }
        stamp = mtime;
        size = bytes;
        return cached;
    }

    private void write(List<Grant> grants) {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = Files.createTempFile(file.getParent(), FILE_NAME, ".tmp");
            try {
                Files.writeString(tmp, render(grants), StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new IllegalStateException("写入授权文件失败: " + e.getMessage(), e);
        }
        stamp = -1;
        size = -1;
        cached = List.copyOf(grants);
    }

    static String render(List<Grant> grants) {
        StringBuilder sb = new StringBuilder();
        sb.append("# AI 直接写入授权。人工创建的知识默认只读，列在这里的才允许 AI 直接改。\n");
        sb.append("# 在网页端 AI 面板授予/撤销，也可以手改本文件；改完即时生效，随笔记云同步。\n");
        sb.append("# until 留空表示永久授权。\n");
        sb.append("version: 1\n");
        appendSection(sb, "notes", "key", grants, KIND_NOTE);
        appendSection(sb, "blocks", "id", grants, KIND_BLOCK);
        return sb.toString();
    }

    private static void appendSection(StringBuilder sb, String section, String field,
                                      List<Grant> grants, String kind) {
        sb.append(section).append(":\n");
        boolean any = false;
        for (Grant g : grants) {
            if (!g.kind().equals(kind)) {
                continue;
            }
            any = true;
            sb.append("  - ").append(field).append(": ").append(g.target()).append('\n');
            sb.append("    by: ").append(g.by()).append('\n');
            sb.append("    at: ").append(formatTs(g.at())).append('\n');
            if (g.until() > 0) {
                sb.append("    until: ").append(formatTs(g.until())).append('\n');
            }
            if (!g.reason().isEmpty()) {
                sb.append("    reason: ").append(quote(g.reason())).append('\n');
            }
        }
        if (!any) {
            sb.append("  []\n");
        }
    }

    static List<Grant> parse(String text) {
        List<Grant> out = new ArrayList<>();
        String kind = null;
        String target = null;
        String by = "human";
        long at = 0;
        long until = 0;
        String reason = "";
        for (String raw : text.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("notes:")) {
                flush(out, kind, target, by, at, until, reason);
                kind = KIND_NOTE;
                target = null;
                by = "human";
                at = 0;
                until = 0;
                reason = "";
            } else if (line.startsWith("blocks:")) {
                flush(out, kind, target, by, at, until, reason);
                kind = KIND_BLOCK;
                target = null;
                by = "human";
                at = 0;
                until = 0;
                reason = "";
            } else if (line.startsWith("- key:") || line.startsWith("- id:")) {
                flush(out, kind, target, by, at, until, reason);
                target = value(line.substring(line.indexOf(':') + 1));
                by = "human";
                at = 0;
                until = 0;
                reason = "";
            } else if (line.startsWith("version:") || line.equals("[]")) {
                // 版本号只为将来格式演进留位；[] 是空清单的另一种写法
            } else if (line.startsWith("by:")) {
                by = value(line.substring(3));
            } else if (line.startsWith("at:")) {
                at = parseTs(value(line.substring(3)));
            } else if (line.startsWith("until:")) {
                until = parseTs(value(line.substring(6)));
            } else if (line.startsWith("reason:")) {
                reason = value(line.substring(7));
            } else {
                throw new IllegalArgumentException("无法识别的授权行: " + raw);
            }
        }
        flush(out, kind, target, by, at, until, reason);
        return out;
    }

    private static void flush(List<Grant> out, String kind, String target, String by,
                              long at, long until, String reason) {
        if (kind != null && target != null && !target.isBlank()) {
            out.add(new Grant(kind, target, by, at, until, reason));
        }
    }

    private static String normalizeKind(String kind) {
        if (KIND_NOTE.equalsIgnoreCase(kind) || "notes".equalsIgnoreCase(kind)) {
            return KIND_NOTE;
        }
        if (KIND_BLOCK.equalsIgnoreCase(kind) || "blocks".equalsIgnoreCase(kind)) {
            return KIND_BLOCK;
        }
        throw new IllegalArgumentException("授权类型只能是 note 或 block: " + kind);
    }

    private static String requireTarget(String target) {
        if (target == null || target.isBlank()) {
            throw new IllegalArgumentException("授权目标不能为空");
        }
        return target.strip();
    }

    private static String formatTs(long millis) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault()).format(TS);
    }

    private static long parseTs(String value) {
        if (value.isEmpty()) {
            return 0;
        }
        return LocalDateTime.parse(value, TS).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static String value(String s) {
        String v = s.strip();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            return v.substring(1, v.length() - 1);
        }
        return v;
    }

    /** 理由里可能有冒号与井号，加引号免得被当成 YAML 结构；引号本身剔除。 */
    private static String quote(String reason) {
        return '"' + reason.replace("\"", "").replace("\n", " ").strip() + '"';
    }
}