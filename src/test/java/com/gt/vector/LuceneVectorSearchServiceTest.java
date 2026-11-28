package com.gt.vector;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.kb.chunk.IndexBlocks;
import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.BlockVector;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.repo.BlockCatalog;
import com.gt.kb.repo.SingleFileBlockRepository;
import com.gt.kb.search.RrfFusion.Channel;
import com.gt.kb.search.SearchFilter;
import com.gt.kb.search.SearchProfile;
import com.gt.kb.text.IndexTextBuilder;
import com.gt.storage.NoteFileStorage;
import com.gt.vector.LuceneVectorSearchService.BlockState;
import com.gt.vector.LuceneVectorSearchService.IndexedBlock;
import com.gt.vector.LuceneVectorSearchService.VectorSearchResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全部在 @TempDir 上跑，向量由 {@link CountingEmbedder} 确定性生成，
 * 不加载 ONNX 模型，也不碰仓库根的 notes / vector_index。
 */
class LuceneVectorSearchServiceTest {

    private static final String NOTE = """
            # 内存调优

            先看整体占用。

            ## 堆外内存

            查看 DirectByteBuffer。

            ## 元空间

            调整 MetaspaceSize。
            """;

    @TempDir
    Path tempDir;

    private CountingEmbedder embedder;
    private LuceneVectorSearchService svc;
    private Path indexDir;

    @BeforeEach
    void setUp() {
        embedder = new CountingEmbedder();
        indexDir = tempDir.resolve("vector_index");
        svc = new LuceneVectorSearchService(embedder);
        svc.initialize(indexDir);
        assertTrue(svc.isAvailable(), svc.getErrorMessage());
    }

    @AfterEach
    void tearDown() {
        svc.close();
    }

    private static NoteDto note(String key, String body) {
        NoteDto n = new NoteDto();
        n.key = key;
        n.desc = "MySQL 运维";
        n.bodyMd = body;
        return n;
    }

    // ==================== 结构版本 ====================

    @Test
    @DisplayName("新索引判为结构过期，落盘版本后重开不再过期")
    void schemaVersionPersisted() {
        assertTrue(svc.isSchemaOutdated());
        svc.markSchemaCurrent();
        assertFalse(svc.isSchemaOutdated());
        svc.close();

        LuceneVectorSearchService reopened = new LuceneVectorSearchService(embedder);
        reopened.initialize(indexDir);
        try {
            assertTrue(reopened.isAvailable(), reopened.getErrorMessage());
            assertFalse(reopened.isSchemaOutdated());
        } finally {
            reopened.close();
        }
    }

    @Test
    @DisplayName("旧版本索引启动时判为过期，触发全量重建")
    void oldSchemaIsOutdated() throws Exception {
        Path old = tempDir.resolve("v2_index");
        Files.createDirectories(old);
        Files.writeString(old.resolve(".schema_version"), "2");

        LuceneVectorSearchService legacy = new LuceneVectorSearchService(embedder);
        legacy.initialize(old);
        try {
            assertTrue(legacy.isAvailable(), legacy.getErrorMessage());
            assertTrue(legacy.isSchemaOutdated());
        } finally {
            legacy.close();
        }
    }

    // ==================== 双端并发抢写锁 ====================

    @Test
    @DisplayName("抢不到写锁且盘上还没有任何提交时只读也开不起来，退回原来的抢锁报错")
    void contendedWriteLockIsNamed() {
        // 桌面端和网页端指向同一个 vector_index，Lucene 只让一个开 IndexWriter。
        // 晚起的那个必须知道自己是「没锁」而不是「索引空」，否则使用者只会觉得搜索变笨了。
        // 这里 setUp 建的是空索引，对端一次提交都没有，只读没有快照可开。
        LuceneVectorSearchService later = new LuceneVectorSearchService(embedder);
        later.initialize(indexDir);
        try {
            assertFalse(later.isAvailable());
            assertFalse(later.isReadOnly());
            assertTrue(later.isLockContended(), later.getErrorMessage());
            assertTrue(later.getErrorMessage().contains("写锁"), later.getErrorMessage());
        } finally {
            later.close();
        }
    }

    @Test
    @DisplayName("对端释放写锁后重试初始化即可接上，不必重启进程")
    void retryInitializeAfterPeerReleases() {
        LuceneVectorSearchService later = new LuceneVectorSearchService(embedder);
        later.initialize(indexDir);
        assertFalse(later.isAvailable());
        assertTrue(later.isLockContended(), later.getErrorMessage());

        svc.close();
        later.initialize(indexDir);
        try {
            assertTrue(later.isAvailable(), later.getErrorMessage());
            assertFalse(later.isReadOnly());
            assertFalse(later.isLockContended());
            assertNull(later.getErrorMessage());
        } finally {
            later.close();
        }
    }

    @Test
    @DisplayName("对端已提交索引时抢不到写锁的一端以只读接入，三路检索照常出结果")
    void readOnlyFallbackKeepsSearchWorking() {
        NoteDto n = note("mysql", NOTE);
        List<KnowledgeBlock> blocks = IndexBlocks.of(n);
        svc.indexNote(n, blocks);

        LuceneVectorSearchService later = new LuceneVectorSearchService(embedder);
        later.initialize(indexDir);
        try {
            assertTrue(later.isAvailable(), later.getErrorMessage());
            assertTrue(later.isReadOnly());
            assertNull(later.getErrorMessage());
            assertEquals(blocks.size(), later.getIndexedCount());
            assertTrue(later.search("元空间 MetaspaceSize", 10).stream()
                            .anyMatch(r -> "mysql".equals(r.noteKey)),
                    "只读端读不到对端提交的索引: " + later.search("元空间 MetaspaceSize", 10));
        } finally {
            later.close();
        }
    }

