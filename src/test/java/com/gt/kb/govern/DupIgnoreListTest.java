package com.gt.kb.govern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DupIgnoreListTest {

    @TempDir
    Path notesDir;

    @Test
    @DisplayName("模板落在 notes/_kb/dup_ignore.yaml，重复调用不覆盖已有内容")
    void templateIsCreatedOnce() throws Exception {
        DupIgnoreList list = new DupIgnoreList(notesDir);
        list.ensureTemplate();
        Path file = notesDir.resolve("_kb").resolve("dup_ignore.yaml");
        assertEquals(file, list.file());
        assertTrue(Files.isRegularFile(file));
        assertTrue(Files.readString(file).contains("ignore:"));

        Files.writeString(file, "version: 1\nignore:\n- ku_aaaa2222, ku_bbbb3333\n");
        list.ensureTemplate();
        assertTrue(Files.readString(file).contains("ku_aaaa2222"), "已有文件不该被模板覆盖");
    }

    @Test
    @DisplayName("一行一对，按无序对入库，忽略注释与坏行")
    void parsesPairsAndSkipsJunk() {
        Set<String> pairs = DupIgnoreList.parse("""
                # 注释
                version: 1
                ignore:
                - ku_aaaa2222, ku_bbbb3333
                - ku:cccc4444 , ku:dddd5555
                - 只有一个ID
                - ku_eeee6666, ku_ffff7777
                - ku_gggg8888,ku_hhhh7777,ku_iiii6666
                这行在 ignore 之前也无所谓
                """);

        assertEquals(3, pairs.size());
        assertTrue(pairs.contains(DuplicateDetector.pairKey("ku_aaaa2222", "ku_bbbb3333")));
        assertTrue(pairs.contains(DuplicateDetector.pairKey("ku_cccc4444", "ku_dddd5555")),
                "ku: 形式会归一为 ku_：" + pairs);
        assertTrue(pairs.contains(DuplicateDetector.pairKey("ku_eeee6666", "ku_ffff7777")));
    }

    @Test
    @DisplayName("文件缺失或写坏时按无忽略处理，不抛异常")
    void missingOrBrokenFileYieldsEmptySet() throws Exception {
        DupIgnoreList list = new DupIgnoreList(notesDir);
        assertTrue(list.pairs().isEmpty());

        Path file = notesDir.resolve("_kb").resolve("dup_ignore.yaml");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "ignore:\n- not-a-pair\n", StandardCharsets.UTF_8);
        assertTrue(list.pairs().isEmpty());
    }

    @Test
    @DisplayName("文件改动后按 mtime+size 重新解析")
    void changesArePickedUpAfterEdit() throws Exception {
        DupIgnoreList list = new DupIgnoreList(notesDir);
        list.ensureTemplate();
        assertTrue(list.pairs().isEmpty());

        Path file = list.file();
        Files.writeString(file, "version: 1\nignore:\n- ku_aaaa2222, ku_bbbb3333\n",
                StandardCharsets.UTF_8);
        assertEquals(Set.of(DuplicateDetector.pairKey("ku_aaaa2222", "ku_bbbb3333")), list.pairs());
    }
}