package com.gt.kb.chunk;

import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.KnowledgeBlock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 切分器把 ID 行上的治理属性完整带进 BlockMeta：知识块、索引子块、整篇日志三条路径都要一致。 */
class DefaultChunkerMetaTest {

    private static final DefaultChunker CHUNKER = new DefaultChunker();
    private static final ChunkProfile PROFILE = new ChunkProfile(false, 1500, 800, 100, 1);

    private static KnowledgeBlock block(List<KnowledgeBlock> blocks, String title) {
        return blocks.stream().filter(b -> title.equals(b.title())).findFirst()
                .orElseThrow(() -> new AssertionError("没有块 " + title + ": " + blocks));
    }

    @Test
    @DisplayName("知识块带出 type/scope/by/src/upd/status/sensitivity 全套属性")
    void knowledgeBlockCarriesAllAttrs() {
        String body = "# 建集群\n"
                + "<!-- ku:aaaa2222 type=cmd scope=\"线上集群\" by=ku:22222222"
                + " src=ku:33333333,ku:44444444 upd=20260101 status=verified sensitivity=high -->\n\n"
                + "先装 JDK，再初始化元数据。\n";
        BlockMeta meta = block(CHUNKER.chunk("kafka", "kafka", body, PROFILE), "建集群").meta();

        assertEquals("cmd", meta.type());
        assertEquals("线上集群", meta.scope());
        assertEquals("ku_22222222", meta.supersededBy());
        assertEquals(List.of("ku_33333333", "ku_44444444"), meta.sources());
        assertEquals(BlockMeta.STATUS_VERIFIED, meta.status());
        assertEquals(BlockMeta.SENS_HIGH, meta.sensitivity());
        long expected = LocalDate.of(2026, 1, 1).atStartOfDay(ZoneId.systemDefault())
                .toInstant().toEpochMilli();
        assertEquals(Long.valueOf(expected), meta.updatedAt());
    }

    @Test
    @DisplayName("没有治理属性的块仍是 BlockMeta.EMPTY，不产生假非空")
    void plainBlockStaysEmpty() {
        String body = "# 索引\n<!-- ku:aaaa2222 -->\n\n正文。\n";
        assertEquals(BlockMeta.EMPTY, block(CHUNKER.chunk("k", "k", body, PROFILE), "索引").meta());
    }

    @Test
    @DisplayName("超长块二次切分出的索引子块继承父块的治理属性")
    void indexPiecesInheritParentAttrs() {
        String longText = "正文很长。".repeat(80);
        String body = "# 大块\n<!-- ku:aaaa2222 type=cmd status=verified sensitivity=medium -->\n\n" + longText + "\n";
        List<KnowledgeBlock> pieces = CHUNKER.chunkForIndex("k", "k", body,
                new ChunkProfile(false, 100, 60, 0, 1));

        assertTrue(pieces.size() > 1, "测试数据没有触发二次切分: " + pieces.size());
        for (KnowledgeBlock piece : pieces) {
            assertTrue(piece.id().startsWith("ku_aaaa2222#p"), piece.id());
            assertEquals("cmd", piece.meta().type());
            assertEquals(BlockMeta.STATUS_VERIFIED, piece.meta().status());
            assertEquals(BlockMeta.SENS_MEDIUM, piece.meta().sensitivity());
        }
    }

    @Test
    @DisplayName("日志整篇一个块：身份沿用第一条 ID 行，属性一并带出")
    void wholeDocCarriesFirstIdLineAttrs() {
        String body = "# 周一\n<!-- ku:aaaa2222 type=log upd=20260105 -->\n\n干了一堆事。\n\n"
                + "# 周二\n<!-- ku:bbbb2222 -->\n\n又干了一堆事。\n";
        List<KnowledgeBlock> blocks = CHUNKER.chunk("daily", "daily", body,
                new ChunkProfile(true, 1500, 800, 100, 1));

        assertEquals(1, blocks.size());
        assertEquals("ku_aaaa2222", blocks.get(0).id());
        assertEquals("log", blocks.get(0).meta().type());
        assertEquals(Long.valueOf(LocalDate.of(2026, 1, 5).atStartOfDay(ZoneId.systemDefault())
                .toInstant().toEpochMilli()), blocks.get(0).meta().updatedAt());
    }

    @Test
    @DisplayName("属性只影响元数据，不改正文一个字")
    void attrsDoNotLeakIntoBody() {
        String body = "# 块\n<!-- ku:aaaa2222 type=cmd src=ku:bbbb2222 -->\n\n正文内容。\n";
        KnowledgeBlock b = block(CHUNKER.chunk("k", "k", body, PROFILE), "块");

        assertEquals("正文内容。", b.body());
    }
}