    @Test
    @DisplayName("只读端写索引是空操作，既不落盘也不影响写入端那一份")
    void readOnlyWritesAreNoOps() {
        NoteDto peer = note("mysql", NOTE);
        svc.indexNote(peer, IndexBlocks.of(peer));

        LuceneVectorSearchService later = new LuceneVectorSearchService(embedder);
        later.initialize(indexDir);
        try {
            assertTrue(later.isReadOnly(), later.getErrorMessage());
            int before = later.getIndexedCount();

            NoteDto own = note("docker", DOCKER);
            later.indexNote(own, IndexBlocks.of(own));
            later.removeNoteIndex("mysql");
            later.clearAll();

            assertEquals(before, later.getIndexedCount());
            assertEquals(before, svc.getIndexedCount());
            assertTrue(svc.getIndexedBlocks("docker").isEmpty(), "只读端不该把笔记写进对端的索引");
        } finally {
            later.close();
        }
    }

    @Test
    @DisplayName("只读端按节流刷新 reader，能看见对端后续提交的笔记")
    void readOnlySeesLaterPeerCommits() {
        // 只读端没有 writer，没人调 refreshReader，靠 search 里的节流重开才能跟上对端的 commit。
        AppConfig.getInstance().set(ConfigKeys.INDEX_READONLY_REFRESH_MS, "0");
        LuceneVectorSearchService later = new LuceneVectorSearchService(embedder);
        try {
            NoteDto peer = note("mysql", NOTE);
            List<KnowledgeBlock> peerBlocks = IndexBlocks.of(peer);
            svc.indexNote(peer, peerBlocks);

            later.initialize(indexDir);
            assertTrue(later.isReadOnly(), later.getErrorMessage());
            assertEquals(peerBlocks.size(), later.getIndexedCount());
            assertFalse(keysOf(later.search("docker run", 10)).contains("docker"));

            NoteDto added = note("docker", DOCKER);
            List<KnowledgeBlock> addedBlocks = IndexBlocks.of(added);
            svc.indexNote(added, addedBlocks);

            // 刷新挂在 search 上，所以先验结果再验数量；KNN 总会返回最近邻，看的是「有没有 docker」
            assertTrue(keysOf(later.search("docker run", 10)).contains("docker"),
                    "对端提交后只读端仍看不见: " + later.search("docker run", 10));
            assertEquals(peerBlocks.size() + addedBlocks.size(), later.getIndexedCount());
        } finally {
            later.close();
            AppConfig.getInstance().set(ConfigKeys.INDEX_READONLY_REFRESH_MS, null);
        }
    }

    @Test
    @DisplayName("对端退出后 retryWritable 升回可写，本端保存重新进索引")
    void retryWritableUpgradesToWriter() {
        NoteDto peer = note("mysql", NOTE);
        svc.indexNote(peer, IndexBlocks.of(peer));

        LuceneVectorSearchService later = new LuceneVectorSearchService(embedder);
        later.initialize(indexDir);
        assertTrue(later.isReadOnly(), later.getErrorMessage());

        svc.close();
        later.retryWritable();
        try {
            assertTrue(later.isAvailable(), later.getErrorMessage());
            assertFalse(later.isReadOnly());
            assertFalse(later.isLockContended());
            assertNull(later.getErrorMessage());

            NoteDto own = note("docker", DOCKER);
            later.indexNote(own, IndexBlocks.of(own));
            assertFalse(later.getIndexedBlocks("docker").isEmpty(), "升回可写后仍然写不进索引");
        } finally {
            later.close();
        }
    }

    /** 命中结果里的笔记 key 集合，用于断言「看得见/看不见某篇」。 */
    private static List<String> keysOf(List<VectorSearchResult> results) {
        return results.stream().map(r -> r.noteKey).distinct().toList();
    }

    // ==================== 写入与差量 ====================
    @Test
    @DisplayName("一篇笔记落成笔记名文档 + 各索引块，doc_id 就是块 ID")
    void writesNoteDocAndBlocks() {
        NoteDto n = note("mysql", NOTE);
        List<KnowledgeBlock> blocks = IndexBlocks.of(n);
        svc.indexNote(n, blocks);

        assertEquals(blocks.size(), svc.getIndexedCount());
        Map<String, BlockState> indexed = svc.getIndexedBlocks("mysql");
        assertEquals(blocks.size(), indexed.size());
        for (KnowledgeBlock b : blocks) {
            assertEquals(b.contentHash(), indexed.get(b.id()).contentHash(), b.id());
        }
    }

    @Test
    @DisplayName("内容未变化时一次 embed 都不做")
    void unchangedNoteSkipsEmbedding() {
        NoteDto n = note("mysql", NOTE);
        svc.indexNote(n, IndexBlocks.of(n));
        embedder.embedded.clear();

        svc.indexNote(n, IndexBlocks.of(n));
        assertTrue(embedder.embedded.isEmpty(), embedder.embedded.toString());
    }

    @Test
    @DisplayName("只改一个块，只重算那一个块")
    void onlyChangedBlockIsReEmbedded() {
        NoteDto n = note("mysql", NOTE);
        svc.indexNote(n, IndexBlocks.of(n));
        embedder.embedded.clear();

        n.bodyMd = NOTE.replace("调整 MetaspaceSize。", "调整 MetaspaceSize 与 ReservedCodeCacheSize。");
        List<KnowledgeBlock> blocks = IndexBlocks.of(n);
        svc.indexNote(n, blocks);

        assertEquals(1, embedder.embedded.size(), embedder.embedded.toString());
        assertTrue(embedder.embedded.get(0).contains("元空间"), embedder.embedded.get(0));
        assertEquals(blocks.size(), svc.getIndexedCount());
    }

    @Test
    @DisplayName("删掉一个块，它的文档从索引消失，其余块不重算")
    void removedBlockIsDeleted() {
        // 用已迁移的笔记：原文 ID 不随行号变化，才能断言"其余块没动"。
        // 每个块都有自己的 H1，删掉最后一块不会动到前面块的行范围。
        String migrated = """
                # 内存调优
                <!-- ku:aaaa2222 -->

                先看整体占用。

                # 堆外内存
                <!-- ku:bbbb3333 -->

                查看 DirectByteBuffer。

                # 元空间
                <!-- ku:cccc4444 -->

                调整 MetaspaceSize。
                """;
        NoteDto n = note("mysql", migrated);
        svc.indexNote(n, IndexBlocks.of(n));
        int before = svc.getIndexedCount();
        embedder.embedded.clear();

        n.bodyMd = migrated.substring(0, migrated.indexOf("# 元空间"));
        List<KnowledgeBlock> blocks = IndexBlocks.of(n);
        svc.indexNote(n, blocks);

        assertEquals(before - 1, svc.getIndexedCount());
        assertEquals(blocks.size(), svc.getIndexedCount());
        assertFalse(svc.getIndexedBlocks("mysql").containsKey("ku_cccc4444"));
        assertTrue(embedder.embedded.isEmpty(), embedder.embedded.toString());
    }

