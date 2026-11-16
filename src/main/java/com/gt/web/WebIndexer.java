package com.gt.web;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.kb.chunk.IndexBlocks;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.repo.BlockRepository;
import com.gt.kb.search.SearchFilter;
import com.gt.kb.search.SearchProfile;
import com.gt.kb.text.IndexTextBuilder;
import com.gt.storage.NoteFileStorage;
import com.gt.vector.EmbeddingService;
import com.gt.vector.LuceneVectorSearchService;
import com.gt.vector.ModelManager;
import com.gt.vector.VectorSearchFactory;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 网页端的索引与检索入口。
 *
 * 不复用 VectorSearchManager：那个类会创建 Swing 面板、往桌面窗口写启动状态。
 * 这里直接驱动同一套 EmbeddingService + LuceneVectorSearchService，
 * 切分、索引文本、差量比对、三通道融合全部走原实现，检索口径因此与桌面一致。
 */
public final class WebIndexer implements AutoCloseable {

    private static final Logger logger = LogManager.getLogger(WebIndexer.class);
    private static final int BATCH_FLUSH_SIZE = 50;

    private final WebEvents events;
    private final BlockRepository blockRepository;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Web-Indexer");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean rebuilding = new AtomicBoolean(false);

    private volatile LuceneVectorSearchService service;
    private volatile String state = "idle";
    private volatile String message = "";
    private volatile int current;
    private volatile int total;

    public WebIndexer(WebEvents events, BlockRepository blockRepository) {
        this.events = events;
        this.blockRepository = blockRepository;
    }

    /** 后台初始化：加载模型 → 打开索引 → 必要时全量重建。不阻塞 HTTP 启动。 */
    public void start(Path notesDir) {
        worker.submit(() -> {
            try {
                initialize(notesDir);
            } catch (Exception e) {
                state = "error";
                message = e.getMessage() == null ? e.toString() : e.getMessage();
                logger.error("[Web] 索引初始化失败: {}", message, e);
                publishStatus();
            }
        });
    }

    private void initialize(Path notesDir) {
        String provider = AppConfig.getInstance().getString("vector.provider", "none");
        if (!"lucene".equalsIgnoreCase(provider)) {
            state = "disabled";
            message = "vector.provider=" + provider + "，语义检索未启用";
            publishStatus();
            announce();
            return;
        }
        if (!ModelManager.isModelDownloaded()) {
            state = "model-missing";
            message = "模型未下载，混合检索不可用（三路都要先打开这份索引）；在桌面端下载模型后重启本服务";
            publishStatus();
            announce();
            return;
        }
        state = "loading";
        message = "正在加载向量模型…";
        publishStatus();

        EmbeddingService.getInstance().initialize();
        service = VectorSearchFactory.getLuceneService();
        if (service == null || !service.isAvailable()) {
            state = "error";
            message = service == null ? "Lucene 服务未创建" : service.getErrorMessage();
            publishStatus();
            announce();
            return;
        }
        service.setBlockRepository(blockRepository);

        if (service.getIndexedCount() == 0 || service.isSchemaOutdated()) {
            rebuild(notesDir);
        } else {
            state = "ready";
            message = "索引就绪";
            publishStatus();
            announce();
        }
    }

    /**
     * 把混合检索三路的结论打到控制台。
     *
     * 网页端是从命令行起来的，抢锁失败在日志里只是一行 ERROR，跑起来的人不知道自己
     * 这一端三路都搜不出东西。这里给一句明确的话，与页面底部状态栏同一口径。
     */
    private void announce() {
        String line;
        if (available()) {
            line = "混合检索可用（精确/关键词/语义三路，" + service.getIndexedCount() + " 条索引）";
        } else if (service != null && service.isLockContended()) {
            line = "混合检索不可用：vector_index 写锁被另一个进程占用，通常是桌面端 FastPig 还在跑。"
                    + "三路共用这一份索引，锁拿不到就一起失效，笔记列表与顶栏 key 联想不受影响；"
                    + "退出对端后点页面上的「重试接入」即可接上，不必重启本服务。";
        } else {
            line = "混合检索不可用：" + message;
        }
        logger.info("[Web] {}", line);
        System.out.println("  [Web] " + line);
    }

    /**
     * 接上/重建之前确认语义服务真的起来了。
     *
     * 之前只是抢锁失败时再试一次：桌面端很可能已经退出了，不重试的话用户只能重启
     * 网页端进程才能接上语义通道。重试成功要把块仓库重新注入，否则 AI 档位取不到整块正文。
     */
    private boolean ensureAvailable() {
        if (service == null) {
            message = "Lucene 检索服务未创建（vector.provider 不是 lucene？）";
            publishStatus();
            announce();
            return false;
        }
        if (service.isAvailable()) {
            return true;
        }
        if (service.isLockContended()) {
            service.initialize();
            if (service.isAvailable()) {
                service.setBlockRepository(blockRepository);
                state = "ready";
                message = "索引就绪";
                publishStatus();
                announce();
                return true;
            }
        }
        state = "error";
        message = service.getErrorMessage();
        publishStatus();
        announce();
        return false;
    }

    /**
     * 重新尝试接入语义通道：只重开索引，不动索引内容。
     *
     * 抢锁失败时点「重试」该走这里。全量重建会把几千个块重新 embed 一遍，
     * 而盘上的索引本来就是好的，缺的只是这一进程的写锁。
     */
    public boolean reconnect() {
        return ensureAvailable();
    }

