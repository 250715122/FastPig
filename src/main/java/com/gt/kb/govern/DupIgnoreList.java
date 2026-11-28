package com.gt.kb.govern;

import com.gt.kb.Taxonomy;
import com.gt.kb.id.BlockIdCodec;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 已人工确认「不是问题」的近重复块对：{@code notes/_kb/dup_ignore.yaml}，随笔记云同步。
 *
 * 与 taxonomy.yaml 同一套做法：只解析本项目用到的 YAML 子集，不引依赖。
 * 写法是一行一对，两个块 ID 用逗号隔开；解析失败按「没有忽略」处理——忽略文件坏了
 * 最多是多报几对，绝不能因为一份清单让整份健康报告生成不出来。
 */
public final class DupIgnoreList {

    private static final Logger logger = LogManager.getLogger(DupIgnoreList.class);

    public static final String FILE_NAME = "dup_ignore.yaml";

    private static final String TEMPLATE = """
            # 已确认不是问题的近重复块对，一行一对，两个块 ID 用逗号隔开。
            # 列在这里的组合不再出现在健康报告里；删掉对应行即恢复上报。
            version: 1
            ignore:
            """;

    private final Path file;
    private long stamp = -1;
    private long size = -1;
    private Set<String> cached = Set.of();

    public DupIgnoreList(Path notesDir) {
        this.file = notesDir.resolve(Taxonomy.KB_DIR).resolve(FILE_NAME);
    }

    public Path file() {
        return file;
    }

    /** 文件不存在时落一份带注释的模板，方便用户照着加；已存在则不动。 */
    public synchronized void ensureTemplate() {
        if (Files.exists(file)) {
            return;
        }
        try {
            Files.createDirectories(file.getParent());
            Path tmp = Files.createTempFile(file.getParent(), FILE_NAME, ".tmp");
            try {
                Files.writeString(tmp, TEMPLATE, StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            logger.warn("[Dup] 忽略清单落地失败: {} - {}", file, e.getMessage());
        }
    }

    /** 当前忽略的块对，{@link DuplicateDetector#pairKey} 形式。 */
    public synchronized Set<String> pairs() {
        long mtime;
        long bytes;
        try {
            if (!Files.isRegularFile(file)) {
                stamp = -1;
                size = -1;
                cached = Set.of();
                return cached;
            }
            mtime = Files.getLastModifiedTime(file).toMillis();
            bytes = Files.size(file);
        } catch (IOException e) {
            logger.warn("[Dup] 忽略清单读不到，按无忽略处理: {} - {}", file, e.getMessage());
            cached = Set.of();
            return cached;
        }
        if (mtime == stamp && bytes == size) {
            return cached;
        }
        try {
            cached = parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (RuntimeException | IOException e) {
            logger.warn("[Dup] 忽略清单不可用，按无忽略处理: {} - {}", file, e.getMessage());
            cached = Set.of();
        }
        stamp = mtime;
        size = bytes;
        return cached;
    }

    static Set<String> parse(String text) {
        Set<String> out = new LinkedHashSet<>();
        boolean inIgnore = false;
        for (String raw : text.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("ignore:")) {
                inIgnore = true;
                continue;
            }
            if (line.startsWith("version:")) {
                continue;
            }
            if (!inIgnore || !line.startsWith("- ")) {
                continue;
            }
            String[] parts = line.substring(2).split(",");
            if (parts.length != 2) {
                logger.warn("[Dup] 忽略清单行无法识别，已跳过: {}", raw);
                continue;
            }
            String a = canonical(parts[0]);
            String b = canonical(parts[1]);
            if (!a.isEmpty() && !b.isEmpty() && !a.equals(b)) {
                out.add(DuplicateDetector.pairKey(a, b));
            }
        }
        return out;
    }

    private static String canonical(String id) {
        return BlockIdCodec.normalizeRef(id);
    }
}