    @Test
    @DisplayName("全量重建按 doc_id 覆盖，重复写入不产生重复文档")
    void batchWriteOverwritesByDocId() {
        NoteDto n = note("mysql", NOTE);
        List<KnowledgeBlock> blocks = IndexBlocks.of(n);
        List<IndexedBlock> batch = blocks.stream()
                .map(b -> new IndexedBlock(n, b, CountingEmbedder.vectorOf(IndexTextBuilder.build(b))))
                .toList();

        svc.batchWriteWithVectors(null, batch);
        svc.batchWriteWithVectors(null, batch);
        assertEquals(blocks.size(), svc.getIndexedCount());
    }

    // ==================== 笔记级分类 ====================

    @Test
    @DisplayName("块正文没变但笔记分类变了，整篇重算并刷新过滤字段")
    void noteMetaChangeForcesReIndex() {
        NoteDto n = note("mysql", NOTE);
        n.visibility = NoteDto.VISIBILITY_AI;
        List<KnowledgeBlock> blocks = IndexBlocks.of(n);
        svc.indexNote(n, blocks);
        Map<String, BlockState> before = svc.getIndexedBlocks("mysql");
        embedder.embedded.clear();

        // 个人域不允许 ai 可见，effectiveVisibility 回落 human
        n.domain = NoteDto.DOMAIN_PERSONAL;
        svc.indexNote(n, IndexBlocks.of(n));

        assertEquals(blocks.size(), embedder.embedded.size(), embedder.embedded.toString());
        Map<String, BlockState> after = svc.getIndexedBlocks("mysql");
        for (KnowledgeBlock b : blocks) {
            assertEquals(before.get(b.id()).contentHash(), after.get(b.id()).contentHash(), b.id());
            assertNotEquals(before.get(b.id()).noteMeta(), after.get(b.id()).noteMeta(), b.id());
            assertTrue(after.get(b.id()).noteMeta().endsWith(NoteDto.VISIBILITY_HUMAN),
                    after.get(b.id()).noteMeta());
        }
    }

    /**
     * 状态只写在 ID 行上，正文一个字没动，content_hash 也就不变。
     * 差异判断若只看内容，标了 deprecated 的块会带着旧过滤字段一直留在索引里，改状态等于没改。
     */
    @Test
    @DisplayName("只改块状态、正文不动，也要重算那一个块并刷新过滤字段")
    void statusOnlyChangeForcesReIndex() {
        String migrated = """
                # 内存调优
                <!-- ku:aaaa2222 -->

                先看整体占用。

                # 堆外内存
                <!-- ku:bbbb3333 -->

                查看 DirectByteBuffer。

                # 元空间
                <!-- ku:cccc4444 -->

                调整 MetaspaceSize。
                """;
        NoteDto n = note("mysql", migrated);
        List<KnowledgeBlock> blocks = IndexBlocks.of(n);
        svc.indexNote(n, blocks);
        Map<String, BlockState> before = svc.getIndexedBlocks("mysql");
        embedder.embedded.clear();

        n.bodyMd = migrated.replace("<!-- ku:cccc4444 -->", "<!-- ku:cccc4444 status=deprecated -->");
        svc.indexNote(n, IndexBlocks.of(n));

        assertEquals(1, embedder.embedded.size(), embedder.embedded.toString());
        Map<String, BlockState> after = svc.getIndexedBlocks("mysql");
        assertEquals(BlockMeta.STATUS_DEPRECATED, after.get("ku_cccc4444").status());
        assertEquals(BlockMeta.STATUS_DRAFT, after.get("ku_bbbb3333").status(), "其余块不该被牵连");
        assertEquals(before.get("ku_cccc4444").contentHash(), after.get("ku_cccc4444").contentHash(),
                "正文没变，hash 不该跟着变");
    }

    @Test
    @DisplayName("笔记转为私密后旧索引整体删除，标题摘要不留明文")
    void encryptingNoteClearsItsDocs() {
        NoteDto n = note("mysql", NOTE);
        svc.indexNote(n, IndexBlocks.of(n));
        assertTrue(svc.getIndexedCount() > 0);

        n.encrypted = true;
        svc.indexNote(n, IndexBlocks.of(n));

        assertEquals(0, svc.getIndexedCount());
        assertTrue(svc.getIndexedBlocks("mysql").isEmpty());
    }

    // ==================== 检索结果 ====================

    @Test
    @DisplayName("命中块带回 blockId、面包屑和行号，可直接跳转")
    void searchReturnsBlockLocation() {
        // 默认只按 H1 切，这篇整篇一块；把上限放到 2 才有独立的「元空间」块可断言行号
        AppConfig.getInstance().set(ConfigKeys.KB_CHUNK_HEADING_MAX_LEVEL, "2");
        try {
            NoteDto n = note("mysql", NOTE);
            List<KnowledgeBlock> blocks = IndexBlocks.of(n);
            svc.indexNote(n, blocks);

            List<VectorSearchResult> results = svc.search("元空间 MetaspaceSize", 10);
            assertFalse(results.isEmpty());
            VectorSearchResult hit = results.stream()
                    .filter(r -> "元空间".equals(r.h1Title)).findFirst().orElseThrow();
            KnowledgeBlock expected = blocks.stream()
                    .filter(b -> "元空间".equals(b.title())).findFirst().orElseThrow();

            assertEquals("mysql", hit.noteKey);
            assertEquals("MySQL 运维", hit.noteDesc);
            assertEquals(expected.parentBlockId(), hit.blockId);
            assertEquals(expected.pathText(), hit.path);
            assertEquals(expected.startLine(), hit.startLine);
            assertTrue(hit.startLine > 1);
            assertTrue(hit.content.contains("MetaspaceSize"), hit.content);
        } finally {
            AppConfig.getInstance().set(ConfigKeys.KB_CHUNK_HEADING_MAX_LEVEL, null);
        }
    }

