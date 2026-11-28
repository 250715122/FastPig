package com.gt.kb.chunk;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.KnowledgeBlock;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 切分器 golden test：样本全部是 src/test/resources/chunk 下的合成笔记，不碰真实 notes。
 */
public class DefaultChunkerTest {

    private static final String DESC = "演示笔记";
    /** 生产默认：只按一级标题切，H2 及更深标题留在上级块正文里。 */
    private static final ChunkProfile DEFAULT = new ChunkProfile(false, 1500, 800, 100, 1);
    private static final ChunkProfile SMALL = new ChunkProfile(false, 200, 100, 20, 1);
    /** 把标题级别上限调到 6：验证「深层标题仍可当边界/面包屑」时用。 */
    private static final ChunkProfile ALL_HEADINGS = new ChunkProfile(false, 1500, 800, 100, 6);

    private final DefaultChunker chunker = new DefaultChunker();

    private static String fixture(String name) {
        try (InputStream in = DefaultChunkerTest.class.getResourceAsStream("/chunk/" + name)) {
            if (in == null) {
                throw new IllegalStateException("缺少样本: " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<KnowledgeBlock> chunk(String name) {
        return chunker.chunk("demo", DESC, fixture(name), DEFAULT);
    }

    private List<KnowledgeBlock> chunkAllHeadings(String name) {
        return chunker.chunk("demo", DESC, fixture(name), ALL_HEADINGS);
    }

    private List<KnowledgeBlock> chunkForIndex(String name, ChunkProfile profile) {
        return chunker.chunkForIndex("demo", DESC, fixture(name), profile);
    }

    @Test
    public void h1SplitsIntoOneBlockPerHeading() {
        List<KnowledgeBlock> blocks = chunk("h1.md");
        assertEquals(2, blocks.size());

        KnowledgeBlock first = blocks.get(0);
        assertEquals("部署步骤", first.title());
        assertEquals(1, first.level());
        assertEquals("先停服务，再替换包。", first.body());
        assertEquals(List.of(DESC, "部署步骤"), first.path());
        assertEquals(1, first.startLine());
        assertEquals(3, first.endLine());
        assertFalse(first.isIndexBlock());

        KnowledgeBlock second = blocks.get(1);
        assertEquals("回滚步骤", second.title());
        assertEquals("保留上一版本目录。", second.body());
        assertEquals(5, second.startLine());
        assertEquals(7, second.endLine());
    }

    @Test
    public void h2IsNotABoundaryByDefault() {
        List<KnowledgeBlock> blocks = chunk("h2-only.md");
        assertEquals(1, blocks.size(), blocks.toString());
        assertEquals("总览", blocks.get(0).title());
        assertTrue(blocks.get(0).body().contains("## 安装"), "H2 结构应留在整篇块正文里");
        assertTrue(blocks.get(0).body().contains("配置说明。"));
    }

    @Test
    public void headingLevelCapCanBeRaisedToRestoreH2Structure() {
        List<KnowledgeBlock> blocks = chunkAllHeadings("h2-only.md");
        assertEquals(3, blocks.size());
        assertEquals(List.of(DESC, "总览"), blocks.get(0).path());
        assertEquals(List.of(DESC, "总览", "安装"), blocks.get(1).path());
        assertEquals(List.of(DESC, "总览", "配置"), blocks.get(2).path());
        assertEquals(2, blocks.get(1).level());
        assertEquals("安装说明。", blocks.get(1).body());
    }

    @Test
    public void numberedLinesAreNotBoundaries() {
        List<KnowledgeBlock> blocks = chunk("numbered.md");
        assertEquals(1, blocks.size(), blocks.toString());
        assertEquals("环境准备", blocks.get(0).title(), "无标题整篇块按首行文本自动命名");
        String body = blocks.get(0).body();
        assertTrue(body.contains("2、启动服务"), "编号行属于正文，不切块");
        assertTrue(body.contains("2.1、检查日志"));
    }

    @Test
    public void numberedLinesAreNotBoundariesEvenAtMaxHeadingLevel() {
        assertEquals(1, chunkAllHeadings("numbered.md").size());
    }

    @Test
    public void dateLinesAreNotBoundaries() {
        List<KnowledgeBlock> blocks = chunkAllHeadings("dated.md");
        assertEquals(2, blocks.size());
        assertEquals("告警处理", blocks.get(1).title());
        assertEquals(2, blocks.get(1).level());
        assertEquals(3, blocks.get(1).startLine());
        assertEquals(9, blocks.get(1).endLine());
        String body = blocks.get(1).body();
        assertTrue(body.contains("今天处理了告警。"), body);
        assertTrue(body.contains("2024-05-02"), "日期行应留在块内而不是另起一块");
        assertTrue(body.contains("继续跟进。"), body);
        assertTrue(blocks.get(0).body().contains("2024-05-01"));
    }

    @Test
    public void logProfileKeepsWholeDocumentAsOneBlock() {
        String body = "2024-05-01\n\n## 甲\n\n内容甲。\n\n## 乙\n\n内容乙。\n";
        List<KnowledgeBlock> byHeading = chunker.chunk("demo", DESC, body, ALL_HEADINGS);
        assertEquals(3, byHeading.size());

        List<KnowledgeBlock> whole = chunker.chunk("demo", DESC, body,
                new ChunkProfile(true, 1500, 800, 100, 1));
        assertEquals(1, whole.size());
        assertEquals(DESC, whole.get(0).title());
        assertEquals(KnowledgeBlock.LEVEL_FALLBACK, whole.get(0).level());
        assertEquals(1, whole.get(0).startLine());
        assertEquals(9, whole.get(0).endLine());
        assertTrue(whole.get(0).body().contains("内容甲。"));
        assertTrue(whole.get(0).body().contains("内容乙。"));
    }

    /** 整篇单文档时原文里已有的 ID 行也不再切分，但块身份沿用第一条，旧引用不会断。 */
    @Test
    public void wholeDocumentReusesFirstExistingIdAndIgnoresTheRest() {
        String body = "# 甲\n<!-- ku:aaaa2222 -->\n\n内容甲。\n\n# 乙\n<!-- ku:bbbb3333 -->\n\n内容乙。\n";
        List<KnowledgeBlock> whole = chunker.chunk("demo", DESC, body,
                new ChunkProfile(true, 1500, 800, 100, 1));
        assertEquals(1, whole.size());
        assertEquals("ku_aaaa2222", whole.get(0).id());
        assertFalse(whole.get(0).body().contains("ku:"), "ID 注释行不属于正文");
        assertTrue(whole.get(0).body().contains("内容乙。"));
    }

    @Test
    public void trailingDateLinesFoldIntoLastBlock() {
        String body = "# 查日志\n\njournalctl -b\n\n# 杀进程\n\nps -ef | grep x\n\n"
                + "2016-08-17\n\n旧记录一。\n\n2016-08-16\n\n旧记录二。\n";
        List<KnowledgeBlock> blocks = chunker.chunk("linux", DESC, body, DEFAULT);
        assertEquals(2, blocks.size());
        assertEquals("查日志", blocks.get(0).title());
        assertEquals(1, blocks.get(0).level());
        assertEquals("杀进程", blocks.get(1).title());
        assertTrue(blocks.get(1).body().contains("2016-08-17"));
        assertTrue(blocks.get(1).body().contains("旧记录二。"));
    }

    @Test
    public void codeFenceShieldsHashComments() {
        List<KnowledgeBlock> blocks = chunk("code-heavy.md");
        assertEquals(2, blocks.size());
        assertEquals("清理磁盘", blocks.get(0).title());
        assertEquals(1, blocks.get(0).startLine());
        assertEquals(9, blocks.get(0).endLine());
        String body = blocks.get(0).body();
        assertTrue(body.startsWith("```bash"), body);
        assertTrue(body.contains("# 查看各目录占用"), "代码里的 # 注释不能被当成标题切掉");
        assertTrue(body.contains("find /var/log -name '*.log' -mtime +30 -delete"));
        assertTrue(body.endsWith("```"));
        assertEquals("校验结果", blocks.get(1).title());
    }

    @Test
    public void unclosedFenceExtendsToEndOfFile() {
        List<KnowledgeBlock> blocks = chunk("unclosed-fence.md");
        assertEquals(1, blocks.size());
        assertEquals("配置示例", blocks.get(0).title());
        assertEquals(1, blocks.get(0).startLine());
        assertEquals(6, blocks.get(0).endLine());
        assertTrue(blocks.get(0).body().contains("# 这不是标题"));
        assertTrue(blocks.get(0).body().contains("other: 1"));
    }

    @Test
    public void existingIdsAreKeptAndPinDeeperHeadings() {
        List<KnowledgeBlock> blocks = chunkAllHeadings("with-ids.md");
        assertEquals(2, blocks.size());
        assertEquals("ku_aaaa2222", blocks.get(0).id());
        assertEquals("参数说明。", blocks.get(0).body());
        assertEquals(1, blocks.get(0).startLine());
        assertEquals(4, blocks.get(0).endLine());

        assertEquals("ku_bbbb3333", blocks.get(1).id());
        assertEquals("堆外内存", blocks.get(1).title());
        assertEquals(List.of(DESC, "内存调优", "堆外内存"), blocks.get(1).path());
        assertEquals("细节。", blocks.get(1).body());
        assertEquals(6, blocks.get(1).startLine());
        assertEquals(9, blocks.get(1).endLine());
    }

    /** 升级前的老笔记：H2 不再是边界，其后的 ID 行变成独立短块，但带 ID 的块不能被并走，否则 ID 成了孤儿。 */
    @Test
    public void existingIdAfterNonBoundaryLineKeepsItsOwnBlock() {
        List<KnowledgeBlock> blocks = chunk("with-ids.md");
        assertEquals(List.of("ku_aaaa2222", "ku_bbbb3333"),
                blocks.stream().map(KnowledgeBlock::id).toList());
        assertTrue(blocks.get(0).body().contains("## 堆外内存"), "H2 行留在上级块正文里");
    }

    @Test
    public void untitledLongTextIsOneKnowledgeBlock() {
        List<KnowledgeBlock> blocks = chunk("plain-long.md");
        assertEquals(1, blocks.size());
        KnowledgeBlock b = blocks.get(0);
        assertEquals("ku_cccc4444", b.id());
        assertEquals(KnowledgeBlock.LEVEL_FALLBACK, b.level());
        assertEquals(1, b.startLine());
        assertEquals(17, b.endLine());
        assertTrue(b.title().startsWith("段落一："), b.title());
        assertTrue(b.title().endsWith("…"), b.title());
        assertTrue(b.body().contains("段落八："));
        assertFalse(b.body().contains("ku:cccc4444"), "ID 注释行不属于正文");
    }

    @Test
    public void oversizedBlockBecomesSequentialIndexBlocks() {
        List<KnowledgeBlock> parts = chunkForIndex("plain-long.md", SMALL);
        assertTrue(parts.size() > 1, "长文应切成多个索引块");
        for (int i = 0; i < parts.size(); i++) {
            KnowledgeBlock p = parts.get(i);
            assertEquals("ku_cccc4444#p" + (i + 1), p.id());
            assertTrue(p.isIndexBlock());
            assertEquals("ku_cccc4444", p.parentBlockId());
            assertTrue(p.body().length() <= SMALL.maxChars(), "索引块超长: " + p.body().length());
            assertTrue(p.startLine() >= 1 && p.endLine() <= 17);
        }
        String all = String.join("\n", parts.stream().map(KnowledgeBlock::body).toList());
        for (int i = 1; i <= 8; i++) {
            assertTrue(all.contains("段落" + "一二三四五六七八".charAt(i - 1) + "："), "段落丢失: " + i);
        }
    }

    /** 只有 ID 注释的前导段没有正文，不该产出索引块——否则它会顶着父块标题单独占一条检索结果。 */
    @Test
    public void markerOnlyPreambleProducesNoIndexBlock() {
        String body = "# 部署\n<!-- ku:aaaa2222 -->\n\n## 步骤\n\n" + "调整 JVM 内存参数。".repeat(40) + "\n";
        List<KnowledgeBlock> parts = chunker.chunkForIndex("demo", DESC, body, SMALL);
        assertFalse(parts.isEmpty());
        assertTrue(parts.stream().allMatch(p -> !p.body().isBlank()), parts.toString());
        assertEquals(List.of("步骤"), parts.stream().map(KnowledgeBlock::title).distinct().toList());
    }

    /** 阈值只影响索引块，知识块必须完全一致——否则调阈值就会改写原文里的 ID。 */
    @Test
    public void thresholdsDoNotChangeKnowledgeBlocks() {
        assertEquals(chunk("plain-long.md"), chunker.chunk("demo", DESC, fixture("plain-long.md"), SMALL));
        assertEquals(chunk("numbered.md"), chunker.chunk("demo", DESC, fixture("numbered.md"), SMALL));
    }

    /** 知识块只按 H1 切，但块内 H2 仍用于索引二次切分——否则整篇长块检索粒度太粗。 */
    @Test
    public void indexSplitUsesDeeperHeadingEvenWhenKnowledgeBlocksIgnoreIt() {
        String body = "# 启动服务\n<!-- ku:aaaa2222 -->\n\n执行启动脚本。\n\n## 检查日志\n\n确认无报错。\n";
        List<KnowledgeBlock> parts = chunker.chunkForIndex("demo", DESC, body,
                new ChunkProfile(false, 20, 15, 3, 1));

        assertEquals(2, parts.size(), parts.toString());
        assertEquals(List.of(DESC, "启动服务"), parts.get(0).path());
        assertTrue(parts.get(0).body().contains("执行启动脚本。"));
        assertEquals("ku_aaaa2222#p2", parts.get(1).id());
        assertEquals(List.of(DESC, "启动服务", "检查日志"), parts.get(1).path());
        assertTrue(parts.get(1).body().contains("确认无报错。"));
    }

    @Test
    public void blankLineInsideFenceDoesNotSplitCode() {
        String body = "# 标题\n\n" + "前置说明。".repeat(10)
                + "\n\n```bash\n# 甲\ncmd-a\n\n# 乙\ncmd-b\n```\n\n" + "后置说明。".repeat(10) + "\n";
        List<KnowledgeBlock> parts = chunker.chunkForIndex("demo", DESC, body,
                new ChunkProfile(false, 80, 70, 10, 1));
        String fence = "```bash\n# 甲\ncmd-a\n\n# 乙\ncmd-b\n```";
        assertTrue(parts.stream().anyMatch(p -> p.body().contains(fence)), "代码块被空行切断了");
    }

    /** 带 ID 的短块不能再并进前一块：ID 还在原文里、块却被吞掉，等于凭空丢身份。 */
    @Test
    public void shortBlockWithIdKeepsItsOwnIdentity() {
        String body = "# 标题\n\n正文内容。\n\n<!-- ku:dddd5555 -->\n\n短\n";
        List<KnowledgeBlock> blocks = chunker.chunk("demo", DESC, body, DEFAULT);
        assertEquals(2, blocks.size(), blocks.toString());
        assertEquals("ku_dddd5555", blocks.get(1).id());
        assertEquals("短", blocks.get(1).body());
    }

    @Test
    public void shortTitledBlockIsKept() {
        String body = "# 一行命令\n\n`ls`\n\n# 另一个\n\n正文。\n";
        List<KnowledgeBlock> blocks = chunker.chunk("demo", DESC, body, DEFAULT);
        assertEquals(2, blocks.size());
        assertEquals("`ls`", blocks.get(0).body());
    }

    @Test
    public void preambleBecomesUntitledBlock() {
        List<KnowledgeBlock> blocks = chunker.chunk("demo", DESC, "引言文字。\n\n# 标题\n\n正文。\n", DEFAULT);
        assertEquals(2, blocks.size());
        assertEquals(KnowledgeBlock.LEVEL_FALLBACK, blocks.get(0).level());
        assertEquals("引言文字。", blocks.get(0).title());
        assertEquals(List.of(DESC, "引言文字。"), blocks.get(0).path());
        assertEquals(1, blocks.get(0).startLine());
        assertEquals(1, blocks.get(0).endLine());
        assertEquals("标题", blocks.get(1).title());
        assertEquals(3, blocks.get(1).startLine());
    }

    @Test
    public void blocksWithoutIdsGetStableTemporaryIds() {
        List<KnowledgeBlock> blocks = chunk("h1.md");
        assertEquals("tmp_demo_1", blocks.get(0).id());
        assertEquals("tmp_demo_5", blocks.get(1).id());
        assertNotEquals(blocks.get(0).id(), blocks.get(1).id());
    }

    @Test
    public void emptyBodyYieldsNoBlocks() {
        assertEquals(List.of(), chunker.chunk("demo", DESC, null, DEFAULT));
        assertEquals(List.of(), chunker.chunk("demo", DESC, "", DEFAULT));
        assertEquals(List.of(), chunker.chunk("demo", DESC, "  \n\n", DEFAULT));
        assertEquals(List.of(), chunker.chunkForIndex("demo", DESC, "", DEFAULT));
    }

    @Test
    public void missingDescFallsBackToNoteKey() {
        List<KnowledgeBlock> blocks = chunker.chunk("demo", null, fixture("h1.md"), DEFAULT);
        assertEquals(List.of("demo", "部署步骤"), blocks.get(0).path());
    }

    @Test
    public void crlfBodyGivesSameBlocksAsLf() {
        String lf = fixture("h1.md");
        assertEquals(chunker.chunk("demo", DESC, lf, DEFAULT),
                chunker.chunk("demo", DESC, lf.replace("\n", "\r\n"), DEFAULT));
    }

    @Test
    public void fittingBlocksAreIndexedAsThemselves() {
        assertEquals(chunk("h1.md"), chunkForIndex("h1.md", DEFAULT));
    }

    /** 块状态是治理字段，必须从 ID 行一路带到 BlockMeta，否则检索过滤永远命中 0 块。 */
    @Test
    public void idLineStatusLandsInBlockMeta() {
        String body = "# 部署\n<!-- ku:aaaa2222 -->\n\n先装包。\n\n# 账号\n"
                + "<!-- ku:bbbb3333 status=deprecated -->\n\n旧口令。\n";
        List<KnowledgeBlock> blocks = chunker.chunk("demo", DESC, body, DEFAULT);

        assertEquals(2, blocks.size(), blocks.toString());
        assertEquals(BlockMeta.STATUS_DRAFT, blocks.get(0).meta().status());
        assertEquals(BlockMeta.STATUS_DEPRECATED, blocks.get(1).meta().status(), blocks.get(1).toString());
        assertEquals(BlockMeta.EMPTY, blocks.get(0).meta(), "没治理过的块仍是 EMPTY");
    }

    /** 二次切分段只是同一块的分片，状态跟着所属知识块走；认不出的值不能把块永久藏起来。 */
    @Test
    public void indexPartsInheritParentStatusAndUnknownValueFallsBackToDraft() {
        String longBody = "调整 JVM 内存参数。".repeat(40);
        String body = "# 部署\n<!-- ku:aaaa2222 status=archived -->\n\n" + longBody + "\n";
        List<KnowledgeBlock> parts = chunker.chunkForIndex("demo", DESC, body, SMALL);

        assertTrue(parts.size() > 1, "长块应被切成多段: " + parts.size());
        assertTrue(parts.stream().allMatch(p -> BlockMeta.STATUS_ARCHIVED.equals(p.meta().status())),
                parts.toString());

        List<KnowledgeBlock> typo = chunker.chunk("demo", DESC,
                "# 部署\n<!-- ku:aaaa2222 status=destoyed -->\n\n先装包。\n", DEFAULT);
        assertEquals(BlockMeta.STATUS_DRAFT, typo.get(0).meta().status());
    }

    @Test
    public void logTypeAndRawLayerBothMeanWholeDocument() {
        assertTrue(ChunkProfile.forNote(NoteDto.TYPE_LOG, NoteDto.LAYER_CURATED).wholeDoc());
        assertTrue(ChunkProfile.forNote(NoteDto.DEFAULT_NOTE_TYPE, NoteDto.LAYER_RAW).wholeDoc());
        assertFalse(ChunkProfile.forNote(NoteDto.DEFAULT_NOTE_TYPE, NoteDto.LAYER_CURATED).wholeDoc());
    }

    @Test
    public void wholeDocumentPolicyCanBeTurnedOff() {
        AppConfig cfg = AppConfig.getInstance();
        cfg.set(ConfigKeys.KB_CHUNK_LOG_WHOLE_DOC, "false");
        try {
            assertFalse(ChunkProfile.forNote(NoteDto.TYPE_LOG, NoteDto.LAYER_CURATED).wholeDoc());
        } finally {
            cfg.set(ConfigKeys.KB_CHUNK_LOG_WHOLE_DOC, "true");
        }
    }

    @Test
    public void headingMaxLevelComesFromConfig() {
        AppConfig cfg = AppConfig.getInstance();
        cfg.set(ConfigKeys.KB_CHUNK_HEADING_MAX_LEVEL, "2");
        try {
            assertEquals(2, ChunkProfile.forNote(null, null).maxHeadingLevel());
        } finally {
            cfg.set(ConfigKeys.KB_CHUNK_HEADING_MAX_LEVEL, "1");
        }
        assertEquals(1, ChunkProfile.forNote(null, null).maxHeadingLevel());
    }

    @Test
    public void onlyAtxLinesCountAsBlockTitles() {
        assertTrue(DefaultChunker.isBoundaryTitle("# 标题"));
        assertTrue(DefaultChunker.isBoundaryTitle("###### 深层标题"));
        assertFalse(DefaultChunker.isBoundaryTitle("1、环境准备"));
        assertFalse(DefaultChunker.isBoundaryTitle("2.1、检查日志"));
        assertFalse(DefaultChunker.isBoundaryTitle("普通正文"));
        assertFalse(DefaultChunker.isBoundaryTitle(null));
    }

    /** 知识笔记里已经按日期分好并写了 ID 的块不能因为改策略就丢身份——ID 行仍然钉住边界。 */
    @Test
    public void existingDateBlockIdsSurviveInKnowledgeNote() {
        String body = "# 手册\n<!-- ku:cccc4444 -->\n\n引言说明。\n\n"
                + "2024-05-01\n<!-- ku:aaaa2222 -->\n\n" + "处理告警并核对连接数上限。".repeat(3) + "\n\n"
                + "2024-05-02\n<!-- ku:bbbb3333 -->\n\n" + "重启从库并核对主从延迟。".repeat(3) + "\n";
        List<KnowledgeBlock> blocks = chunker.chunk("demo", DESC, body, DEFAULT);
        assertEquals(List.of("ku_cccc4444", "ku_aaaa2222", "ku_bbbb3333"),
                blocks.stream().map(KnowledgeBlock::id).toList());
    }

    /** 整篇单文档只是知识块口径；检索仍要能命中日志里的某一段，所以索引块照旧二次切分。 */
    @Test
    public void wholeDocumentStillSubdividesForIndex() {
        String body = "# 甲\n\n" + "处理告警并记录。".repeat(30) + "\n\n# 乙\n\n" + "重启从库并核对。".repeat(30) + "\n";
        ChunkProfile whole = new ChunkProfile(true, 200, 150, 20, 1);
        assertEquals(1, chunker.chunk("demo", DESC, body, whole).size());
        List<KnowledgeBlock> parts = chunker.chunkForIndex("demo", DESC, body, whole);
        assertTrue(parts.size() > 1, "整篇日志仍应切成多个索引块: " + parts.size());
        assertTrue(parts.stream().allMatch(KnowledgeBlock::isIndexBlock));
        assertTrue(parts.stream().allMatch(p -> p.body().length() <= whole.maxChars()));
    }
}