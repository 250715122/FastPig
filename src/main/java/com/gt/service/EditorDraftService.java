package com.gt.service;

import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * 编辑区草稿快照。
 *
 * 保存被挡下时（首行 key 对不上、私密笔记未解锁、写盘异常），编辑区里的字还没落盘，
 * 而下一次加载会用磁盘内容无条件覆盖编辑区 —— 这一步是内容真正消失的地方。
 * 覆盖之前先把编辑区原文抄一份到 drafts/，用户至少还能把字捞回来。
 *
 * 目录刻意放在 notes/ 外面：notes/ 下的每个子目录都会被当成一篇笔记扫描、建索引、同步。
 */
public class EditorDraftService {

    private static final Logger logger = LogManager.getLogger(EditorDraftService.class);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final Path draftDir;

    // 自动保存每 10 秒就会再挡一次，同一份内容不该刷出一叠草稿
    private String lastSnapshotText;
    private String lastSnapshotPath;

    public EditorDraftService(Path notesDir) {
        this.draftDir = notesDir.getParent() == null
                ? notesDir.resolveSibling("drafts")
                : notesDir.getParent().resolve("drafts");
    }

    public Path getDraftDir() {
        return draftDir;
    }

    /**
     * 抄一份编辑区原文。
     *
     * @return 草稿文件路径；关闭了开关或写失败时返回 null（调用方只在状态栏多说一句，不影响主流程）
     */
    public String snapshot(String key, String text, String reason) {
        if (!AppConfig.getInstance().getBoolean(ConfigKeys.EDITOR_DRAFT_KEEP)) {
            return null;
        }
        if (text == null || text.isEmpty()) {
            return null;
        }
        if (text.equals(lastSnapshotText)) {
            return lastSnapshotPath;
        }
        try {
            Files.createDirectories(draftDir);
            Path file = draftDir.resolve(sanitize(key) + "-" + LocalDateTime.now().format(STAMP) + ".md");
            String head = "# 未保存草稿 " + LocalDateTime.now().format(STAMP)
                    + "\n# 原因: " + (reason == null ? "未知" : reason.replace('\n', ' '))
                    + "\n# 原文没有落盘，复制回笔记后请删除本文件\n\n";
            Files.writeString(file, head + text, StandardCharsets.UTF_8);
            prune();
            lastSnapshotText = text;
            lastSnapshotPath = file.toString();
            logger.warn("[草稿] 已保留未保存内容: {} ({})", file, reason);
            return lastSnapshotPath;
        } catch (IOException | RuntimeException e) {
            logger.warn("[草稿] 保留失败: {}", e.getMessage());
            return null;
        }
    }

    /** key 可能是用户敲乱的首行片段，只留文件名安全的字符。 */
    private static String sanitize(String key) {
        if (key == null || key.isBlank()) {
            return "note";
        }
        String cleaned = key.replaceAll("[^\\w.\\-]", "_");
        return cleaned.length() > 40 ? cleaned.substring(0, 40) : cleaned;
    }

    private void prune() throws IOException {
        int keep = AppConfig.getInstance().getInt(ConfigKeys.EDITOR_DRAFT_MAX);
        try (Stream<Path> files = Files.list(draftDir)) {
            files.filter(Files::isRegularFile)
                    .sorted(Comparator.comparingLong(EditorDraftService::lastModified).reversed())
                    .skip(keep)
                    .forEach(f -> {
                        try {
                            Files.deleteIfExists(f);
                        } catch (IOException ignored) {
                        }
                    });
        }
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }
}