    @Test
    @DisplayName("笔记名文档的 blockId 为空，UI 据此不显示块标题")
    void noteDocHasEmptyBlockId() {
        NoteDto n = note("mysql", NOTE);
        svc.indexNote(n, IndexBlocks.of(n));

        List<VectorSearchResult> results = svc.search("mysql", 10);
        VectorSearchResult noteHit = results.stream()
                .filter(r -> r.blockId.isEmpty()).findFirst().orElseThrow();
        assertEquals("mysql", noteHit.noteKey);
        assertEquals(1, noteHit.startLine);
    }

    @Test
    @DisplayName("同一小节被切成多段时归并成一条，标题取知识块标题")
    void indexBlocksMergeIntoKnowledgeBlock() {
        String longBody = "调整 JVM 内存参数。".repeat(400);
        NoteDto n = note("flinkcdc", "# 部署\n<!-- ku:aaaa2222 -->\n\n## 步骤\n\n" + longBody
                + "\n\n# 启动\n<!-- ku:bbbb3333 -->\n\n启动任务。\n");
        List<KnowledgeBlock> blocks = IndexBlocks.of(n);
        assertTrue(blocks.stream().filter(b -> b.isIndexBlock() && !IndexBlocks.isNoteDoc(b)).count() > 1);
        svc.indexNote(n, blocks);

        List<VectorSearchResult> results = svc.search("JVM 内存参数 部署 步骤", 10);
        List<VectorSearchResult> deployed = results.stream()
                .filter(r -> "ku_aaaa2222".equals(r.blockId)).toList();
        assertEquals(1, deployed.size(), "同一知识块只应出现一条: " + results);
        assertEquals("部署", deployed.get(0).h1Title);
        assertEquals("MySQL 运维 > 部署", deployed.get(0).path);
    }

    @Test
    @DisplayName("超长知识块里的不同小节各自成一条结果，低分小节不被兄弟段挤掉")
    void distinctSectionsAreNotMergedAway() {
        String longBody = "调整 JVM 内存参数。".repeat(400);
        NoteDto n = note("rabbitmq", "# 安装\n<!-- ku:aaaa2222 -->\n\n" + longBody
                + "\n\n## 配置shovel\n\n开启 rabbitmq_shovel 插件，也要调整 JVM 内存参数。\n");
        svc.indexNote(n, IndexBlocks.of(n));

        // 父块正文段和 shovel 段都含查询词：按父块归并只剩一条，按小节归并才是两条
        List<VectorSearchResult> both = svc.search("JVM 内存参数", 10).stream()
                .filter(r -> "ku_aaaa2222".equals(r.blockId)).toList();
        assertEquals(2, both.size(), "小节被父块归并掉了: " + both);
        assertNotEquals(both.get(0).sectionTitle, both.get(1).sectionTitle, both.toString());
        assertTrue(both.stream().anyMatch(r -> "配置shovel".equals(r.sectionTitle)), both.toString());

        VectorSearchResult shovel = svc.search("配置shovel", 10).stream()
                .filter(r -> "配置shovel".equals(r.sectionTitle)).findFirst()
                .orElseThrow(() -> new AssertionError("小节没出现: " + svc.search("配置shovel", 10)));
        assertEquals("ku_aaaa2222", shovel.blockId);
        assertEquals("安装", shovel.h1Title);
        assertTrue(shovel.content.contains("rabbitmq_shovel"), shovel.content);
    }

    @Test
    @DisplayName("AI 档位回源取完整块正文并带更新时间，人档位仍是摘要")
    void aiProfileReturnsFullBodyAndProvenance() {
        String longBody = "调整 JVM 内存参数。".repeat(400);
        NoteDto n = note("rabbitmq", "# 安装\n<!-- ku:aaaa2222 -->\n\n" + longBody
                + "\n\n## 配置shovel\n\n开启 rabbitmq_shovel 插件。\n");
        n.id = UUID.randomUUID().toString();
        n.updatedAt = 1_700_000_000_000L;
        n.visibility = NoteDto.VISIBILITY_AI;

        NoteFileStorage storage = new NoteFileStorage(tempDir.toString());
        storage.saveToFile(n);
        svc.indexNote(n, IndexBlocks.of(n));

        // 未注入块仓库时退回摘要，检索本身不受影响
        assertTrue(aiShovel().content.length() <= 203, "没注入仓库就不该有完整正文");

        BlockCatalog catalog = new BlockCatalog(tempDir.resolve("kb.db").toString());
        try (SingleFileBlockRepository repo = new SingleFileBlockRepository(storage, catalog)) {
            svc.setBlockRepository(repo);
            VectorSearchResult ai = aiShovel();
            assertTrue(ai.content.contains("rabbitmq_shovel"), ai.content);
            assertTrue(ai.content.length() > longBody.length(),
                    "应取到整块正文而非摘要，实际长度 " + ai.content.length());
            assertEquals(1_700_000_000_000L, ai.updatedAt);
            assertEquals("rabbitmq", ai.noteKey);
            assertEquals("安装", ai.h1Title);
            assertTrue(ai.startLine > 0, "行号 " + ai.startLine);
            assertEquals("ku_aaaa2222", ai.blockId);
        }

        VectorSearchResult human = svc.search("配置shovel", 10).stream()
                .filter(r -> "配置shovel".equals(r.sectionTitle)).findFirst().orElseThrow();
        assertTrue(human.content.length() <= 203, "人档位仍应是摘要: " + human.content.length());
    }

