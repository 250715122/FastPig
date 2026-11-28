package com.gt.kb.id;

import com.gt.kb.model.BlockMeta;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 块治理属性 type/scope/by/src/upd 的读写：挂在 ID 行上，缺省值不落盘。 */
class BlockAttrsTest {

    private static final String ID = "ku_7f3ka2mb";

    private static BlockIdCodec.IdLine parse(String attrs) {
        Optional<BlockIdCodec.IdLine> line = BlockIdCodec.parse("<!-- ku:7f3ka2mb" + attrs + " -->");
        return line.orElseThrow();
    }

    private static long millis(int year, int month, int day) {
        return LocalDate.of(year, month, day).atStartOfDay(ZoneId.systemDefault())
                .toInstant().toEpochMilli();
    }

    @Test
    @DisplayName("type/scope/by/src/upd 都能从 ID 行读出来，引用归一成模型形态")
    void readsGovernanceAttrs() {
        BlockIdCodec.IdLine line = parse(
                " type=cmd scope=\"线上集群\" by=ku:bbbb3333 src=ku:cccc4444,ku:dddd5555 upd=20261127");

        assertEquals("cmd", BlockIdCodec.typeOf(line));
        assertEquals("线上集群", BlockIdCodec.scopeOf(line));
        assertEquals("ku_bbbb3333", BlockIdCodec.supersededByOf(line));
        assertEquals(List.of("ku_cccc4444", "ku_dddd5555"), BlockIdCodec.sourcesOf(line));
        assertEquals(Long.valueOf(millis(2026, 11, 27)), BlockIdCodec.updatedAtOf(line));
    }

    @Test
    @DisplayName("不写属性就是缺省值：空 type/scope/引用，upd 为 null")
    void missingAttrsAreDefaults() {
        BlockIdCodec.IdLine line = BlockIdCodec.IdLine.of(ID);
        assertEquals("", BlockIdCodec.typeOf(line));
        assertEquals("", BlockIdCodec.scopeOf(line));
        assertEquals("", BlockIdCodec.supersededByOf(line));
        assertEquals(List.of(), BlockIdCodec.sourcesOf(line));
        assertNull(BlockIdCodec.updatedAtOf(line));
        assertNull(BlockIdCodec.updatedAtOf(null));
    }

    @Test
    @DisplayName("写属性保持已有顺序，清空即摘掉属性")
    void settersKeepOrderAndDropDefaults() {
        BlockIdCodec.IdLine line = BlockIdCodec.IdLine.of(ID);
        line = BlockIdCodec.withType(line, "cmd");
        line = BlockIdCodec.withScope(line, "线上");
        line = BlockIdCodec.withSupersededBy(line, "ku:22222222");
        line = BlockIdCodec.withSources(line, List.of("ku:aaaa2222", "ku:bbbb3333"));
        assertEquals("<!-- ku:7f3ka2mb type=cmd scope=线上 by=ku_22222222 src=ku_aaaa2222,ku_bbbb3333 -->",
                BlockIdCodec.format(line));

        assertEquals("<!-- ku:7f3ka2mb scope=线上 -->", BlockIdCodec.format(
                BlockIdCodec.withSources(
                        BlockIdCodec.withSupersededBy(
                                BlockIdCodec.withType(line, ""), ""), List.of())));
    }

    @Test
    @DisplayName("来源列表去重且去空白项，非法引用原样保留（留给悬空引用报表）")
    void sourcesAreDedupedAndInvalidRefsKept() {
        BlockIdCodec.IdLine line = parse(" src=ku:aaaa2222,ku:aaaa2222,foo");
        assertEquals(List.of("ku_aaaa2222", "foo"), BlockIdCodec.sourcesOf(line));
        assertEquals("foo", BlockIdCodec.supersededByOf(parse(" by=foo")));
    }

    @Test
    @DisplayName("upd 写坏就当没写：长度不对、日期非法都给 null")
    void brokenUpdIsNull() {
        assertNull(BlockIdCodec.updatedAtOf(parse(" upd=2026-11-27")));
        assertNull(BlockIdCodec.updatedAtOf(parse(" upd=20261340")));
    }

    @Test
    @DisplayName("withUpdatedAt 按本地时区格式化成 yyyyMMdd，传 null 摘掉")
    void withUpdatedAtFormatsAndClears() {
        BlockIdCodec.IdLine line = BlockIdCodec.withUpdatedAt(BlockIdCodec.IdLine.of(ID), millis(2026, 11, 27));
        assertEquals("<!-- ku:7f3ka2mb upd=20261127 -->", BlockIdCodec.format(line));
        assertEquals("<!-- ku:7f3ka2mb -->", BlockIdCodec.format(BlockIdCodec.withUpdatedAt(line, null)));
    }

    @Test
    @DisplayName("治理属性与状态/敏感标记互不覆盖")
    void attrsCoexistWithStatusAndSensitivity() {
        BlockIdCodec.IdLine line = parse(" type=cmd status=verified sensitivity=high");
        BlockIdCodec.IdLine updated = BlockIdCodec.withUpdatedAt(line, millis(2026, 1, 2));

        assertEquals(BlockMeta.STATUS_VERIFIED, BlockIdCodec.statusOf(updated));
        assertEquals(BlockMeta.SENS_HIGH, BlockIdCodec.sensitivityOf(updated));
        assertEquals("cmd", BlockIdCodec.typeOf(updated));
        assertEquals("<!-- ku:7f3ka2mb type=cmd status=verified sensitivity=high upd=20260102 -->",
                BlockIdCodec.format(updated));
    }

    @Test
    @DisplayName("回链写 ref：保留已有属性，重复写不产生第二份")
    void backlinkKeepsAttrsAndIsIdempotent() {
        String body = "# 日志\n<!-- ku:aaaa2222 src=ku:cccc4444 -->\n正文\n";

        String once = BlockAttributes.withBacklink(body, "ku_aaaa2222", "ku:bbbb3333");
        // 已有 src 原样保留（写入方可以写文件形态或模型形态），新回链统一写成模型形态
        assertTrue(once.contains("<!-- ku:aaaa2222 src=ku:cccc4444 ref=ku_bbbb3333 -->"), once);
        assertTrue(once.contains("正文\n"), once);
        assertEquals(once, BlockAttributes.withBacklink(once, "ku_aaaa2222", "ku:bbbb3333"));
        assertEquals(List.of("ku_bbbb3333"), BlockAttributes.backlinksOf(once, "ku_aaaa2222"));
        assertTrue(BlockAttributes.hasIdLine(once, "ku_aaaa2222"));
    }

    @Test
    @DisplayName("源块没有 ID 行时无处可写，回链原样返回")
    void backlinkWithoutIdLineIsNoop() {
        String body = "# 日志\n正文\n";
        assertEquals(body, BlockAttributes.withBacklink(body, "ku_aaaa2222", "ku_bbbb3333"));
        assertEquals(List.of(), BlockAttributes.backlinksOf(body, "ku_aaaa2222"));
        assertFalse(BlockAttributes.hasIdLine(body, "ku_aaaa2222"));
    }
}