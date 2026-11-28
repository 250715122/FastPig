package com.gt.kb.govern;

import com.gt.kb.govern.SensitiveRules.Rule;
import com.gt.kb.model.BlockMeta;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SensitiveRulesTest {

    @TempDir
    Path tempDir;

    private SensitiveRules rules() {
        return new SensitiveRules(tempDir);
    }

    private Path write(String text) throws Exception {
        Path file = tempDir.resolve("_kb").resolve(SensitiveRules.FILE_NAME);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        return file;
    }

    @Test
    @DisplayName("文件不存在时用内置规则，扫描不会因为没配置就停摆")
    void missingFileFallsBackToDefaults() {
        List<Rule> list = rules().list();

        assertFalse(list.isEmpty());
        assertEquals(SensitiveRules.defaults().size(), list.size());
        assertTrue(list.stream().anyMatch(r -> BlockMeta.SENS_HIGH.equals(r.level())));
        assertTrue(list.stream().anyMatch(r -> BlockMeta.SENS_MEDIUM.equals(r.level())));
    }

    @Test
    @DisplayName("空文件与坏文件同样退回内置规则，而不是退回「无规则」")
    void emptyOrBrokenFileStillProtects() throws Exception {
        write("");
        assertEquals(SensitiveRules.defaults().size(), rules().list().size());

        write("patterns:\n  - name: 坏正则\n    regex: \"[unclosed\"\n    level: high\n");
        List<Rule> list = rules().list();
        assertEquals(SensitiveRules.defaults().size(), list.size(), "唯一一条正则写错，整份退回内置");
    }

    @Test
    @DisplayName("自定义规则生效，级别与打码模板都按文件里写的来")
    void customRulesAreParsed() throws Exception {
        write("""
                patterns:
                  - name: 工单号
                    regex: "GD-\\d{6}"
                    level: medium
                    mask: "GD-******"
                  - name: 内网域名
                    regex: "corp\\.example\\.com"
                    level: high
                customers:
                  - 某某银行
                """);

        List<Rule> list = rules().list();
        assertEquals(3, list.size(), list.toString());
        assertEquals("工单号", list.get(0).name());
        assertEquals(BlockMeta.SENS_MEDIUM, list.get(0).level());
        assertEquals("GD-******", list.get(0).mask());
        assertEquals(BlockMeta.SENS_HIGH, list.get(1).level());
        assertEquals("***", list.get(1).mask(), "没写 mask 就用缺省");
        assertEquals(BlockMeta.SENS_MEDIUM, list.get(2).level());
        assertEquals("[客户]", list.get(2).mask());
        assertEquals("给[客户]做的方案", SensitiveMask.mask("给某某银行做的方案", list));
    }

    @Test
    @DisplayName("客户名按字面量匹配，正则元字符不会被当成规则语法")
    void customerNamesAreLiteral() throws Exception {
        write("customers: [\"A.B(集团)\"]\n");

        List<Rule> list = rules().list();
        assertEquals(1, list.size());
        assertEquals("[客户] 的部署", SensitiveMask.mask("A.B(集团) 的部署", list));
        assertEquals("AXB集团 的部署", SensitiveMask.mask("AXB集团 的部署", list),
                "字面量规则不该匹配到别的写法");
    }

    @Test
    @DisplayName("一条正则写错只跳过那一条，其余防护照常")
    void badRegexSkipsOnlyItself() throws Exception {
        write("""
                patterns:
                  - name: 坏的
                    regex: "[unclosed"
                    level: high
                  - name: 好的
                    regex: "SECRET-\\d+"
                    level: high
                """);

        List<Rule> list = rules().list();
        assertEquals(1, list.size(), list.toString());
        assertEquals("好的", list.get(0).name());
    }

    @Test
    @DisplayName("手改文件后按 mtime+size 重读，不必重启")
    void fileChangesArePickedUp() throws Exception {
        SensitiveRules r = rules();
        write("patterns:\n  - name: 甲\n    regex: \"AAA\"\n    level: high\n");
        assertEquals(1, r.list().size());

        write("patterns:\n  - name: 甲\n    regex: \"AAA\"\n    level: high\n"
                + "  - name: 乙\n    regex: \"BBB\"\n    level: medium\n");
        assertEquals(2, r.list().size(), "规则文件改了要即时生效");
    }

    @Test
    @DisplayName("认不出的级别归 none，不会造出一个挡不住也不报错的第三档")
    void unknownLevelNormalizesToNone() throws Exception {
        write("patterns:\n  - name: 甲\n    regex: \"AAA\"\n    level: 机密\n");

        assertEquals(BlockMeta.SENS_NONE, rules().list().get(0).level());
    }
}