    private VectorSearchResult aiShovel() {
        return svc.search("配置shovel", 10, SearchProfile.AI, SearchFilter.forProfile(SearchProfile.AI))
                .stream().filter(r -> "配置shovel".equals(r.sectionTitle)).findFirst()
                .orElseThrow(() -> new AssertionError("AI 档位没命中小节"));
    }

    // ==================== 敏感块不进检索 ====================

    @Test
    @DisplayName("标了敏感的块三路都搜不到，AI 档位回源的整篇正文里也没有它")
    void secretBlockIsInvisibleToEveryChannelAndToAiBody() {
        String body = "# 部署\n<!-- ku:aaaa2222 -->\n\n" + "先装包，再核对依赖、端口与日志目录。".repeat(30)
                + "\n\n# 账号\n<!-- ku:bbbb3333 -->\n\n" + "数据库口令是 hunter7，连接串写在这里。".repeat(30) + "\n";
        String marked = body.replace("<!-- ku:bbbb3333 -->", "<!-- ku:bbbb3333 sensitivity=secret -->");

        NoteDto n = note("mysql", body);
        n.id = UUID.randomUUID().toString();
        n.visibility = NoteDto.VISIBILITY_AI;
        NoteFileStorage storage = new NoteFileStorage(tempDir.toString());
        storage.saveToFile(n);
        svc.indexNote(n, IndexBlocks.of(n));

        // 基线：没标记时这段确实搜得到，下面那些断言才不是空转
        List<VectorSearchResult> baseline = svc.search("hunter7 数据库口令", 10);
        assertTrue(baseline.stream().anyMatch(r -> r.content != null && r.content.contains("hunter7")),
                "基线没立住: " + baseline);

        n.bodyMd = marked;
        storage.saveToFile(n);
        svc.indexNote(n, IndexBlocks.of(n));

        for (SearchProfile profile : List.of(SearchProfile.HUMAN, SearchProfile.AI)) {
            List<VectorSearchResult> hits = svc.search("hunter7 数据库口令", 10, profile,
                    SearchFilter.forProfile(profile));
            assertTrue(hits.stream().noneMatch(r -> "ku_bbbb3333".equals(r.blockId)), profile + " " + hits);
            assertTrue(hits.stream().noneMatch(r -> r.content != null && r.content.contains("hunter7")),
                    profile + " 的结果里漏出了敏感正文: " + hits);
        }

        // 命中笔记名文档等于命中整篇，回源这条路绕开了索引，必须再剔一次
        BlockCatalog catalog = new BlockCatalog(tempDir.resolve("kb.db").toString());
        try (SingleFileBlockRepository repo = new SingleFileBlockRepository(storage, catalog)) {
            svc.setBlockRepository(repo);
            VectorSearchResult noteHit = svc.search("mysql", 10, SearchProfile.AI,
                    SearchFilter.forProfile(SearchProfile.AI)).stream()
                    .filter(r -> r.blockId.isEmpty()).findFirst().orElseThrow();
            assertFalse(noteHit.content.contains("hunter7"), noteHit.content);
            assertTrue(noteHit.content.contains("先装包"), "不该牵连同篇的别的段: " + noteHit.content);
        }
    }

    // ==================== 块状态退出 AI 档位 ====================

    @Test
    @DisplayName("标了废弃的块退出 AI 档位，人档位降权后仍能看到")
    void deprecatedBlockLeavesAiProfile() {
        String body = "# 部署\n<!-- ku:aaaa2222 -->\n\n" + "先装包，再核对依赖、端口与日志目录。".repeat(30)
                + "\n\n# 旧集群\n<!-- ku:bbbb3333 -->\n\n" + "旧集群地址是 10.0.0.7，已经下线。".repeat(30) + "\n";
        String marked = body.replace("<!-- ku:bbbb3333 -->", "<!-- ku:bbbb3333 status=deprecated -->");

        NoteDto n = note("mysql", body);
        n.id = UUID.randomUUID().toString();
        n.visibility = NoteDto.VISIBILITY_AI;
        NoteFileStorage storage = new NoteFileStorage(tempDir.toString());
        storage.saveToFile(n);
        svc.indexNote(n, IndexBlocks.of(n));

        // 基线：没标状态时 AI 档位确实搜得到这段，下面的断言才不是空转
        assertTrue(svc.search("10.0.0.7 旧集群下线", 10, SearchProfile.AI, SearchFilter.forProfile(SearchProfile.AI))
                .stream().anyMatch(r -> "ku_bbbb3333".equals(r.blockId)), "基线没立住");

        n.bodyMd = marked;
        storage.saveToFile(n);
        svc.indexNote(n, IndexBlocks.of(n));

        List<VectorSearchResult> aiHits = svc.search("10.0.0.7 旧集群下线", 10, SearchProfile.AI,
                SearchFilter.forProfile(SearchProfile.AI));
        assertTrue(aiHits.stream().noneMatch(r -> "ku_bbbb3333".equals(r.blockId)), "AI 档位漏出了废弃块: " + aiHits);

        List<VectorSearchResult> humanHits = svc.search("10.0.0.7 旧集群下线", 10, SearchProfile.HUMAN,
                SearchFilter.forProfile(SearchProfile.HUMAN));
        assertTrue(humanHits.stream().anyMatch(r -> "ku_bbbb3333".equals(r.blockId)),
                "废弃不等于删除，人档位应当还能查到: " + humanHits);

        // 命中笔记名文档等于命中整篇，全文回源这条路绕开了块过滤，必须按状态再剔一次
        BlockCatalog catalog = new BlockCatalog(tempDir.resolve("kb.db").toString());
        try (SingleFileBlockRepository repo = new SingleFileBlockRepository(storage, catalog)) {
            svc.setBlockRepository(repo);
            VectorSearchResult noteHit = svc.search("mysql", 10, SearchProfile.AI,
                    SearchFilter.forProfile(SearchProfile.AI)).stream()
                    .filter(r -> r.blockId.isEmpty()).findFirst().orElseThrow();
            assertFalse(noteHit.content.contains("10.0.0.7"), noteHit.content);
            assertTrue(noteHit.content.contains("先装包"), "不该牵连同篇的别的块: " + noteHit.content);
        }
    }

