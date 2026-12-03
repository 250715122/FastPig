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

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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
    /** 自动对账只该起一份：启动、重连接上写锁都会走这里。 */
    private final AtomicBoolean autoIndexing = new AtomicBoolean(false);

    private volatile Path notesDir;
    private volatile NoteFileStorage autoStorage;
    private ScheduledExecutorService autoScheduler;
    private Thread watchThread;
    /** 目录事件按笔记目录去重，等写入落定再做一次差量索引。 */
    private final Map<Path, Long> pendingFolders = new ConcurrentHashMap<>();
    private static final long WATCH_DEBOUNCE_MS = 1500;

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
        this.notesDir = notesDir;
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

    /**
     * 只读启动：给独立 MCP 进程用。不重建、不写索引，只读对端已提交的那一份。
     *
     * 与 {@link #start} 的区别只有两处：向量服务走只读初始化（不抢写锁），
     * 以及任何情况下都不触发全量重建——重建会 clearAll，那会把对端正在读的索引清空。
     */
    public void startReadOnly(Path notesDir) {
        worker.submit(() -> {
            try {
                String provider = AppConfig.getInstance().getString("vector.provider", "none");
                if (!"lucene".equalsIgnoreCase(provider)) {
                    state = "disabled";
                    message = "vector.provider=" + provider + "，语义检索未启用";
                    publishStatus();
                    return;
                }
                if (!ModelManager.isModelDownloaded()) {
                    state = "model-missing";
                    message = "模型未下载，混合检索不可用；在桌面端下载模型后重启本进程";
                    publishStatus();
                    return;
                }
                state = "loading";
                message = "正在加载向量模型…";
                publishStatus();
                EmbeddingService.getInstance().initialize();
                service = VectorSearchFactory.getLuceneServiceReadOnly();
                if (service == null || !service.isAvailable()) {
                    state = "error";
                    message = service == null ? "Lucene 服务未创建" : service.getErrorMessage();
                    publishStatus();
                    return;
                }
                service.setBlockRepository(blockRepository);
                state = "ready";
                message = "只读索引就绪";
                publishStatus();
            } catch (Exception e) {
                state = "error";
                message = e.getMessage() == null ? e.toString() : e.getMessage();
                logger.error("[MCP] 只读索引初始化失败: {}", message, e);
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

        if (service.isReadOnly()) {
            // 只读端没有 writer，重建既做不了也没必要：盘上就是对端建好的那一份索引
            state = "ready";
            message = readOnlyMessage();
            publishStatus();
            announce();
            return;
        }
        if (service.getIndexedCount() == 0 || service.isSchemaOutdated()) {
            rebuild(notesDir);
        } else {
            state = "ready";
            message = "索引就绪";
            publishStatus();
            announce();
        }
        startAutoIndexing();
    }

    private static String readOnlyMessage() {
        return "只读索引：写锁在另一个进程（通常是桌面端 FastPig）。三路检索照常读对端已提交的索引；"
                + "本端保存的笔记暂不进索引，退出对端后点「重试接入」升回可写。";
    }

    /**
     * 把混合检索三路的结论打到控制台。
     *
     * 网页端是从命令行起来的，抢锁失败在日志里只是一行 ERROR，跑起来的人不知道自己
     * 这一端三路都搜不出东西。这里给一句明确的话，与页面底部状态栏同一口径。
     */
    private void announce() {
        String line;
        if (service != null && service.isReadOnly()) {
            line = "检索可用（只读索引）：vector_index 的写锁在另一个进程（通常是桌面端 FastPig），"
                    + "这一端读的是对端最近一次提交的索引，精确/关键词/语义三路照常；"
                    + "这里保存的笔记不会进索引，退出对端后点「重试接入」升回可写，不必重启本服务。";
        } else if (available()) {
            line = "混合检索可用（精确/关键词/语义三路，" + service.getIndexedCount() + " 条索引）";
        } else if (service != null && service.isLockContended()) {
            line = "检索不可用：vector_index 写锁被另一个进程占用（通常是桌面端 FastPig），"
                    + "且盘上还没有任何已提交的索引可只读打开——多半对端正在做第一次重建。"
                    + "笔记列表与顶栏 key 联想不受影响；退出对端或等它建完后点「重试接入」即可接上，不必重启本服务。";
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
        if (service.isReadOnly()) {
            // 只读本来就能搜，重试只是为了把写锁拿回来；对端还活着就维持只读，检索不断
            service.retryWritable();
            service.setBlockRepository(blockRepository);
            state = "ready";
            message = service.isReadOnly() ? readOnlyMessage() : "索引就绪";
            publishStatus();
            announce();
            startAutoIndexing();
            return true;
        }
        if (service.isAvailable()) {
            startAutoIndexing();
            return true;
        }
        if (service.isLockContended()) {
            service.initialize();
            if (service.isAvailable()) {
                service.setBlockRepository(blockRepository);
                state = "ready";
                message = service.isReadOnly() ? readOnlyMessage() : "索引就绪";
                publishStatus();
                announce();
                startAutoIndexing();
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
        if (service.isReadOnly()) {
            // writer 不在这一端，重建既写不动，也不该把对端正在读的索引清空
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
                indexSnapshot(snapshot);
                publishStatus();
            } catch (Exception e) {
                logger.error("[Web] 索引笔记失败 {}: {}", snapshot.key, e.getMessage());
            }
        });
    }

    /** 在 worker 线程里执行的一次差量索引；调用方保证不在重建中。 */
    private void indexSnapshot(NoteDto note) {
        if (note.encrypted || note.deleted) {
            service.removeNoteIndex(note.key);
        } else {
            service.indexNote(note, IndexBlocks.of(note));
        }
    }

    /**
     * 持锁端的自动对账：目录监听做秒级增量，定时全量核对兜底。
     *
     * 桌面端保存时写锁通常在这一端，桌面只读分支会直接跳过差量索引；云同步落盘的新文件
     * 也不经过本进程的保存接口。只靠启动时「索引非空即就绪」会让这些笔记永远搜不到，
     * 所以持锁端必须自己盯着 notes 目录。只读端不启动——写不动，且盘上那份由对端负责。
     */
    private void startAutoIndexing() {
        Path dir = notesDir;
        if (dir == null || service == null || !service.isAvailable() || service.isReadOnly()) {
            return;
        }
        if (!autoIndexing.compareAndSet(false, true)) {
            return;
        }
        try {
            Path root = dir.toAbsolutePath().normalize();
            Path base = root.getParent();
            autoStorage = new NoteFileStorage(base == null ? root.toString() : base.toString());
            startWatcher(root);
            int seconds = AppConfig.getInstance().getInt(ConfigKeys.INDEX_RECONCILE_SECONDS);
            if (seconds > 0) {
                autoScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "Web-IndexReconcile");
                    t.setDaemon(true);
                    return t;
                });
                autoScheduler.scheduleWithFixedDelay(this::reconcileAll, 0, seconds, TimeUnit.SECONDS);
            }
            logger.info("[Web] 索引自动对账已开启：目录监听{}", seconds > 0 ? "，每 " + seconds + " 秒全量核对" : "（全量核对已关闭）");
        } catch (Exception e) {
            logger.warn("[Web] 启动索引自动对账失败: {}", e.getMessage());
        }
    }

    /** 全量核对：逐篇走差量索引，内容没变的块不会重新 embed。 */
    private void reconcileAll() {
        NoteFileStorage storage = autoStorage;
        if (storage == null) {
            return;
        }
        worker.submit(() -> {
            if (rebuilding.get() || service == null || service.isReadOnly()) {
                return;
            }
            List<NoteDto> notes;
            try {
                notes = storage.scanAllNotes();
            } catch (Exception e) {
                logger.warn("[Web] 索引对账扫描失败: {}", e.getMessage());
                return;
            }
            for (NoteDto note : notes) {
                if (rebuilding.get() || service == null || service.isReadOnly()) {
                    return;
                }
                if (note == null || note.key == null || note.key.isEmpty()) {
                    continue;
                }
                try {
                    indexSnapshot(note);
                } catch (Exception e) {
                    logger.warn("[Web] 索引对账失败 {}: {}", note.key, e.getMessage());
                }
            }
            publishStatus();
            logger.info("[Web] 索引对账完成：核对 {} 篇", notes.size());
        });
    }

    private void startWatcher(Path root) {
        Thread t = new Thread(() -> watchLoop(root), "Web-NotesWatch");
        t.setDaemon(true);
        t.start();
        watchThread = t;
    }

    private void watchLoop(Path root) {
        try (WatchService ws = FileSystems.getDefault().newWatchService()) {
            registerTree(root, ws);
            while (!Thread.currentThread().isInterrupted()) {
                WatchKey key = ws.poll(1, TimeUnit.SECONDS);
                if (key != null) {
                    Path watched = (Path) key.watchable();
                    for (WatchEvent<?> event : key.pollEvents()) {
                        if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                            continue;
                        }
                        Path child = watched.resolve((Path) event.context());
                        if (Files.isDirectory(child)) {
                            registerTree(child, ws);
                        }
                        if (!child.startsWith(root)) {
                            continue;
                        }
                        Path relative = root.relativize(child);
                        if (relative.getNameCount() < 1) {
                            continue;
                        }
                        String folderName = relative.getName(0).toString();
                        if (folderName.startsWith(".") || folderName.startsWith("_")) {
                            continue;
                        }
                        Path folder = root.resolve(folderName);
                        if (Files.isDirectory(folder)) {
                            pendingFolders.put(folder, System.currentTimeMillis());
                        }
                    }
                    key.reset();
                }
                flushPendingFolders();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            logger.warn("[Web] notes 目录监听退出: {}", e.getMessage());
        }
    }

    private void registerTree(Path dir, WatchService ws) {
        try (var stream = Files.walk(dir)) {
            stream.filter(Files::isDirectory).forEach(d -> {
                try {
                    d.register(ws, StandardWatchEventKinds.ENTRY_CREATE,
                            StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_DELETE);
                } catch (IOException e) {
                    logger.debug("[Web] 监听目录失败 {}: {}", d, e.getMessage());
                }
            });
        } catch (IOException e) {
            logger.debug("[Web] 遍历目录失败 {}: {}", dir, e.getMessage());
        }
    }

    private void flushPendingFolders() {
        long now = System.currentTimeMillis();
        for (Iterator<Map.Entry<Path, Long>> it = pendingFolders.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Path, Long> entry = it.next();
            if (now - entry.getValue() < WATCH_DEBOUNCE_MS) {
                continue;
            }
            it.remove();
            Path folder = entry.getKey();
            worker.submit(() -> {
                NoteFileStorage storage = autoStorage;
                if (storage == null || service == null || service.isReadOnly() || rebuilding.get()) {
                    return;
                }
                NoteDto note = storage.loadFromFile(folder);
                if (note == null || note.key == null || note.key.isEmpty()) {
                    return;
                }
                try {
                    indexSnapshot(note);
                    publishStatus();
                } catch (Exception e) {
                    logger.warn("[Web] 目录变更索引失败 {}: {}", note.key, e.getMessage());
                }
            });
        }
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

    /** 健康报告/近重复检查用：索引里已存的向量。索引不可用时返回空表，报告降级跳过那项检查。 */
    public List<com.gt.kb.model.BlockVector> allVectors() {
        return service == null ? List.of() : service.allVectors();
    }

    /** 写锁在别的进程手里：能搜、能落盘笔记，但差量索引会被跳过。 */
    public boolean isReadOnly() {
        return service != null && service.isReadOnly();
    }

    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", state);
        out.put("message", message);
        out.put("available", available());
        out.put("lockContended", service != null && service.isLockContended());
        out.put("readOnly", isReadOnly());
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
        ScheduledExecutorService scheduler = autoScheduler;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        Thread watcher = watchThread;
        if (watcher != null) {
            watcher.interrupt();
        }
        worker.shutdownNow();
        if (service != null) {
            service.close();
        }
    }
}