    /**
     * 全量重建。与桌面同一套切分与索引文本，只是进度改走 SSE。
     *
     * @return 是否真的排上了重建；{@code false} 表示已有一次在跑，或语义服务起不来
     */
    public boolean rebuild(Path notesDir) {
        if (!rebuilding.compareAndSet(false, true)) {
            return false;
        }
        if (!ensureAvailable()) {
            rebuilding.set(false);
            return false;
        }
        worker.submit(() -> {
            try {
                state = "rebuilding";
                current = 0;
                total = 0;
                message = "正在重建索引…";
                publishStatus();

                service.clearAll();
                if (!Files.exists(notesDir)) {
                    return;
                }
                List<NoteDto> notes = new NoteFileStorage(notesDir.toAbsolutePath().getParent().toString())
                        .scanAllNotes();
                total = notes.size();
                List<LuceneVectorSearchService.IndexedBlock> batch = new ArrayList<>();
                int done = 0;
                for (NoteDto note : notes) {
                    for (KnowledgeBlock block : IndexBlocks.of(note)) {
                        float[] vector = EmbeddingService.getInstance().embed(IndexTextBuilder.build(block));
                        if (vector != null) {
                            batch.add(new LuceneVectorSearchService.IndexedBlock(note, block, vector));
                        }
                        if (batch.size() >= BATCH_FLUSH_SIZE) {
                            service.batchWriteWithVectors(null, batch);
                            batch = new ArrayList<>();
                        }
                    }
                    done++;
                    current = done;
                    if (done % 5 == 0 || done == total) {
                        publishStatus();
                    }
                }
                if (!batch.isEmpty()) {
                    service.batchWriteWithVectors(null, batch);
                }
                service.markSchemaCurrent();
                state = "ready";
                message = "索引就绪";
                logger.info("[Web] 全量索引完成，共 {} 条", service.getIndexedCount());
                announce();
            } catch (Exception e) {
                state = "error";
                message = "重建失败: " + e.getMessage();
                logger.error("[Web] 全量索引失败: {}", e.getMessage(), e);
            } finally {
                rebuilding.set(false);
                publishStatus();
            }
        });
        return true;
    }

    /** 保存后差量索引；私密与已删除笔记由 IndexBlocks.of 返回空列表自然排除。 */
    public void indexNote(NoteDto note) {
        if (service == null || note == null || note.key == null || note.key.isEmpty()) {
            return;
        }
        NoteDto snapshot = snapshotOf(note);
        worker.submit(() -> {
            try {
                if (snapshot.encrypted || snapshot.deleted) {
                    service.removeNoteIndex(snapshot.key);
                } else {
                    service.indexNote(snapshot, IndexBlocks.of(snapshot));
                }
                publishStatus();
            } catch (Exception e) {
                logger.error("[Web] 索引笔记失败 {}: {}", snapshot.key, e.getMessage());
            }
        });
    }

    public void removeNoteIndex(String noteKey) {
        if (service == null || noteKey == null || noteKey.isEmpty()) {
            return;
        }
        worker.submit(() -> {
            try {
                service.removeNoteIndex(noteKey);
                publishStatus();
            } catch (Exception e) {
                logger.error("[Web] 移除索引失败 {}: {}", noteKey, e.getMessage());
            }
        });
    }

    public List<LuceneVectorSearchService.VectorSearchResult> search(String query, SearchProfile profile,
                                                                   SearchFilter filter) {
        if (service == null || !service.isAvailable()) {
            return List.of();
        }
        return service.search(query, profile.topK(), profile, filter);
    }

    public boolean available() {
        return service != null && service.isAvailable();
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", state);
        out.put("message", message);
        out.put("available", available());
        out.put("lockContended", service != null && service.isLockContended());
        out.put("indexedCount", service == null ? 0 : service.getIndexedCount());
        out.put("schemaOutdated", service != null && service.isSchemaOutdated());
        out.put("rebuilding", rebuilding.get());
        out.put("current", current);
        out.put("total", total);
        out.put("modelDownloaded", ModelManager.isModelDownloaded());
        out.put("provider", AppConfig.getInstance().getString("vector.provider", "none"));
        out.put("dimension", EmbeddingService.getInstance().getVectorDimension());
        out.put("weights", com.gt.kb.search.HybridSearcher.weights().entrySet().stream()
                .collect(java.util.stream.Collectors.toMap(e -> e.getKey().name(), Map.Entry::getValue,
                        (a, b) -> a, LinkedHashMap::new)));
        return out;
    }

    private void publishStatus() {
        events.publish("index", status());
    }

    private static NoteDto snapshotOf(NoteDto note) {
        NoteDto copy = new NoteDto();
        copy.id = note.id;
        copy.key = note.key;
        copy.title = note.title;
        copy.desc = note.desc;
        copy.bodyMd = note.bodyMd;
        copy.domain = note.domain;
        copy.topic = note.topic;
        copy.noteType = note.noteType;
        copy.layer = note.layer;
        copy.visibility = note.visibility;
        copy.deleted = note.deleted;
        copy.encrypted = note.encrypted;
        copy.updatedAt = note.updatedAt;
        return copy;
    }

    @Override
    public void close() {
        worker.shutdownNow();
        if (service != null) {
            service.close();
        }
    }
}