    // ==================== 分级敏感度：high 挡 AI，medium 出口打码 ====================

    @Test
    @DisplayName("标了 high 的块退出 AI 档位，人档位照常搜得到，全文回源也剔掉它")
    void highBlockLeavesAiProfileButStaysForHuman() {
        String body = "# 部署\n<!-- ku:aaaa2222 -->\n\n" + "先装包，再核对依赖、端口与日志目录。".repeat(30)
                + "\n\n# 账号\n<!-- ku:bbbb3333 -->\n\n" + "值班口令 hunter7 只给值班人。".repeat(30) + "\n";
        String marked = body.replace("<!-- ku:bbbb3333 -->", "<!-- ku:bbbb3333 sensitivity=high -->");

        NoteDto n = note("mysql", body);
        n.id = UUID.randomUUID().toString();
        n.visibility = NoteDto.VISIBILITY_AI;
        NoteFileStorage storage = new NoteFileStorage(tempDir.toString());
        storage.saveToFile(n);
        svc.indexNote(n, IndexBlocks.of(n));

        // 基线：没标记时 AI 档位确实搜得到这段，下面的断言才不是空转
        assertTrue(svc.search("hunter7 值班口令", 10, SearchProfile.AI, SearchFilter.forProfile(SearchProfile.AI))
                .stream().anyMatch(r -> "ku_bbbb3333".equals(r.blockId)), "基线没立住");

        n.bodyMd = marked;
        storage.saveToFile(n);
        svc.indexNote(n, IndexBlocks.of(n));

        List<VectorSearchResult> aiHits = svc.search("hunter7 值班口令", 10, SearchProfile.AI,
                SearchFilter.forProfile(SearchProfile.AI));
        assertTrue(aiHits.stream().noneMatch(r -> "ku_bbbb3333".equals(r.blockId)), "AI 档位漏出了 high 块: " + aiHits);
        assertTrue(aiHits.stream().noneMatch(r -> r.content != null && r.content.contains("hunter7")),
                "AI 档位漏出了 high 正文: " + aiHits);

        // high 与 secret 的分界就在这一条：人档位不受影响
        List<VectorSearchResult> humanHits = svc.search("hunter7 值班口令", 10, SearchProfile.HUMAN,
                SearchFilter.forProfile(SearchProfile.HUMAN));
        assertTrue(humanHits.stream().anyMatch(r -> "ku_bbbb3333".equals(r.blockId)),
                "high 只挡 AI，人档位应当还能查到: " + humanHits);

        BlockCatalog catalog = new BlockCatalog(tempDir.resolve("kb.db").toString());
        try (SingleFileBlockRepository repo = new SingleFileBlockRepository(storage, catalog)) {
            svc.setBlockRepository(repo);
            VectorSearchResult noteHit = svc.search("mysql", 10, SearchProfile.AI,
                    SearchFilter.forProfile(SearchProfile.AI)).stream()
                    .filter(r -> r.blockId.isEmpty()).findFirst().orElseThrow();
            assertFalse(noteHit.content.contains("hunter7"), noteHit.content);
            assertTrue(noteHit.content.contains("先装包"), "不该牵连同篇的别的块: " + noteHit.content);
        }
    }

    @Test
    @DisplayName("medium 不排除只打码：人档位看到原地址，AI 档位看到 192.168.*.*")
    void mediumContentIsMaskedOnlyAtAiExit() {
        String body = "# 部署\n<!-- ku:aaaa2222 -->\n\n" + "先装包，再核对依赖、端口与日志目录。".repeat(30)
                + "\n\n# 拓扑\n<!-- ku:bbbb3333 -->\n\n" + "主库地址是 192.168.1.10，从库另算，端口 3306。".repeat(30) + "\n";

        NoteDto n = note("mysql", body);
        n.id = UUID.randomUUID().toString();
        n.visibility = NoteDto.VISIBILITY_AI;
        NoteFileStorage storage = new NoteFileStorage(tempDir.toString());
        storage.saveToFile(n);
        svc.indexNote(n, IndexBlocks.of(n));

        List<VectorSearchResult> human = svc.search("192.168.1.10 主库地址", 10, SearchProfile.HUMAN,
                SearchFilter.forProfile(SearchProfile.HUMAN));
        assertTrue(human.stream().anyMatch(r -> r.content != null && r.content.contains("192.168.1.10")),
                "人档位不该被打码: " + human);

        List<VectorSearchResult> ai = svc.search("192.168.1.10 主库地址", 10, SearchProfile.AI,
                SearchFilter.forProfile(SearchProfile.AI));
        assertTrue(ai.stream().anyMatch(r -> "ku_bbbb3333".equals(r.blockId)), "medium 不该被排除: " + ai);
        assertTrue(ai.stream().noneMatch(r -> r.content != null && r.content.contains("192.168.1.10")),
                "AI 出口漏出了内网地址: " + ai);
        assertTrue(ai.stream().anyMatch(r -> r.content != null && r.content.contains("192.168.*.*")),
                "打码要留住「这是内网地址」这个上下文: " + ai);

        // 命中笔记名文档等于命中整篇，回源正文同样要打码
        BlockCatalog catalog = new BlockCatalog(tempDir.resolve("kb.db").toString());
        try (SingleFileBlockRepository repo = new SingleFileBlockRepository(storage, catalog)) {
            svc.setBlockRepository(repo);
            VectorSearchResult noteHit = svc.search("mysql", 10, SearchProfile.AI,
                    SearchFilter.forProfile(SearchProfile.AI)).stream()
                    .filter(r -> r.blockId.isEmpty()).findFirst().orElseThrow();
            assertFalse(noteHit.content.contains("192.168.1.10"), noteHit.content);
            assertTrue(noteHit.content.contains("192.168.*.*"), noteHit.content);
        }
    }

    // ==================== 混合检索三通道 ====================

    private static final String DOCKER = """
            # 容器

            ## 创建容器

            docker run -d --name demo nginx

            提示 permission denied 时检查挂载目录权限。
            """;

