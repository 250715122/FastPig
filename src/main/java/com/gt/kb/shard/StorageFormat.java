package com.gt.kb.shard;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 知识库磁盘格式标记：{@code notes/_kb/format.yaml} 里写 {@code storage_format: 2} 表示整库已迁移到分片格式。
 *
 * 标记由迁移工具最后一步写入，应用只读它决定新笔记怎么写。单篇笔记是否 v2 仍以
 * {@code _meta.yaml} 是否存在为准：迁移中途崩溃时，允许 v1/v2 混存也能正确读。
 */
public final class StorageFormat {

    private static final Logger logger = LogManager.getLogger(StorageFormat.class);

    public static final int V1 = 1;
    public static final int V2 = 2;
    /** 本机代码能读写的最高格式。云端格式更高时同步必须停下，不能拿旧代码改新格式。 */
    public static final int SUPPORTED_MAX = 2;

    public static final String KB_DIR = "_kb";
    public static final String FORMAT_FILE = "format.yaml";

    private StorageFormat() {
    }

    public static Path formatFile(Path notesDir) {
        return notesDir.resolve(KB_DIR).resolve(FORMAT_FILE);
    }

    /** 读整库格式；文件不存在或值不可识别时按 v1 处理。 */
    public static int read(Path notesDir) {
        Path file = formatFile(notesDir);
        if (!Files.isRegularFile(file)) {
            return V1;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String s = line.strip();
                if (s.startsWith("#") || s.isEmpty()) {
                    continue;
                }
                int colon = s.indexOf(':');
                if (colon > 0 && "storage_format".equals(s.substring(0, colon).trim())) {
                    String v = s.substring(colon + 1).trim();
                    try {
                        return Integer.parseInt(v);
                    } catch (NumberFormatException e) {
                        return V1;
                    }
                }
            }
        } catch (IOException e) {
            logger.warn("[StorageFormat] 读取格式标记失败，按 v1 处理: {}", e.getMessage());
        }
        return V1;
    }

    public static boolean isV2(Path notesDir) {
        return read(notesDir) >= V2;
    }

    /** 写格式标记。调用方负责先完成全部笔记的迁移。 */
    public static void writeV2(Path notesDir) throws IOException {
        ShardFiles.atomicWrite(formatFile(notesDir),
                "# 知识库存储格式。2 = 分片存储（_meta.yaml + 0010.md ...），迁移工具写入。\n"
                        + "storage_format: 2\n");
    }

    public static void remove(Path notesDir) throws IOException {
        Files.deleteIfExists(formatFile(notesDir));
    }
}