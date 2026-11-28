package com.gt.kb.govern;

import com.gt.kb.chunk.ChunkProfile;
import com.gt.kb.govern.SensitiveScanner.Finding;
import com.gt.kb.govern.SensitiveScanner.Hit;
import com.gt.kb.id.BlockSensitivity;
import com.gt.kb.model.BlockMeta;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SensitiveScannerTest {

    private static final String DESC = "演示笔记";
    /** 只按一级标题切：夹具里每块一个 H1，扫描结论才能逐块对上。 */
    private static final ChunkProfile PROFILE = new ChunkProfile(false, 1500, 800, 100, 1);

    private static List<Finding> scan(String body) {
        return SensitiveScanner.scan("demo", DESC, body, PROFILE, SensitiveRules.defaults());
    }

    private static Finding only(String body) {
        List<Finding> found = scan(body);
        assertEquals(1, found.size(), found.toString());
        return found.get(0);
    }

    @Test
    @DisplayName("英文口令赋值判 high，样例已打码")
    void passwordAssignmentIsHigh() {
        Finding f = only("# 连接\n<!-- ku:aaaa2222 -->\n\npassword=Sup3rSecret\n");

        assertEquals(BlockMeta.SENS_HIGH, f.scanned());
        assertEquals(BlockMeta.SENS_NONE, f.marked());
        assertEquals(BlockMeta.SENS_HIGH, f.effective());
        assertTrue(f.changed());
        assertEquals("ku_aaaa2222", f.blockId());
        Hit hit = f.hits().get(0);
        assertEquals("密码赋值", hit.rule());
        assertEquals("password=***", hit.sample());
        assertFalse(hit.sample().contains("Sup3rSecret"), "报告里不能留明文口令");
    }

    @Test
    @DisplayName("中文口令标签与 URL 内嵌凭据同样判 high")
    void chineseLabelAndUrlCredentialAreHigh() {
        assertEquals(BlockMeta.SENS_HIGH, only("# 账号\n\n口令：Sup3rSecret\n").scanned());
        assertEquals(BlockMeta.SENS_HIGH,
                only("# 连接串\n\nmongodb://admin:123456@10.0.0.1:27017/db\n").scanned());
    }

    @Test
    @DisplayName("内网地址判 medium：抹掉主机位但留住网段，模型仍知道这是内网")
    void internalAddressIsMedium() {
        Finding f = only("# 拓扑\n\n主库 192.168.1.10，从库 10.20.30.40。\n");

        assertEquals(BlockMeta.SENS_MEDIUM, f.scanned());
        assertEquals(2, f.hits().size(), f.hits().toString());
        assertEquals("192.168.*.*", f.hits().get(0).sample());
        assertEquals("10.*.*.*", f.hits().get(1).sample());
    }

    @Test
    @DisplayName("手机号判 high，保留前三后四")
    void phoneNumberIsHigh() {
        Finding f = only("# 联系人\n\n值班 13812345678。\n");

        assertEquals(BlockMeta.SENS_HIGH, f.scanned());
        assertEquals("138****5678", f.hits().get(0).sample());
    }

    @Test
    @DisplayName("同一块里命中多条规则时取最强的那条")
    void strongestRuleWinsWithinOneBlock() {
        Finding f = only("# 连接\n\n192.168.1.10 上 password=abc123\n");

        assertEquals(BlockMeta.SENS_HIGH, f.scanned());
        assertTrue(f.hits().stream().anyMatch(h -> BlockMeta.SENS_MEDIUM.equals(h.level())));
        assertTrue(f.hits().stream().anyMatch(h -> BlockMeta.SENS_HIGH.equals(h.level())));
    }

    @Test
    @DisplayName("人工标高的级不会被一次没扫到的自动扫描降下来")
    void humanMarkIsNeverDowngraded() {
        Finding f = only("# 部署\n<!-- ku:aaaa2222 sensitivity=high -->\n\n先装包再核对依赖。\n");

        assertEquals(BlockMeta.SENS_NONE, f.scanned());
        assertEquals(BlockMeta.SENS_HIGH, f.marked());
        assertEquals(BlockMeta.SENS_HIGH, f.effective());
        assertFalse(f.changed(), "已经是 high 就不该再写一次");
        assertTrue(f.hits().isEmpty());
    }

    @Test
    @DisplayName("扫到 medium 但人工已标 high：生效仍是 high，不重复落盘")
    void scanDoesNotOverrideStrongerHumanMark() {
        Finding f = only("# 拓扑\n<!-- ku:aaaa2222 sensitivity=high -->\n\n主库 192.168.1.10。\n");

        assertEquals(BlockMeta.SENS_MEDIUM, f.scanned());
        assertEquals(BlockMeta.SENS_HIGH, f.effective());
        assertFalse(f.changed());
    }

    @Test
    @DisplayName("干净正文不产出结论，扫描不是每块都报一遍")
    void cleanBodyProducesNothing() {
        assertTrue(scan("# 索引\n\n给查询字段建索引，注意选择性。\n").isEmpty());
        assertTrue(scan("").isEmpty());
        assertTrue(scan(null).isEmpty());
    }

    @Test
    @DisplayName("没有 ID 行的块报临时 ID，标记无处可写时落盘是空操作")
    void blockWithoutIdLineCannotBeMarked() {
        String body = "# 连接\n\npassword=abc123\n";
        Finding f = only(body);

        assertTrue(f.blockId().startsWith("tmp_"), f.blockId());
        assertEquals(body, BlockSensitivity.applyLevel(body, f.blockId(), f.effective()));
    }

    @Test
    @DisplayName("按知识块扫而不是按整篇：命中的那一块才被判级")
    void scanIsPerBlockNotPerNote() {
        List<Finding> found = scan("# 索引\n\n给查询字段建索引。\n\n# 连接\n\npassword=abc123\n");

        assertEquals(1, found.size(), found.toString());
        assertEquals("连接", found.get(0).title());
        assertEquals(BlockMeta.SENS_HIGH, found.get(0).scanned());
    }
}