    @Test
    @DisplayName("精确通道：命令串与报错串按字面命中，不依赖向量相似度")
    void exactChannelMatchesCommandLiteral() {
        NoteDto n = note("docker", DOCKER);
        svc.indexNote(n, IndexBlocks.of(n));

        List<VectorSearchResult> results = svc.search("docker run 提示 permission denied 没权限", 10);
        VectorSearchResult hit = blockHitOf(results, "docker");

        assertTrue(hit.channels.contains(Channel.EXACT), hit.toString());
        assertTrue(hit.content.contains("permission denied"), hit.content);
    }

    @Test
    @DisplayName("三个通道都命中时通道标记齐全，便于调参时看谁起了作用")
    void allChannelsAreMarked() {
        NoteDto n = note("docker", DOCKER);
        svc.indexNote(n, IndexBlocks.of(n));

        VectorSearchResult hit = blockHitOf(svc.search("docker run", 10), "docker");

        assertEquals(EnumSet.of(Channel.EXACT, Channel.BM25, Channel.VECTOR), hit.channels, hit.toString());
        assertTrue(hit.score > 0);
        assertFalse(hit.docId.isEmpty());
    }

    /** 取指定笔记的知识块命中（排除笔记名文档），标题随切分合并规则变化，不作为断言依据。 */
    private static VectorSearchResult blockHitOf(List<VectorSearchResult> results, String noteKey) {
        return results.stream()
                .filter(r -> noteKey.equals(r.noteKey) && !r.blockId.isEmpty())
                .findFirst()
                .orElseThrow(() -> new AssertionError(results.toString()));
    }

    @Test
    @DisplayName("向量算不出来时 BM25 仍然出结果，不再整体返回空")
    void keywordChannelsSurviveEmbeddingFailure() {
        AppConfig.getInstance().set(ConfigKeys.KB_CHUNK_HEADING_MAX_LEVEL, "2");
        try {
            NoteDto n = note("mysql", NOTE);
            svc.indexNote(n, IndexBlocks.of(n));
            embedder.nullFor = "元空间";

            List<VectorSearchResult> results = svc.search("元空间", 10);
            VectorSearchResult hit = results.stream()
                    .filter(r -> "元空间".equals(r.h1Title)).findFirst().orElseThrow();

            // 「元空间」没有 ASCII 串，精确通道为空；只剩 BM25
            assertEquals(EnumSet.of(Channel.BM25), hit.channels, hit.toString());
        } finally {
            AppConfig.getInstance().set(ConfigKeys.KB_CHUNK_HEADING_MAX_LEVEL, null);
        }
    }

    @Test
    @DisplayName("人档位排除 archived：三个通道都过滤，不是只在结果里筛")
    void humanProfileExcludesArchived() {
        NoteDto n = note("mysql", NOTE);
        List<KnowledgeBlock> archived = IndexBlocks.of(n).stream()
                .map(b -> withStatus(b, BlockMeta.STATUS_ARCHIVED)).toList();
        svc.indexNote(n, archived);
        assertTrue(svc.getIndexedCount() > 0);

        assertTrue(svc.search("元空间 MetaspaceSize", 10).isEmpty(), "archived 不应出现在人档位");
        assertFalse(svc.search("元空间 MetaspaceSize", 10, SearchProfile.HUMAN, SearchFilter.none()).isEmpty(),
                "不加过滤时应当能查到，证明排除来自 filter 而非索引缺失");
    }

    @Test
    @DisplayName("已废弃块降权：同样内容同样查询，分数正好乘以降权系数")
    void deprecatedBlockIsPenalized() {
        float draft = topScoreOf(tempDir.resolve("draft"), BlockMeta.STATUS_DRAFT);
        float deprecated = topScoreOf(tempDir.resolve("deprecated"), BlockMeta.STATUS_DEPRECATED);

        assertTrue(draft > 0);
        assertEquals(draft * 0.5f, deprecated, 1e-6f, "search.deprecated.penalty 默认 0.5");
    }

    @Test
    @DisplayName("原始层块降权：人档位仍能搜到，分数乘以 raw.penalty")
    void rawLayerBlockIsPenalizedForHumans() {
        float curated = topLayerScoreOf(tempDir.resolve("curated"), NoteDto.LAYER_CURATED);
        float raw = topLayerScoreOf(tempDir.resolve("raw"), NoteDto.LAYER_RAW);

        assertTrue(curated > 0);
        assertTrue(raw > 0, "原始层只降权不排除，人档位要能搜到");
        assertEquals(curated * 0.7f, raw, 1e-6f, "search.raw.penalty 默认 0.7");
    }

    /** 在独立索引目录里建一篇指定层的单块笔记，返回同一查询的最高分。 */
    private float topLayerScoreOf(Path dir, String layer) {
        NoteDto n = note("mysql", "# 元空间\n\n调整 MetaspaceSize。\n");
        n.layer = layer;
        LuceneVectorSearchService other = new LuceneVectorSearchService(embedder);
        other.initialize(dir);
        try {
            assertTrue(other.isAvailable(), other.getErrorMessage());
            other.indexNote(n, IndexBlocks.of(n));
            return other.search("MetaspaceSize", 10).stream()
                    .filter(r -> r.blockId != null && !r.blockId.isEmpty())
                    .map(r -> r.score).findFirst().orElseThrow();
        } finally {
            other.close();
        }
    }

    /** 在独立索引目录里建一篇单块笔记，返回指定状态下同一查询的最高分。 */
    private float topScoreOf(Path dir, String status) {
        NoteDto n = note("mysql", "# 元空间\n\n调整 MetaspaceSize。\n");
        List<KnowledgeBlock> blocks = IndexBlocks.of(n).stream()
                .map(b -> withStatus(b, status)).toList();
        LuceneVectorSearchService other = new LuceneVectorSearchService(embedder);
        other.initialize(dir);
        try {
            assertTrue(other.isAvailable(), other.getErrorMessage());
            other.indexNote(n, blocks);
            return other.search("MetaspaceSize", 10).stream()
                    .filter(r -> "元空间".equals(r.h1Title))
                    .map(r -> r.score).findFirst().orElseThrow();
        } finally {
            other.close();
        }
    }

