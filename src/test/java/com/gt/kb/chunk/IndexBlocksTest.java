package com.gt.kb.chunk;

import com.gt.NoteDto;
import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.text.IndexTextBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IndexBlocksTest {

    private static final String NOTE = """
            # 内存调优

            先看整体占用。

            ## 堆外内存

            查看 DirectByteBuffer。
            """;

    private static NoteDto note(String key, String body) {
        NoteDto n = new NoteDto();
        n.key = key;
        n.desc = "MySQL 运维";
        n.bodyMd = body;
        return n;
    }

    /** 日志笔记整篇算一个知识块，块身份沿用正文第一条 ID 行，其余 ID 行留在行范围里。 */
    private static NoteDto logNote(String key, String body) {
        NoteDto n = note(key, body);
        n.noteType = NoteDto.TYPE_LOG;
        return n;
    }

    @Test
    @DisplayName("首文档是笔记名文档，正文含 key 与描述")
    void noteDocComesFirst() {
        List<KnowledgeBlock> blocks = IndexBlocks.of(note("mysql", NOTE));
        KnowledgeBlock first = blocks.get(0);
        assertEquals("mysql" + IndexBlocks.NOTE_SUFFIX, first.id());
        assertTrue(IndexBlocks.isNoteDoc(first));
        assertEquals("mysql\nMySQL 运维", IndexTextBuilder.build(first));
        assertEquals(1, first.startLine());
    }

    @Test
    @DisplayName("私密、已删除、无 key 的笔记不产出任何文档")
    void excludedNotesYieldNothing() {
        NoteDto encrypted = note("secret", NOTE);
        encrypted.encrypted = true;
        assertTrue(IndexBlocks.of(encrypted).isEmpty());

        NoteDto deleted = note("gone", NOTE);
        deleted.deleted = true;
        assertTrue(IndexBlocks.of(deleted).isEmpty());

        assertTrue(IndexBlocks.of(note("", NOTE)).isEmpty());
        assertTrue(IndexBlocks.of(null).isEmpty());
    }

    @Test
    @DisplayName("all 聚合已退役为派生视图，不再进索引")
    void aggregateNoteIsNotIndexed() {
        assertTrue(IndexBlocks.of(note("all", "# 所有命令列表\n\n- **mysql** — MySQL 运维\n")).isEmpty());
    }

    @Test
    @DisplayName("同名标题的文档 ID 互不重复，索引文本均非空")
    void docIdsAreUniqueAndTextNonEmpty() {
        List<KnowledgeBlock> blocks = IndexBlocks.of(note("k", "# 重复\n\n甲\n\n# 重复\n\n乙\n"));
        assertEquals(blocks.size(), blocks.stream().map(KnowledgeBlock::id).distinct().count());
        assertTrue(blocks.stream().allMatch(b -> !IndexTextBuilder.build(b).isEmpty()));
        assertEquals(2, blocks.stream().filter(b -> "重复".equals(b.title())).count());
    }

    @Test
    @DisplayName("描述为空时面包屑回退用 key")
    void descFallsBackToKey() {
        NoteDto n = note("mysql", NOTE);
        n.desc = "   ";
        assertEquals("mysql", IndexBlocks.descOf(n));
        assertTrue(IndexBlocks.of(n).get(1).pathText().startsWith("mysql"));
    }

    @Test
    @DisplayName("索引块面包屑挂到知识块，小标题留在 title 里")
    void indexBlockPathPointsAtKnowledgeBlock() {
        String longBody = "配置说明。".repeat(400);
        String body = "# 部署\n<!-- ku:aaaa2222 -->\n\n## 步骤\n\n" + longBody + "\n";
        List<KnowledgeBlock> blocks = IndexBlocks.of(note("flinkcdc", body));
        List<KnowledgeBlock> pieces = blocks.stream()
                .filter(b -> b.isIndexBlock() && !IndexBlocks.isNoteDoc(b)).toList();

        assertTrue(pieces.size() > 1, "长块应被二次切分，实际 " + pieces.size());
        for (KnowledgeBlock p : pieces) {
            assertEquals("ku_aaaa2222", p.parentBlockId());
            assertEquals("部署", IndexBlocks.blockTitleOf(p), p.id());
            assertEquals("MySQL 运维 > 部署", p.pathText(), p.id());
        }
        // 小标题不能因为面包屑改挂知识块而从索引文本里消失
        assertTrue(pieces.stream().anyMatch(p -> IndexTextBuilder.build(p).contains("步骤")));
    }

    // ==================== 敏感块排除 ====================

    private static final String HOST = "# 部署\n<!-- ku:aaaa2222 -->\n\n先装包。\n";
    private static final String SECRET_TAIL = "\n\n# 账号\n<!-- ku:bbbb3333 sensitivity=secret -->\n\n口令是 hunter7。\n";

    @Test
    @DisplayName("标了敏感的知识块一个索引文档都不留，同篇别的块照常")
    void secretBlockLeavesNoIndexDoc() {
        List<KnowledgeBlock> blocks = IndexBlocks.of(note("mysql", HOST + SECRET_TAIL));

        assertTrue(blocks.stream().noneMatch(b -> b.id().startsWith("ku_bbbb3333")), blocks.toString());
        assertTrue(blocks.stream().noneMatch(b -> "ku_bbbb3333".equals(b.parentBlockId())), blocks.toString());
        assertTrue(blocks.stream().anyMatch(b -> "ku_aaaa2222".equals(b.id())
                        || "ku_aaaa2222".equals(b.parentBlockId())), "同篇其它块不该被牵连: " + blocks);
        // 笔记名文档代表整篇，它一直都在，敏感内容由 bodyForAi 在回源那一层剔
        assertEquals(1, blocks.stream().filter(IndexBlocks::isNoteDoc).count());
    }

    @Test
    @DisplayName("日志整篇一个块盖住 secret ID 行时，整块退出索引，正文不漏一个字")
    void wholeDocBlockCoveringSecretLeavesNoIndexDoc() {
        String body = "# 部署\n<!-- ku:aaaa2222 -->\n\n先装包，再核对依赖与端口。\n\n"
                + "## 账号\n<!-- ku:bbbb3333 sensitivity=secret -->\n\n口令是 hunter7。\n";

        // 基线：没标记时这段确实进了索引，说明下面那条断言不是空转
        String plain = body.replace(" sensitivity=secret", "");
        assertTrue(IndexBlocks.of(logNote("mysql", plain)).stream()
                .anyMatch(b -> IndexTextBuilder.build(b).contains("hunter7")), "未标记时该能索引到");

        assertTrue(IndexBlocks.of(logNote("mysql", body)).stream()
                .noneMatch(b -> IndexTextBuilder.build(b).contains("hunter7")), "敏感段漏进索引了");
    }

    @Test
    @DisplayName("bodyForAi 只剔敏感段，其余正文原样留给模型")
    void bodyForAiStripsMarkedRangesOnly() {
        String body = HOST + SECRET_TAIL;
        List<KnowledgeBlock> knowledge = new DefaultChunker()
                .chunk("mysql", "MySQL 运维", body, ChunkProfile.forNote(null, null));

        String stripped = IndexBlocks.bodyForAi(body, knowledge);
        assertFalse(stripped.contains("hunter7"), stripped);
        assertFalse(stripped.contains("ku:bbbb3333"), stripped);
        assertTrue(stripped.contains("先装包。"), stripped);

        // 一个标记都没有时不许动正文一个字
        assertEquals(HOST, IndexBlocks.bodyForAi(HOST, knowledge));
    }

    @Test
    @DisplayName("块列表盖不住 ID 行时，至少把那一行剔掉")
    void orphanSecretIdLineIsStillDropped() {
        String body = "# 部署\n<!-- ku:aaaa2222 -->\n\n先装包。\n\n"
                + "<!-- ku:bbbb3333 sensitivity=secret -->\n口令是 hunter7。\n";

        String stripped = IndexBlocks.bodyForAi(body, List.of());
        assertFalse(stripped.contains("ku:bbbb3333"), stripped);
        assertTrue(stripped.contains("先装包。"), stripped);
    }

    // ==================== 块状态 ====================

    private static final String DEPRECATED_TAIL =
            "\n\n# 旧集群\n<!-- ku:cccc4444 status=deprecated -->\n\n已经下线的那套地址是 10.0.0.7。\n";

    @Test
    @DisplayName("状态随 ID 行进索引文档：块还在，只是不再是给 AI 的那份")
    void statusTravelsIntoIndexDocs() {
        String body = HOST + DEPRECATED_TAIL;
        List<KnowledgeBlock> blocks = IndexBlocks.of(note("mysql", body));
        List<KnowledgeBlock> governed = blocks.stream()
                .filter(b -> "ku_cccc4444".equals(b.id())).toList();

        assertEquals(1, governed.size(), blocks.toString());
        assertEquals("deprecated", governed.get(0).meta().status());
        assertTrue(blocks.stream().filter(b -> !"ku_cccc4444".equals(b.id()))
                .allMatch(b -> "draft".equals(b.meta().status())), blocks.toString());
        // 废弃不等于删除：正文照旧留档，人还能搜到
        assertTrue(blocks.stream().anyMatch(b -> "ku_cccc4444".equals(b.id())), blocks.toString());
    }

    /** 日志整篇一个块，块身份只沿用第一条 ID 行，状态得靠行号区间跟着整块走。 */
    @Test
    @DisplayName("整篇块盖住废弃 ID 行时，整块一起按废弃处理")
    void wholeDocBlockInheritsDeprecatedIdLine() {
        String body = "# 部署\n<!-- ku:aaaa2222 -->\n\n先装包，再核对依赖与端口。\n\n"
                + "<!-- ku:cccc4444 status=deprecated -->\n已经下线的地址是 10.0.0.7。\n";

        List<KnowledgeBlock> blocks = IndexBlocks.of(logNote("mysql", body));
        List<KnowledgeBlock> hosts = blocks.stream()
                .filter(b -> b.body().contains("10.0.0.7")).toList();
        assertEquals(1, hosts.size(), "日志整篇只该有一个知识块: " + blocks);
        assertEquals("ku_aaaa2222", hosts.get(0).id(), "整篇块沿用第一条 ID 行");
        assertEquals("deprecated", hosts.get(0).meta().status(),
                "被盖住的废弃 ID 行没有连带整块: " + hosts);

        // 同一份正文、同一套切分，只去掉状态标记，整块就该是 draft
        List<KnowledgeBlock> plain = IndexBlocks.of(logNote("mysql",
                body.replace(" status=deprecated", "")));
        assertTrue(plain.stream().filter(b -> b.body().contains("10.0.0.7"))
                .allMatch(b -> "draft".equals(b.meta().status())), plain.toString());
    }

    @Test
    @DisplayName("笔记名文档不认领块状态，否则第一行是个 ID 就会让它整个消失")
    void noteDocKeepsItsOwnDraftStatus() {
        List<KnowledgeBlock> blocks = IndexBlocks.of(note("mysql",
                "# 部署\n<!-- ku:aaaa2222 -->\n\n先装包。\n" + DEPRECATED_TAIL));

        assertEquals("draft", blocks.stream().filter(IndexBlocks::isNoteDoc)
                .findFirst().orElseThrow().meta().status());
    }

    @Test
    @DisplayName("bodyForAi 连同废弃/归档段一起剔，别借着全文回源把过期知识喂给模型")
    void bodyForAiAlsoStripsRestrictedBlocks() {
        String body = HOST + DEPRECATED_TAIL;
        List<KnowledgeBlock> knowledge = new DefaultChunker()
                .chunk("mysql", "MySQL 运维", body, ChunkProfile.forNote(null, null));

        String stripped = IndexBlocks.bodyForAi(body, knowledge);
        assertFalse(stripped.contains("10.0.0.7"), stripped);
        assertFalse(stripped.contains("ku:cccc4444"), stripped);
        assertTrue(stripped.contains("先装包。"), stripped);
    }

    @Test
    @DisplayName("已验证的状态什么都不剔，只有 draft 与 verified 都不该动正文")
    void verifiedStatusDoesNotHideAnything() {
        String body = "# 部署\n<!-- ku:aaaa2222 status=verified -->\n\n先装包。\n";
        List<KnowledgeBlock> knowledge = new DefaultChunker()
                .chunk("mysql", "MySQL 运维", body, ChunkProfile.forNote(null, null));

        assertEquals(body, IndexBlocks.bodyForAi(body, knowledge));
        assertEquals("verified", knowledge.get(0).meta().status());
    }

    @Test
    @DisplayName("超长知识块里的不同小节各自保留 title，作为归并身份的第二个维度")
    void distinctSectionsKeepTheirOwnTitles() {
        String longBody = "安装步骤说明。".repeat(400);
        // 两个 H1 才能让主切分级停在 H1，两个 H2 沦为超长块内部的小节
        String body = "# 安装\n\n" + longBody + "\n\n## 配置shovel\n\n开启插件。\n\n## 创建用户\n\n添加账号。\n"
                + "\n# 卸载\n\n卸载说明。\n";
        List<KnowledgeBlock> blocks = IndexBlocks.of(note("rabbitmq", body)).stream()
                .filter(b -> !IndexBlocks.isNoteDoc(b)).toList();
        List<String> titles = blocks.stream().map(KnowledgeBlock::title).distinct().toList();

        assertTrue(titles.contains("配置shovel"), "实际 title: " + titles);
        assertTrue(titles.contains("创建用户"), "实际 title: " + titles);
        // 这两个小节是超长块「安装」的二次切分段，面包屑仍统一挂在知识块上
        for (KnowledgeBlock b : blocks) {
            if ("配置shovel".equals(b.title()) || "创建用户".equals(b.title())) {
                assertTrue(b.isIndexBlock(), b.id());
                assertEquals("安装", IndexBlocks.blockTitleOf(b), b.id());
            }
        }
    }

    // ==================== 按 ID 直接取块的可见性 ====================

    private static List<KnowledgeBlock> knowledge(String body) {
        return new DefaultChunker().chunk("mysql", "MySQL 运维", body, ChunkProfile.forNote(null, null));
    }

    private static KnowledgeBlock byId(List<KnowledgeBlock> blocks, String id) {
        return blocks.stream().filter(b -> id.equals(b.id())).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("进了索引的块按 ID 也取得到：检索与直取共用一套判定")
    void indexedBlocksAreVisibleToAi() {
        String body = HOST + "\n\n# 慢查询\n<!-- ku:cccc4444 status=verified -->\n\n看执行计划。\n";
        List<KnowledgeBlock> indexed = IndexBlocks.of(note("mysql", body)).stream()
                .filter(b -> !IndexBlocks.isNoteDoc(b)).toList();

        assertFalse(indexed.isEmpty(), "基线：这篇该有块进索引");
        for (KnowledgeBlock b : indexed) {
            assertTrue(IndexBlocks.visibleToAi(b, body), "索引里有却直取不到: " + b.id());
        }
    }

    @Test
    @DisplayName("敏感、废弃、归档的块猜对 ID 也取不到")
    void secretAndRestrictedBlocksAreNotVisibleToAi() {
        String body = HOST + SECRET_TAIL
                + "\n\n# 旧集群\n<!-- ku:cccc4444 status=deprecated -->\n\n已经下线的地址。\n"
                + "\n\n# 归档\n<!-- ku:dddd5555 status=archived -->\n\n归档内容。\n";
        List<KnowledgeBlock> blocks = knowledge(body);

        for (String id : new String[] {"ku_bbbb3333", "ku_cccc4444", "ku_dddd5555"}) {
            assertFalse(IndexBlocks.visibleToAi(byId(blocks, id), body), id);
        }
        assertTrue(IndexBlocks.visibleToAi(byId(blocks, "ku_aaaa2222"), body), "同篇干净块不该被牵连");
        // 基线：摘掉标记后这三块都可见，说明上面的断言不是空转
        String plain = body.replace(" sensitivity=secret", "").replace(" status=deprecated", "")
                .replace(" status=archived", "");
        List<KnowledgeBlock> plainBlocks = knowledge(plain);
        for (String id : new String[] {"ku_bbbb3333", "ku_cccc4444", "ku_dddd5555"}) {
            assertTrue(IndexBlocks.visibleToAi(byId(plainBlocks, id), plain), id);
        }
    }

    @Test
    @DisplayName("敏感块两条路都不漏：直取侧邻居正文不含它，索引侧它自己不产出文档")
    void secretBlockNeverLeaksThroughEitherPath() {
        String body = "# 部署\n<!-- ku:aaaa2222 -->\n\n" + "先装包，再核对依赖与端口。".repeat(30)
                + "\n\n## 账号\n<!-- ku:bbbb3333 sensitivity=secret -->\n\n口令是 hunter7。\n";
        List<KnowledgeBlock> blocks = knowledge(body);
        KnowledgeBlock host = byId(blocks, "ku_aaaa2222");

        // 块目录存的是未归并的知识块，邻居正文到敏感块 ID 行为止，所以它自己仍可见
        assertTrue(IndexBlocks.visibleToAi(host, body));
        assertFalse(host.body().contains("hunter7"), host.body());
        assertFalse(IndexBlocks.visibleToAi(byId(blocks, "ku_bbbb3333"), body));
        // 索引侧敏感块整块退出：两条路都不会把敏感段交出去
        assertTrue(IndexBlocks.of(note("mysql", body)).stream()
                .noneMatch(b -> IndexTextBuilder.build(b).contains("hunter7")), "敏感段漏进索引了");
    }

    @Test
    @DisplayName("笔记名文档不是知识块，直取一律不认；null 也不抛")
    void noteDocAndNullAreNeverVisible() {
        String body = HOST;
        KnowledgeBlock noteDoc = IndexBlocks.of(note("mysql", body)).get(0);

        assertTrue(IndexBlocks.isNoteDoc(noteDoc));
        assertFalse(IndexBlocks.visibleToAi(noteDoc, body));
        assertFalse(IndexBlocks.visibleToAi(null, body));
    }

    @Test
    @DisplayName("draft 与 verified 都可见，正文为 null 时按空正文判定")
    void draftAndVerifiedStayVisible() {
        String body = "# 部署\n<!-- ku:aaaa2222 -->\n\n先装包。\n";
        KnowledgeBlock draft = byId(knowledge(body), "ku_aaaa2222");

        assertTrue(IndexBlocks.visibleToAi(draft, body));
        assertTrue(IndexBlocks.visibleToAi(draft, null));
        String verified = body.replace("<!-- ku:aaaa2222 -->", "<!-- ku:aaaa2222 status=verified -->");
        assertTrue(IndexBlocks.visibleToAi(byId(knowledge(verified), "ku_aaaa2222"), verified));
    }

    // ==================== 分级敏感度：high 挡 AI，不挡人 ====================

    private static final String HIGH_BODY = "# 部署\n<!-- ku:aaaa2222 -->\n\n"
            + "先装包，再核对依赖与端口，最后确认服务能起来。\n"
            + "\n# 账号\n<!-- ku:bbbb3333 sensitivity=high -->\n\n口令是 hunter7，只给值班人。\n";

    @Test
    @DisplayName("high 块仍进索引（人档位搜得到），但索引文档带上 high 供查询期排除")
    void highBlocksStayIndexedButCarryTheLevel() {
        List<KnowledgeBlock> indexed = IndexBlocks.of(note("mysql", HIGH_BODY)).stream()
                .filter(b -> !IndexBlocks.isNoteDoc(b)).toList();

        assertTrue(indexed.stream().anyMatch(b -> b.id().startsWith("ku_bbbb3333")),
                "high 不该像 secret 那样整块退出索引: " + indexed);
        for (KnowledgeBlock b : indexed) {
            if (b.parentBlockId().equals("ku_bbbb3333")) {
                assertEquals(BlockMeta.SENS_HIGH, b.meta().sensitivity(), b.id());
            } else {
                assertEquals(BlockMeta.SENS_NONE, b.meta().sensitivity(), b.id());
            }
        }
    }

    @Test
    @DisplayName("high 块猜对 ID 也取不到，同篇干净块不受牵连")
    void highBlocksAreNotVisibleToAi() {
        List<KnowledgeBlock> blocks = knowledge(HIGH_BODY);

        assertFalse(IndexBlocks.visibleToAi(byId(blocks, "ku_bbbb3333"), HIGH_BODY));
        assertTrue(IndexBlocks.visibleToAi(byId(blocks, "ku_aaaa2222"), HIGH_BODY));
        // 基线：摘掉标记后它可见，说明上面的断言不是空转
        String plain = HIGH_BODY.replace(" sensitivity=high", "");
        assertTrue(IndexBlocks.visibleToAi(byId(knowledge(plain), "ku_bbbb3333"), plain));
    }

    @Test
    @DisplayName("命中笔记名文档回源全文时，high 段与 secret 段一样被剔掉")
    void bodyForAiStripsHighRanges() {
        String stripped = IndexBlocks.bodyForAi(HIGH_BODY, knowledge(HIGH_BODY));

        assertFalse(stripped.contains("hunter7"), stripped);
        assertFalse(stripped.contains("sensitivity=high"), stripped);
        assertTrue(stripped.contains("先装包"), "干净段不该被牵连: " + stripped);
    }

    @Test
    @DisplayName("整篇块盖住 high ID 行时，索引侧整块判 high，不会凭第一条 ID 行漏出去")
    void wholeDocBlockInheritsHighIdLine() {
        String body = "# 部署\n<!-- ku:aaaa2222 -->\n\n先装包，再核对依赖与端口。\n\n"
                + "<!-- ku:bbbb3333 sensitivity=high -->\n口令是 hunter7。\n";

        List<KnowledgeBlock> indexed = IndexBlocks.of(logNote("mysql", body)).stream()
                .filter(b -> !IndexBlocks.isNoteDoc(b)).toList();
        assertEquals(1, indexed.size(), indexed.toString());
        assertEquals("ku_aaaa2222", indexed.get(0).id(), "整篇块沿用第一条 ID 行");
        assertEquals(BlockMeta.SENS_HIGH, indexed.get(0).meta().sensitivity(),
                "整块没被标 high，等于给合并开了一条漏明文的口子: " + indexed);
        assertFalse(IndexBlocks.bodyForAi(body, knowledge(body)).contains("hunter7"));
    }

    @Test
    @DisplayName("medium 不影响可见性：它靠出口打码，不靠排除")
    void mediumStaysVisible() {
        String body = "# 拓扑\n<!-- ku:aaaa2222 sensitivity=medium -->\n\n主库 192.168.1.10，从库另算。\n";

        assertTrue(IndexBlocks.visibleToAi(byId(knowledge(body), "ku_aaaa2222"), body));
        assertEquals(BlockMeta.SENS_MEDIUM,
                byId(knowledge(body), "ku_aaaa2222").meta().sensitivity());
    }
}