    @Test
    @DisplayName("AI 档位只取 visibility=ai，人档位两篇都能看到")
    void aiProfileOnlyTakesOpenNotes() {
        NoteDto human = note("mysql", NOTE);
        NoteDto open = note("redis", NOTE);
        open.visibility = NoteDto.VISIBILITY_AI;
        svc.indexNote(human, IndexBlocks.of(human));
        svc.indexNote(open, IndexBlocks.of(open));

        List<VectorSearchResult> ai = svc.search("元空间", 10, SearchProfile.AI,
                SearchFilter.forProfile(SearchProfile.AI));
        assertFalse(ai.isEmpty());
        assertTrue(ai.stream().allMatch(r -> "redis".equals(r.noteKey)), ai.toString());

        List<VectorSearchResult> people = svc.search("元空间", 10);
        assertTrue(people.stream().anyMatch(r -> "mysql".equals(r.noteKey)), people.toString());
        assertTrue(people.stream().anyMatch(r -> "redis".equals(r.noteKey)), people.toString());
    }

    @Test
    @DisplayName("只命中单篇笔记时配额不足要用剩余候选回填，不能锐减到配额条数")
    void perNoteQuotaBackfillsFromSingleNote() {
        StringBuilder body = new StringBuilder("# 参数\n");
        for (int i = 1; i <= 6; i++) {
            body.append("\n# 参数").append(i)
                    .append("\n\n调整 MetaspaceSize 与 ReservedCodeCacheSize 的第").append(i).append("项配置。\n");
        }
        NoteDto n = note("mysql", body.toString());
        List<KnowledgeBlock> blocks = IndexBlocks.of(n);
        assertTrue(blocks.size() >= 6, "六个带标题的块不应被合并: " + blocks.size());
        svc.indexNote(n, blocks);

        // 每篇配额 3，但只有一篇笔记命中，topK=5 必须靠回填凑满
        assertEquals(5, svc.search("MetaspaceSize", 5).size());
    }

    private static KnowledgeBlock withStatus(KnowledgeBlock b, String status) {
        BlockMeta meta = b.meta();
        return new KnowledgeBlock(b.id(), b.noteKey(), b.title(), b.level(), b.path(), b.body(),
                b.startLine(), b.endLine(), b.contentHash(),
                new BlockMeta(meta.type(), status, meta.supersededBy(), meta.scope(),
                        meta.sources(), meta.updatedAt(), meta.sensitivity()));
    }

    // ==================== 向量来源 ====================

    /** 记录每次 embed 的文本，用来断言差量索引到底重算了哪些块。 */
    @Test
    @DisplayName("allVectors 读回索引里已存的向量，不重新 embedding")
    void allVectorsReusesStoredVectors() {
        NoteDto n = note("mysql", NOTE);
        List<KnowledgeBlock> blocks = IndexBlocks.of(n);
        svc.indexNote(n, blocks);
        embedder.embedded.clear();

        List<BlockVector> vectors = svc.allVectors();

        assertTrue(embedder.embedded.isEmpty(), "读向量不该触发推理: " + embedder.embedded);
        Map<String, BlockVector> byDoc = new HashMap<>();
        for (BlockVector v : vectors) {
            assertNotNull(v.docId());
            byDoc.put(v.docId(), v);
        }
        for (KnowledgeBlock b : blocks) {
            BlockVector v = byDoc.get(b.id());
            assertNotNull(v, "缺块向量: " + b.id());
            assertEquals("mysql", v.noteKey());
            if (IndexBlocks.isNoteDoc(b)) {
                // 笔记名文档代表整篇笔记，不挂任何知识块 ID
                assertEquals("", v.blockId());
                continue;
            }
            assertEquals(b.id(), v.blockId());
            assertArrayEquals(CountingEmbedder.vectorOf(IndexTextBuilder.build(b)), v.vector(), 1e-6f,
                    "存的应是建索引时那份向量: " + b.id());
        }
    }

    @Test
    @DisplayName("allVectors 在只读索引上也能读——迁移/体检不抢写锁")
    void allVectorsWorksOnReadOnlyIndex() {
        NoteDto n = note("mysql", NOTE);
        svc.indexNote(n, IndexBlocks.of(n));
        svc.close();

        LuceneVectorSearchService reader = new LuceneVectorSearchService(embedder);
        reader.initializeReadOnly(indexDir);
        try {
            assertTrue(reader.isAvailable(), reader.getErrorMessage());
            assertFalse(reader.allVectors().isEmpty());
        } finally {
            reader.close();
            svc = new LuceneVectorSearchService(embedder);
            svc.initialize(indexDir);
        }
    }

    @Test
    @DisplayName("索引不可用时 allVectors 返回空表，不抛异常")
    void allVectorsReturnsEmptyWhenUnavailable() {
        LuceneVectorSearchService broken = new LuceneVectorSearchService(embedder);
        // 故意不 initialize：available=false
        assertTrue(broken.allVectors().isEmpty());
        broken.close();
    }

    private static final class CountingEmbedder implements Embedder {

        final List<String> embedded = new ArrayList<>();
        /** 命中这段文本时返回 null，模拟模型不可用；索引写入不受影响。 */
        String nullFor;

        @Override
        public float[] embed(String text) {
            embedded.add(text);
            return text.equals(nullFor) ? null : vectorOf(text);
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public void initialize() {
        }

        @Override
        public String getErrorMessage() {
            return null;
        }

        /** 字符桶向量：字符重叠越多余弦越高，足够断言召回，且完全确定。 */
        static float[] vectorOf(String text) {
            float[] v = new float[512];
            for (int i = 0; i < text.length(); i++) {
                v[text.charAt(i) % 512] += 1f;
            }
            double sum = 0;
            for (float f : v) {
                sum += f * f;
            }
            double norm = Math.sqrt(sum);
            if (norm == 0) {
                v[0] = 1f;
                return v;
            }
            for (int i = 0; i < v.length; i++) {
                v[i] /= (float) norm;
            }
            return v;
        }
    }
}