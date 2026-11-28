package com.gt.web;

import com.gt.AppConfig;
import com.gt.DbSyncService;
import com.gt.NoteDto;
import com.gt.NoteRepository;
import com.gt.config.ConfigKeys;
import com.gt.kb.KbDirectory;
import com.gt.kb.Taxonomy;
import com.gt.kb.TaxonomyGuesser;
import com.gt.kb.chunk.ChunkProfile;
import com.gt.kb.chunk.DefaultChunker;
import com.gt.kb.chunk.IndexBlocks;
import com.gt.kb.govern.AiWriteGrants;
import com.gt.kb.govern.KbHealthReport;
import com.gt.kb.govern.SensitiveMask;
import com.gt.kb.govern.SensitiveRules;
import com.gt.kb.govern.SensitiveScanner;
import com.gt.kb.id.BlockAttributes;
import com.gt.kb.id.BlockAuthor;
import com.gt.kb.id.BlockIdAssigner;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.id.BlockIdGenerator;
import com.gt.kb.id.BlockSensitivity;
import com.gt.kb.id.BlockStatus;
import com.gt.kb.text.BlockSpanEditor;
import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.BlockSummary;
import com.gt.kb.model.BlockVector;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.repo.AiInbox;
import com.gt.kb.repo.BlockCatalog;
import com.gt.kb.repo.BlockLocation;
import com.gt.kb.repo.SearchLog;
import com.gt.kb.search.BlockPrefixQuery;
import com.gt.kb.search.SearchFilter;
import com.gt.kb.search.SearchProfile;
import com.gt.kb.source.MountedSources;
import com.gt.service.NoteService;
import com.gt.storage.NoteFileStorage;
import com.gt.vector.EmbeddingService;
import com.gt.vector.LuceneVectorSearchService;
import com.gt.web.WebDtos.AcceptOutcome;
import com.gt.web.WebDtos.AiBlock;
import com.gt.web.WebDtos.AiBlockRef;
import com.gt.web.WebDtos.AiGrantView;
import com.gt.web.WebDtos.AiTopic;
import com.gt.web.WebDtos.AiTopics;
import com.gt.web.WebDtos.AiWriteOutcome;
import com.gt.web.WebDtos.AiWritePolicy;
import com.gt.web.WebDtos.AssetOutcome;
import com.gt.web.WebDtos.BlockAttrsRequest;
import com.gt.web.WebDtos.BlockDetail;
import com.gt.web.WebDtos.BlockHistoryEntry;
import com.gt.web.WebDtos.BlockRollbackOutcome;
import com.gt.web.WebDtos.ConfigItem;
import com.gt.web.WebDtos.ConfigRequest;
import com.gt.web.WebDtos.ConfigResponse;
import com.gt.web.WebDtos.CryptoPayload;
import com.gt.web.WebDtos.DeleteOutcome;
import com.gt.web.WebDtos.GuessResult;
import com.gt.web.WebDtos.HealthFinding;
import com.gt.web.WebDtos.HealthReport;
import com.gt.web.WebDtos.HealthSection;
import com.gt.web.WebDtos.NoteDetail;
import com.gt.web.WebDtos.NoteMeta;
import com.gt.web.WebDtos.OkResponse;
import com.gt.web.WebDtos.PickRequest;
import com.gt.web.WebDtos.ProposalView;
import com.gt.web.WebDtos.SaveOutcome;
import com.gt.web.WebDtos.SaveRequest;
import com.gt.web.WebDtos.SearchHit;
import com.gt.web.WebDtos.SearchResponse;
import com.gt.web.WebDtos.Suggestion;
import com.gt.web.WebDtos.SyncOutcome;
import com.gt.web.WebDtos.SyncStatus;
import com.gt.web.WebDtos.TaxonomyDomain;
import com.gt.web.WebDtos.TaxonomyResponse;
import com.gt.web.WebDtos.TaxonomyTopic;
import com.gt.web.WebDtos.WebException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * 网页端的业务层：所有读写都落到桌面端同一套核心上。
 *
 * 这里不新造存储、不新造切分、不新造检索，只做三件事：
 * 把核心对象翻译成接口形状、把浏览器的 E2E 密文原样交给核心落盘、把变更广播成 SSE。
 * 写操作串行化，避免两个请求同时改同一篇时版本号互相盖掉。
 */
public final class WebContext implements AutoCloseable {

    private static final Logger logger = LogManager.getLogger(WebContext.class);
    private static final long UNDO_MILLIS = 60_000L;
    private static final Set<String> EXTRA_WRITABLE_KEYS = Set.of("vector.provider");
    /** 笔记与块共用的类型词表；块上留空表示继承所属笔记的 noteType。 */
    private static final List<String> NOTE_TYPES = NoteDto.NOTE_TYPES;

    /** 值要遮蔽的配置项：/api/config 只给掩码，真值走 /api/config/secret 逐条取回。 */
    private static final Set<ConfigKeys> SECRET_KEYS = Set.of(ConfigKeys.MCP_TOKEN);

    private final Path baseDir;
    private final NoteRepository repository;
    private final NoteFileStorage storage;
    private final NoteService service;
    private final WebIndexer indexer;
    private final WebEvents events;
    private final SearchLog searchLog;
    private final WebAuth auth = new WebAuth();
    private final AiInbox inbox;
    private final AiWriteGrants grants;
    /** 挂载的只读知识源（kb.sources），只有 AI 档位检索会合并它们。 */
    private final MountedSources mountedSources = new MountedSources();
    private final Object writeLock = new Object();
    private final Object healthLock = new Object();
    private final long startedAt = System.currentTimeMillis();

    private static final long DAY_MS = 86_400_000L;
    private volatile HealthReport cachedHealth;

    private volatile String lastSyncMessage = "尚未同步";
    private volatile long lastSyncAt;

    public WebContext(Path baseDir, WebEvents events) {
        this.baseDir = baseDir;
        this.events = events;
        this.repository = new NoteRepository(baseDir.resolve("fastpig.db").toString());
        this.storage = new NoteFileStorage(baseDir.toString());
        this.service = new NoteService(repository, storage);
        this.indexer = new WebIndexer(events, service.blockRepository());
        this.searchLog = new SearchLog(baseDir.resolve("searchlog.db").toString());
        this.inbox = new AiInbox(baseDir);
        this.grants = new AiWriteGrants(storage.getNotesDir());
        DbSyncService.getInstance().setNoteService(service);
    }

    public void boot() {
        long t0 = System.currentTimeMillis();
        int count = service.rebuildIndexFromFiles();
        logger.info("[Web] 索引自愈完成，{} 篇，耗时 {}ms", count, System.currentTimeMillis() - t0);
        events.publish("notes", Map.of("reason", "boot", "count", count));
        indexer.start(storage.getNotesDir());
    }

    /**
     * 只读启动：给独立 MCP 进程用。
     *
     * 不做索引自愈——那会写 fastpig.db 与块目录，而桌面端很可能正开着同一份数据。
     * 向量索引也以只读方式打开，读对端已提交的那一份，三路检索照常。
     */
    public void bootReadOnly() {
        indexer.startReadOnly(storage.getNotesDir());
    }

    public AiInbox inbox() {
        return inbox;
    }

    public SearchLog searchLog() {
        return searchLog;
    }

    public WebAuth auth() {
        return auth;
    }

    public WebEvents events() {
        return events;
    }

    public WebIndexer indexer() {
        return indexer;
    }

    public NoteService noteService() {
        return service;
    }

    // ==================== 笔记 ====================

    public List<NoteMeta> listNotes(boolean includeDeleted) {
        Map<String, Integer> counts = service.blockRepository().blockCounts();
        List<NoteDto> source = includeDeleted
                ? repository.findAll().stream().filter(n -> n.deleted).toList()
                : repository.findAllMetadata();
        List<NoteMeta> out = new ArrayList<>(source.size());
        for (NoteDto n : source) {
            if (n.key == null || n.key.isBlank()) {
                continue;
            }
            // all 聚合已退役成派生视图：它不该再出现在笔记列表里；
            // 回收站不过滤，旧副本仍可在网页上找回。
            if (!includeDeleted && KbDirectory.AGGREGATE_KEY.equals(n.key)) {
                continue;
            }
            out.add(metaOf(n, counts.getOrDefault(n.key, 0)));
        }
        out.sort(Comparator.comparing(NoteMeta::key));
        return out;
    }

    public NoteDetail getNote(String key) {
        NoteDto note = service.loadByKey(key);
        if (note == null) {
            throw new WebException(404, "笔记不存在: " + key);
        }
        return detailOf(note, blockCountOf(key));
    }

    public SaveOutcome createNote(SaveRequest req) {
        String key = requireKey(req.key);
        if (KbDirectory.AGGREGATE_KEY.equals(key)) {
            throw new WebException(409, "「all」已退役为知识库目录，不能再用作快捷命令");
        }
        synchronized (writeLock) {
            if (repository.findByKey(key) != null) {
                throw new WebException(409, "快捷命令已存在: " + key);
            }
            NoteDto note = new NoteDto();
            note.id = UUID.randomUUID().toString();
            note.key = key;
            note.desc = orEmpty(req.desc);
            note.title = req.title == null || req.title.isBlank() ? note.desc : req.title;
            note.tags = req.tags == null ? new ArrayList<>() : new ArrayList<>(req.tags);
            note.aliases = req.aliases == null ? new ArrayList<>() : new ArrayList<>(req.aliases);
            note.bodyMd = orEmpty(req.bodyMd);
            long now = System.currentTimeMillis();
            note.createdAt = now;
            note.updatedAt = now;
            note.version = 1;
            applyClassification(note, req);
            if (NoteDto.DEFAULT_DOMAIN.equals(note.domain)) {
                TaxonomyGuesser.Guess guess = TaxonomyGuesser.matchKeyword(taxonomy(), note.key, note.desc);
                if (guess != null) {
                    note.domain = guess.domain();
                    note.topic = guess.topic();
                }
            }
            return persist(note, req, true);
        }
    }

    public SaveOutcome saveNote(String key, SaveRequest req) {
        if (KbDirectory.AGGREGATE_KEY.equals(key)) {
            throw new WebException(410, "「all」已退役为知识库目录，不再可编辑");
        }
        synchronized (writeLock) {
            NoteDto note = service.loadByKey(key);
            if (note == null) {
                throw new WebException(404, "笔记不存在: " + key);
            }
            if (req.key != null && !req.key.isBlank() && !req.key.equals(key)) {
                throw new WebException(409, "不支持修改 key，请新建笔记后删除旧笔记");
            }
            if (req.expectedVersion != null && req.expectedVersion > 0 && note.version > req.expectedVersion) {
                throw new WebException(409, "这篇笔记已被更新到 v" + note.version
                        + "（你编辑的是 v" + req.expectedVersion + "），请重新加载后再保存");
            }
            if (note.encrypted && !Boolean.TRUE.equals(req.encrypted)) {
                // 取消私密：浏览器已解密并回传明文，清掉信封字段后按普通笔记保存
                note.encrypted = false;
                note.cipherIv = null;
                note.pwdSalt = null;
                note.pwdIv = null;
                note.pwdWrappedDek = null;
                note.masterSalt = null;
                note.masterIv = null;
                note.masterWrappedDek = null;
                note.assets = null;
                note.bodyMd = orEmpty(req.bodyMd);
            } else if (Boolean.TRUE.equals(req.encrypted)) {
                applyEnvelope(note, req);
            } else {
                if (note.encrypted) {
                    throw new WebException(423, "笔记处于锁定状态，无法保存");
                }
                note.bodyMd = orEmpty(req.bodyMd);
            }
            note.desc = req.desc == null ? note.desc : req.desc;
            note.title = req.title == null || req.title.isBlank() ? note.desc : req.title;
            if (req.tags != null) {
                note.tags = new ArrayList<>(req.tags);
            }
            if (req.aliases != null) {
                note.aliases = new ArrayList<>(req.aliases);
            }
            applyClassification(note, req);
            note.updatedAt = System.currentTimeMillis();
            return persist(note, req, false);
        }
    }

    private SaveOutcome persist(NoteDto note, SaveRequest req, boolean created) {
        boolean sealed = note.encrypted;
        BlockIdAssigner.Result ids = sealed
                ? service.saveSealed(note, req.plaintextHash)
                : service.save(note);
        if (sealed) {
            indexer.removeNoteIndex(note.key);
        } else {
            indexer.indexNote(note);
        }
        NoteDetail detail = detailOf(note, blockCountOf(note.key));
        events.publish("notes", Map.of("reason", created ? "created" : "saved", "key", note.key,
                "version", note.version, "encrypted", note.encrypted));
        return new SaveOutcome(detail, ids, created);
    }

    public DeleteOutcome deleteNote(String key) {
        synchronized (writeLock) {
            NoteDto note = repository.findByKey(key);
            if (note == null) {
                throw new WebException(404, "笔记不存在: " + key);
            }
            service.delete(note.id);
            indexer.removeNoteIndex(key);
            events.publish("notes", Map.of("reason", "deleted", "key", key));
            return new DeleteOutcome(key, System.currentTimeMillis() + UNDO_MILLIS);
        }
    }

    public NoteDetail restoreNote(String key) {
        synchronized (writeLock) {
            service.restore(key);
            NoteDto note = service.loadByKey(key);
            if (note == null) {
                throw new WebException(404, "笔记不存在: " + key);
            }
            indexer.indexNote(note);
            events.publish("notes", Map.of("reason", "restored", "key", key));
            return detailOf(note, blockCountOf(key));
        }
    }

    public List<BlockSummary> blocks(String key) {
        requireNote(key);
        return service.blockRepository().listBlockSummaries(key);
    }

    public BlockDetail block(String blockId) {
        KnowledgeBlock block = service.blockRepository().getBlock(blockId)
                .orElseThrow(() -> new WebException(404, "知识块不存在: " + blockId));
        BlockLocation loc = service.blockRepository().locate(block.parentBlockId()).orElse(null);
        NoteDto note = service.loadByKey(block.noteKey());
        String body = note == null || note.bodyMd == null ? "" : note.bodyMd;
        String author = BlockAuthor.of(body, block.id());
        return new BlockDetail(block.id(), block.noteKey(), block.title(), block.level(), block.path(),
                block.body(), block.startLine(), block.endLine(), block.meta().status(),
                loc == null ? null : baseDir.relativize(loc.file()).toString().replace('\\', '/'),
                loc == null ? 0 : loc.startLine(), loc == null ? 0 : loc.endLine(),
                BlockSensitivity.isSecret(body, blockId), author,
                note != null && canWrite(note, block.id(), author),
                BlockSensitivity.levelOf(body, blockId),
                block.meta().type(), block.meta().scope(),
                block.meta().supersededBy(), block.meta().sources());
    }

    /**
     * 标记或取消标记一个知识块「敏感：不进检索，也不进 AI 可见范围」。
     *
     * 标记写在正文的块 ID 注释行上，所以这就是一次普通保存：同一条落盘与差量索引路径，
     * {@code IndexBlocks.of} 自然把那个块从索引里去掉，不需要额外的清理步骤。
     */
    public BlockDetail setBlockSensitivity(String blockId, boolean secret) {
        return patchBlockIdLine(blockId, body -> BlockSensitivity.apply(body, blockId, secret));
    }

    /**
     * 设一个知识块的分级敏感度：none/medium/high。
     *
     * high 立刻退出 AI 档位但人照常搜得到，medium 在 AI 出口打码。secret 更强，
     * 已标 secret 的块不会被分级覆盖或摘除（见 {@link BlockIdCodec#withSensitivity}）。
     */
    public BlockDetail setBlockSensitivityLevel(String blockId, String level) {
        String wanted = level == null ? "" : level.strip().toLowerCase(Locale.ROOT);
        if (!BlockMeta.SENS_NONE.equals(wanted) && !BlockMeta.SENS_MEDIUM.equals(wanted)
                && !BlockMeta.SENS_HIGH.equals(wanted)) {
            throw new WebException(400, "分级敏感度只认 none/medium/high，收到 " + level);
        }
        return patchBlockIdLine(blockId, body -> BlockSensitivity.applyLevel(body, blockId, wanted));
    }

    /**
     * 只读扫描一篇笔记：报出命中规则的块、现有标记、以及两者取更强后的生效级别。
     *
     * 刻意不落盘——「扫出来」和「写进笔记」是两件事，后者要人看过清单再决定。
     * 命中样例已打码，所以这份报告本身可以安全地显示或贴进工单。
     */
    public List<SensitiveScanner.Finding> scanSensitive(String noteKey) {
        NoteDto note = service.loadByKey(noteKey);
        if (note == null) {
            throw new WebException(404, "笔记不存在: " + noteKey);
        }
        String body = note.bodyMd == null ? "" : note.bodyMd;
        return SensitiveScanner.scan(note.key, IndexBlocks.descOf(note), body,
                ChunkProfile.forNote(note.noteType, note.layer), SensitiveRules.ambient());
    }

    /**
     * 设一个知识块的治理状态（draft/verified/deprecated/archived）。
     *
     * 状态写在同一行块 ID 注释上，draft 是缺省值所以不落盘。deprecated 与 archived
     * 立刻退出 AI 档位，archived 连人用档位也不给——生效不需要重建索引。
     */
    public BlockDetail setBlockStatus(String blockId, String status) {
        String wanted = status == null ? "" : status.strip().toLowerCase(Locale.ROOT);
        if (!BlockMeta.STATUSES.contains(wanted)) {
            throw new WebException(400, "块状态只认 draft/verified/deprecated/archived，收到 " + status);
        }
        return patchBlockIdLine(blockId, body -> BlockStatus.apply(body, blockId, wanted));
    }

    /**
     * 一次改一组块治理属性：type / scope / by / src 都写在同一条 ID 行上。
     *
     * 请求里传 null 表示不动这一项，传空串/空列表表示摘掉。by 与 src 只收块 ID：
     * 「会话结论」这类叙述性来源写进 src= 只会在体检里变成一条假的悬空引用，它该留在正文里。
     */
    public BlockDetail setBlockAttributes(String blockId, BlockAttrsRequest req) {
        String id = BlockSensitivity.knowledgeId(normalizeBlockId(blockId));
        String type = req.type == null ? null : req.type.strip();
        if (type != null && !type.isEmpty() && !NOTE_TYPES.contains(type)) {
            throw new WebException(400, "块类型只认 " + String.join("/", NOTE_TYPES) + "，留空表示继承笔记；收到 "
                    + req.type);
        }
        String superseded = req.supersededBy == null ? null : blockRef(req.supersededBy, "取代者");
        List<String> sources = req.sources == null ? null : new ArrayList<>();
        if (req.sources != null) {
            for (String raw : req.sources) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                String ref = blockRef(raw, "来源");
                if (ref != null && !sources.contains(ref)) {
                    sources.add(ref);
                }
            }
        }
        return patchBlockIdLine(id, body -> BlockAttributes.apply(body, id,
                type == null ? BlockAttributes.typeOf(body, id) : type,
                req.scope == null ? BlockAttributes.scopeOf(body, id) : req.scope.strip(),
                superseded == null ? BlockAttributes.supersededByOf(body, id) : superseded,
                sources == null ? BlockAttributes.sourcesOf(body, id) : sources));
    }

    /** 把属性框里的引用归成知识块 ID；认不出就 400，空串返回 null（表示摘掉）。 */
    private static String blockRef(String raw, String what) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String ref = BlockSensitivity.knowledgeId(BlockIdCodec.normalizeRef(raw));
        if (!BlockIdCodec.isValidId(ref)) {
            throw new WebException(400, what + "只能填块 ID（ku_xxxxxxxx），收到 " + raw);
        }
        return ref;
    }

    /**
     * 改一个块的 ID 行属性并落盘：敏感标记和状态标记走同一条路径。
     *
     * 空改动（正文一字未变）不保存、不索引，另一端不会因为一次点击多出一个版本号。
     */
    private BlockDetail patchBlockIdLine(String blockId, UnaryOperator<String> patch) {
        synchronized (writeLock) {
            KnowledgeBlock block = service.blockRepository().getBlock(blockId)
                    .orElseThrow(() -> new WebException(404, "知识块不存在: " + blockId));
            NoteDto note = service.loadByKey(block.noteKey());
            if (note == null) {
                throw new WebException(404, "笔记不存在: " + block.noteKey());
            }
            if (note.encrypted) {
                throw new WebException(423, "私密笔记的正文在服务端只是密文，改不了块 ID 行；它整篇都不建索引，本来就搜不到");
            }
            String body = note.bodyMd == null ? "" : note.bodyMd;
            if (!BlockSensitivity.hasIdLine(body, blockId)) {
                throw new WebException(409, "这个块还没有块 ID 行，先保存一次笔记补齐后再改");
            }
            note.bodyMd = patch.apply(body);
            if (note.bodyMd.equals(body)) {
                return block(blockId);
            }
            note.updatedAt = System.currentTimeMillis();
            service.save(note);
            indexer.indexNote(note);
            events.publish("notes", Map.of("reason", "saved", "key", note.key, "version", note.version));
            return block(blockId);
        }
    }

    /**
     * 一个块的历史正文版本，新版本在前。上限取 {@code kb.block.history.max}：设 0 时
     * 保存路径不再留历史，这里也如实返回空列表，而不是把残留的旧行翻出来。
     */
    public List<BlockHistoryEntry> blockHistory(String blockId) {
        String id = BlockSensitivity.knowledgeId(normalizeBlockId(blockId));
        int limit = AppConfig.getInstance().getInt(ConfigKeys.KB_BLOCK_HISTORY_MAX);
        if (limit <= 0) {
            return List.of();
        }
        List<BlockHistoryEntry> out = new ArrayList<>();
        for (BlockCatalog.HistoryRow r : service.blockRepository().history(id, limit)) {
            out.add(new BlockHistoryEntry(r.id(), r.blockId(), r.noteKey(), r.savedAt(), r.noteVersion(),
                    r.title(), r.body(), r.type(), r.status(), r.scope(), r.supersededBy(),
                    r.sources(), r.sensitivity()));
        }
        return out;
    }

    /**
     * 把块回滚到某一版历史正文。只恢复标题与正文，ID 行与当前治理状态不受影响；
     * 回滚本身再留一份当前内容的历史，所以回滚错了还能再回滚回去。
     */
    public BlockRollbackOutcome rollbackBlock(String blockId, long historyId) {
        synchronized (writeLock) {
            String id = BlockSensitivity.knowledgeId(normalizeBlockId(blockId));
            NoteService.RollbackOutcome outcome;
            try {
                outcome = service.rollbackBlock(id, historyId);
            } catch (IllegalArgumentException e) {
                throw new WebException(404, e.getMessage());
            } catch (IllegalStateException e) {
                throw new WebException(409, e.getMessage());
            }
            if (outcome.changed()) {
                NoteDto note = service.loadByKey(outcome.noteKey());
                if (note != null) {
                    indexer.indexNote(note);
                }
                events.publish("notes", Map.of("reason", "saved", "key", outcome.noteKey(),
                        "version", outcome.version()));
                logger.info("[块历史] 回滚 {} → {} v{}", id, outcome.noteKey(), outcome.version());
            }
            return new BlockRollbackOutcome(outcome.changed(), outcome.noteKey(), outcome.blockId(),
                    outcome.version(), outcome.title(),
                    outcome.changed()
                            ? "已把 " + id + " 恢复为历史正文（" + outcome.noteKey() + " v" + outcome.version() + "）"
                            : "历史正文与当前内容一致，没有改动");
        }
    }

    // ==================== 目录与分类 ====================

    public KbDirectory.Snapshot tree() {
        return KbDirectory.build(repository.findAllMetadata(), taxonomy(),
                service.blockRepository().blockCounts());
    }

    public Taxonomy taxonomy() {
        return Taxonomy.loadReadOnly(storage.getNotesDir());
    }

    public TaxonomyResponse taxonomyDto() {
        Taxonomy t = taxonomy();
        List<TaxonomyDomain> domains = new ArrayList<>();
        for (Taxonomy.Domain d : t.domains()) {
            List<TaxonomyTopic> topics = new ArrayList<>();
            for (Taxonomy.Topic tp : d.topics()) {
                topics.add(new TaxonomyTopic(tp.name(), tp.aliases()));
            }
            domains.add(new TaxonomyDomain(d.name(), topics));
        }
        return new TaxonomyResponse(t.version(), domains,
                NOTE_TYPES,
                List.of(NoteDto.LAYER_CURATED, NoteDto.LAYER_RAW),
                List.of(NoteDto.VISIBILITY_HUMAN, NoteDto.VISIBILITY_AI, NoteDto.VISIBILITY_PRIVATE));
    }

    // ==================== 知识库体检 ====================

    /** 上次体检结果；还没跑过就现生成一份。 */
    public HealthReport kbHealth() {
        HealthReport cached = cachedHealth;
        return cached != null ? cached : generateKbHealth();
    }

    /**
     * 重新体检并落盘。近重复是两两比对，几千块要几秒，接口在请求线程里同步跑；
     * 桌面端点「体检」时本就预期等一下，不值得为它再开线程池。
     */
    public HealthReport generateKbHealth() {
        synchronized (healthLock) {
            long now = System.currentTimeMillis();
            int days = AppConfig.getInstance().getInt(ConfigKeys.KB_HEALTH_POPULAR_DAYS);
            List<NoteDto> notes = repository.findAllMetadata();
            List<BlockCatalog.BlockRow> rows = service.blockRepository().allCatalogRows();
            List<BlockVector> vectors = indexer.allVectors();
            Map<String, Integer> picks = searchLog.pickCountsSince(now - days * DAY_MS);
            KbHealthReport.Report report = KbHealthReport.generate(
                    storage.getNotesDir(), notes, rows, vectors, picks, now);

            List<HealthSection> sections = new ArrayList<>();
            for (KbHealthReport.Section s : report.sections()) {
                List<HealthFinding> findings = new ArrayList<>();
                for (KbHealthReport.Finding f : s.findings()) {
                    findings.add(new HealthFinding(f.blockId(), f.noteKey(), f.title(), f.startLine(),
                            f.otherBlockId(), f.otherNoteKey(), f.otherTitle(), f.detail()));
                }
                sections.add(new HealthSection(s.key(), s.title(), s.summary(), findings));
            }
            HealthReport dto = new HealthReport(report.generatedAt(),
                    report.file() == null ? "" : report.file().toString(),
                    report.markdown(), report.notes(), report.blocks(), sections);
            cachedHealth = dto;
            return dto;
        }
    }

    public GuessResult guess(String key) {
        NoteDto note = service.loadByKey(key);
        if (note == null) {
            throw new WebException(404, "笔记不存在: " + key);
        }
        TaxonomyGuesser.Guess keyword = TaxonomyGuesser.matchKeyword(taxonomy(), note.key, note.desc);
        if (keyword != null) {
            return new GuessResult(keyword.domain(), keyword.topic(), keyword.source());
        }
        if (!EmbeddingService.getInstance().isAvailable()) {
            return new GuessResult(NoteDto.DEFAULT_DOMAIN, NoteDto.DEFAULT_TOPIC, "unavailable");
        }
        TaxonomyGuesser guesser = new TaxonomyGuesser(taxonomy(), EmbeddingService.getInstance()::embed,
                AppConfig.getInstance().getDouble(ConfigKeys.KB_GUESS_MIN_SCORE));
        TaxonomyGuesser.Guess guess = guesser.guess(note.key, note.desc, note.bodyMd, repository.findAll());
        return new GuessResult(guess.domain(), guess.topic(), guess.source());
    }

    // ==================== 检索与联想 ====================

    public SearchResponse search(String query, String tier, Map<String, String> params) {
        return search(query, tier, params, SearchLog.ACTOR_HUMAN);
    }

    public SearchResponse search(String query, String tier, Map<String, String> params, String actor) {
        long t0 = System.currentTimeMillis();
        if (query == null || query.isBlank()) {
            throw new WebException(400, "查询不能为空");
        }
        SearchProfile profile = "ai".equalsIgnoreCase(tier) ? SearchProfile.AI : SearchProfile.HUMAN;
        SearchFilter filter = filterFor(profile, params);

        List<LuceneVectorSearchService.VectorSearchResult> raw = indexer.search(query.strip(), profile, filter);
        List<SearchHit> hits = new ArrayList<>(raw.size());
        for (LuceneVectorSearchService.VectorSearchResult r : raw) {
            List<String> channels = new ArrayList<>();
            r.channels.forEach(c -> channels.add(c.name()));
            hits.add(new SearchHit(r.docId, r.noteKey, r.noteDesc, r.blockId, r.h1Title, r.sectionTitle,
                    r.path, r.startLine, r.content, r.status, r.supersededBy, r.scope, r.sources,
                    r.updatedAt, channels, r.score, MountedSources.LOCAL));
        }
        if (profile == SearchProfile.AI) {
            hits = withMountedSources(query.strip(), params, profile, hits);
        }
        Map<String, Double> weights = new LinkedHashMap<>();
        com.gt.kb.search.HybridSearcher.weights().forEach((k, v) -> weights.put(k.name(), v));
        boolean available = indexer.available()
                || hits.stream().anyMatch(h -> !MountedSources.LOCAL.equals(h.source()));
        String message = indexer.available() ? "" : String.valueOf(indexer.status().get("message"));
        long took = System.currentTimeMillis() - t0;
        logSearch(query.strip(), profile, params, hits, took, available, actor);
        return new SearchResponse(query.strip(), profile.name().toLowerCase(Locale.ROOT), hits, hits.size(),
                took, available, message, weights,
                profile.topK(), profile.candidates(),
                profile.perNoteQuota() == Integer.MAX_VALUE ? 0 : profile.perNoteQuota(), profile.fullBody());
    }

    /**
     * AI 档位才合并挂载的只读知识源（{@code kb.sources}）。
     *
     * 外部命中固定排在本地命中之后：两边是不同语料，BM25/RRF 分数不可比，硬混排会给出
     * 解释不了的顺序。每个源最多补 {@code kb.source.per.source.topk} 条，外部合计最多占
     * topK 的一半，本地结果始终占多数。与本地重合的块 ID 直接跳过——同一个库导出再挂回来时
     * 不该出现两遍。人档位不合并：外部块点不开、也不能反馈，混进人看的列表只会添乱。
     */
    private List<SearchHit> withMountedSources(String query, Map<String, String> params,
                                               SearchProfile profile, List<SearchHit> local) {
        int perSource = AppConfig.getInstance().getInt(ConfigKeys.KB_SOURCE_PER_SOURCE_TOPK);
        if (perSource <= 0) {
            return local;
        }
        int mountCap = Math.min(perSource * mountedSources.aliases().size(), profile.topK() / 2);
        List<MountedSources.Labeled> labeled = mountedSources.search(query, params, perSource, mountCap);
        return mergeMounted(local, labeled, profile.topK());
    }

    /** 本地在前、外部在后；与本地重合的块 ID 跳过；外部整体不超过 topK 的一半。 */
    static List<SearchHit> mergeMounted(List<SearchHit> local, List<MountedSources.Labeled> labeled,
                                        int topK) {
        if (labeled.isEmpty()) {
            return local;
        }
        Set<String> localIds = new HashSet<>();
        for (SearchHit h : local) {
            if (h.blockId() != null && !h.blockId().isBlank()) {
                localIds.add(h.blockId());
            }
        }
        List<MountedSources.Labeled> uniq = new ArrayList<>();
        for (MountedSources.Labeled l : labeled) {
            if (!localIds.contains(l.hit().blockId())) {
                uniq.add(l);
            }
        }
        // 外部源合计最多占一半，即使调用方给多了也不许挤掉全部本地结果
        int mountLimit = Math.max(0, topK / 2);
        if (uniq.size() > mountLimit) {
            uniq = uniq.subList(0, mountLimit);
        }
        int localCap = Math.max(0, topK - uniq.size());
        List<SearchHit> out = new ArrayList<>(Math.min(local.size(), localCap) + uniq.size());
        out.addAll(local.subList(0, Math.min(localCap, local.size())));
        for (MountedSources.Labeled l : uniq) {
            com.gt.kb.source.SnapshotSource.Hit h = l.hit();
            out.add(new SearchHit(l.alias() + ":" + h.blockId(), h.noteKey(), h.noteDesc(), h.blockId(),
                    null, h.title(), h.breadcrumb(), h.startLine(), h.body(), h.status(), null, null,
                    List.of(), 0L, List.of(), h.score(), l.alias()));
        }
        return out;
    }

    /**
     * 记一行检索日志：谁问了什么、走的哪档、回来几条、排在前面的是哪些块。
     *
     * 在检索算完之后再写，took 因此不含写日志本身；写不进去由 SearchLog 自己吞掉，
     * 调参用的记录不该让一次已经成功的检索变成失败。
     */
    private void logSearch(String query, SearchProfile profile, Map<String, String> params,
                           List<SearchHit> hits, long tookMs, boolean available, String actor) {
        List<String> wanted = new ArrayList<>();
        for (String name : new String[]{"domain", "topic", "type", "visibility", "layer"}) {
            String v = params.get(name);
            if (v != null && !v.isBlank()) {
                wanted.add(name + "=" + v);
            }
        }
        StringBuilder top = new StringBuilder();
        for (int i = 0; i < hits.size() && i < 3; i++) {
            if (i > 0) {
                top.append(' ');
            }
            top.append(hits.get(i).docId());
        }
        searchLog.write(query, profile.name().toLowerCase(Locale.ROOT), hits.size(), tookMs,
                available, String.join(" ", wanted), top.toString(), actor);
    }

    /**
     * 记一次检索结果点开。
     *
     * 只做统计，不校验可见性：能点开说明人已经拿到了这条结果。块 ID 统一归成 ku_ 形态，
     * 非法值按空处理（note 级命中本来就没有块 ID），免得脏数据把健康报告的聚合搅乱。
     */
    public OkResponse recordPick(PickRequest req) {
        if (req == null) {
            throw new WebException(400, "缺少请求体");
        }
        String blockId = req.blockId == null ? "" : req.blockId.strip();
        if (!blockId.isEmpty()) {
            try {
                blockId = com.gt.kb.id.BlockIdCodec.normalize(blockId);
            } catch (IllegalArgumentException e) {
                blockId = "";
            }
        }
        searchLog.writePick(blockId, req.noteKey, req.query, req.tier, SearchLog.ACTOR_HUMAN);
        return new OkResponse(true, "已记录");
    }

    /** 与桌面首行联想同口径：先 key 前缀，无结果再按描述包含。 */
    public List<Suggestion> suggest(String prefix) {
        String q = prefix == null ? "" : prefix.strip();
        if (q.startsWith(":") || q.startsWith("：")) {
            q = q.substring(1);
        }
        if (q.isEmpty()) {
            return List.of();
        }
        Map<String, Integer> counts = service.blockRepository().blockCounts();
        List<NoteDto> found = repository.searchByKeyPrefix(q, 20);
        String match = "key";
        if (found.isEmpty()) {
            found = repository.searchByDescContains(q, 20);
            match = "desc";
        }
        List<Suggestion> out = new ArrayList<>();
        for (NoteDto n : found) {
            if (n.key == null || n.key.isBlank() || n.deleted) {
                continue;
            }
            out.add(new Suggestion(n.key, n.desc == null ? n.title : n.desc, n.domain, n.topic,
                    n.encrypted, counts.getOrDefault(n.key, 0), match));
        }
        return out;
    }

    /**
     * 首行「key/前缀」直达块。分隔符与候选条数走配置，切分规则与桌面端共用 {@link BlockPrefixQuery}。
     *
     * key 必须精确命中一篇未删除的笔记，否则返回空列表，让前端退回普通的笔记联想——
     * 描述里本来就带斜杠的笔记因此不受影响。私密笔记不给候选：正文是密文，
     * 块目录里没有可用标题，列出来也只是空壳。
     */
    public List<BlockSummary> suggestBlocks(String text) {
        String separator = AppConfig.getInstance().getString(ConfigKeys.SEARCH_BLOCK_SEPARATOR);
        var parsed = BlockPrefixQuery.parse(text, separator);
        if (parsed.isEmpty()) {
            return List.of();
        }
        NoteDto n = repository.findByKey(parsed.get().noteKey());
        if (n == null || n.deleted || n.encrypted || n.key == null) {
            return List.of();
        }
        int limit = AppConfig.getInstance().getInt(ConfigKeys.SEARCH_BLOCK_PREFIX_LIMIT);
        return service.blockRepository().searchBlockTitlePrefix(n.key, parsed.get().prefix(), limit);
    }

    // ==================== AI 作用域（agent 令牌与 MCP 工具共用） ====================

    /**
     * agent 检索：档位写死 AI，actor 记成 {@code ai:<客户端>}。
     *
     * 请求里带 tier 也丢掉——agent 令牌没有「换成人档位」这条路，那等于把整库交出去。
     * 可见性收窄仍走 {@link #filterFor}，参数只能在 AI 白名单以内再收窄。
     */
    public SearchResponse aiSearch(String query, Map<String, String> params, String actor) {
        Map<String, String> p = new LinkedHashMap<>(params);
        p.remove("tier");
        return search(query, "ai", p, actor);
    }

    /**
     * 按 ID 取块，只给 AI 可见的那部分。
     *
     * 不可见一律 404「不存在」而不是 403：403 等于告诉 agent「这块有，只是不给你看」，
     * 存在性本身就是信息。判定与索引共用 {@link IndexBlocks#visibleToAi}，
     * 所以检索搜不到的块，猜 ID 直接取也拿不到。
     */
    public AiBlock aiBlock(String blockId) {
        KnowledgeBlock block = service.blockRepository().getBlock(blockId).orElse(null);
        if (block == null) {
            // 本地没有：可能是 kb.sources 挂载源里的块，cite 要能按 ID 取回
            return mountedBlock(blockId);
        }
        NoteDto note = aiNote(block.noteKey());
        String body = note.bodyMd == null ? "" : note.bodyMd;
        if (!IndexBlocks.visibleToAi(block, body)) {
            throw new WebException(404, "知识块不存在: " + blockId);
        }
        return new AiBlock(block.id(), note.key, IndexBlocks.descOf(note),
                SensitiveMask.forAi(block.title()), block.path().stream().map(SensitiveMask::forAi).toList(),
                SensitiveMask.forAi(block.body()), block.meta().status(), BlockAuthor.of(body, block.id()),
                block.startLine(), block.endLine(),
                NoteDto.orDefault(note.domain, NoteDto.DEFAULT_DOMAIN),
                NoteDto.orDefault(note.topic, NoteDto.DEFAULT_TOPIC), note.updatedAt,
                canWrite(note, block.id(), BlockAuthor.of(body, block.id())), MountedSources.LOCAL);
    }

    /**
     * 挂载源里的块：正文、标题都是导出时那一份（已按 AI 可见口径剔除与打码），
     * 没有作者与更新时间，也永远不可写——外部项目的数据只能由那边的人去改。
     */
    private AiBlock mountedBlock(String blockId) {
        MountedSources.Labeled found = mountedSources.find(blockId);
        if (found == null) {
            throw new WebException(404, "知识块不存在: " + blockId);
        }
        com.gt.kb.source.SnapshotSource.Hit h = found.hit();
        List<String> path = h.breadcrumb() == null || h.breadcrumb().isBlank()
                ? List.of() : List.of(h.breadcrumb().split(" > "));
        return new AiBlock(h.blockId(), h.noteKey(), h.noteDesc(), h.title(), path, h.body(), h.status(), "",
                h.startLine(), h.endLine(), h.domain(), h.topic(), 0L, false, found.alias());
    }

    /** 一篇笔记里 AI 可见的块清单，不含正文。 */
    public List<AiBlockRef> aiBlocks(String noteKey) {
        NoteDto note = aiNote(noteKey);
        String body = note.bodyMd == null ? "" : note.bodyMd;
        List<AiBlockRef> out = new ArrayList<>();
        for (KnowledgeBlock b : service.blockRepository().listBlocks(noteKey)) {
            if (IndexBlocks.visibleToAi(b, body)) {
                String author = BlockAuthor.of(body, b.id());
                out.add(new AiBlockRef(b.id(), SensitiveMask.forAi(b.title()),
                        b.path().stream().map(SensitiveMask::forAi).toList(), b.meta().status(), author,
                        b.startLine(), b.endLine(), canWrite(note, b.id(), author)));
            }
        }
        return out;
    }

    /**
     * 分类词表 + 各主题下 AI 可见的笔记数与块数。
     *
     * 词表本身全给（那是人定的分类口径，不是笔记内容），数量只数 AI 可见的笔记：
     * 把 human 笔记的块数报出去，等于从数量上泄露「这里还有多少东西你没看到」。
     */
    public AiTopics aiTopics() {
        Map<String, int[]> counts = new LinkedHashMap<>();
        for (Taxonomy.Domain d : taxonomy().domains()) {
            for (Taxonomy.Topic t : d.topics()) {
                counts.putIfAbsent(d.name() + "\u0000" + t.name(), new int[2]);
            }
        }
        int noteCount = 0;
        int blockCount = 0;
        for (NoteDto meta : repository.findAllMetadata()) {
            if (!isAiVisible(meta)) {
                continue;
            }
            NoteDto note = service.loadByKey(meta.key);
            if (note == null) {
                continue;
            }
            String body = note.bodyMd == null ? "" : note.bodyMd;
            int visible = 0;
            for (KnowledgeBlock b : service.blockRepository().listBlocks(note.key)) {
                if (IndexBlocks.visibleToAi(b, body)) {
                    visible++;
                }
            }
            String domain = NoteDto.orDefault(note.domain, NoteDto.DEFAULT_DOMAIN);
            String topic = NoteDto.orDefault(note.topic, NoteDto.DEFAULT_TOPIC);
            int[] c = counts.computeIfAbsent(domain + "\u0000" + topic, k -> new int[2]);
            c[0]++;
            c[1] += visible;
            noteCount++;
            blockCount += visible;
        }
        List<AiTopic> topics = new ArrayList<>(counts.size());
        counts.forEach((k, c) -> {
            int split = k.indexOf('\u0000');
            topics.add(new AiTopic(k.substring(0, split), k.substring(split + 1), c[0], c[1]));
        });
        return new AiTopics(noteCount, blockCount, topics);
    }

    /** agent 提议一块新知识：只进收件箱，不碰笔记。 */
    public AiInbox.Proposal aiPropose(String actor, String noteKey, String domain, String topic,
                                      String title, String body, String scope, List<String> sources) {
        requireWriteEnabled();
        if (noteKey != null && !noteKey.isBlank()) {
            // 指定了目标就必须是 AI 可见的笔记：往 human 笔记里塞内容等于绕过人的可见性决定
            aiNote(noteKey);
        }
        AiInbox.Proposal p = inbox.add(actor, noteKey, domain, topic, title, body, scope, sources);
        events.publish("ai", Map.of("reason", "proposed", "id", p.id()));
        return p;
    }

    /** agent 对块反馈。不可见的块连反馈都不收，否则这个接口就成了存在性探针。 */
    public void aiFeedback(String actor, String blockId, String verdict, String comment) {
        requireWriteEnabled();
        AiBlock block = aiBlock(blockId);
        // 挂载源是别人的只读快照，反馈没有落地的地方，直接拒绝而不是静默丢弃
        if (!MountedSources.LOCAL.equals(block.source())) {
            throw new WebException(403, "挂载的只读知识源不收集反馈: " + block.source());
        }
        searchLog.writeFeedback(block.blockId(), block.noteKey(), verdict, comment, actor);
        events.publish("ai", Map.of("reason", "feedback", "blockId", block.blockId()));
    }

    private void requireWriteEnabled() {
        if (!AppConfig.getInstance().getBoolean(ConfigKeys.MCP_WRITE_ENABLED)) {
            throw new WebException(403, "AI 写入未启用（mcp.write.enabled=false），只能检索与读取");
        }
    }

    // ==================== 归属与写入授权 ====================

    /**
     * 这一块 AI 能不能直接改：自己沉淀的块（{@code author=ai}）自己能维护；人写的块默认只读，
     * 要么人点名授权（整篇或单块），要么显式打开 {@code kb.ai.write.human} 总开关。
     * 可见性是另一道门，先过 {@link #aiNote}/{@link #aiBlock} 才轮到这里。
     */
    private boolean canWrite(NoteDto note, String blockId, String author) {
        AppConfig cfg = AppConfig.getInstance();
        if (!cfg.getBoolean(ConfigKeys.MCP_WRITE_ENABLED)) {
            return false;
        }
        if (BlockIdCodec.AUTHOR_AI.equals(author)) {
            return cfg.getBoolean(ConfigKeys.KB_AI_WRITE_AI_OWN);
        }
        if (cfg.getBoolean(ConfigKeys.KB_AI_WRITE_HUMAN)) {
            return true;
        }
        return grantsEnabled() && (grants.allowsBlock(blockId) || grants.allowsNote(note.key));
    }

    private static boolean grantsEnabled() {
        return AppConfig.getInstance().getBoolean(ConfigKeys.KB_AI_GRANTS_ENABLED);
    }

    /** 没补 ID 的块拿的是临时 ID，agent 传进来该是 400 而不是 500。 */
    private static String normalizeBlockId(String id) {
        try {
            return BlockIdCodec.normalize(id);
        } catch (IllegalArgumentException e) {
            throw new WebException(400, e.getMessage());
        }
    }

    /** 授权落在知识块上：二次切分段没有自己的 ID 行，改写也只能整块改，授给 #pN 永远匹配不上。 */
    private static String grantBlockId(String id) {
        return BlockSensitivity.knowledgeId(normalizeBlockId(id));
    }

    private void requireAiWrite(NoteDto note, String blockId, String author) {
        requireWriteEnabled();
        if (canWrite(note, blockId, author)) {
            return;
        }
        if (BlockIdCodec.AUTHOR_AI.equals(author)) {
            throw new WebException(403, "AI 直接改写自己创建的块已关闭（kb.ai.write.ai.own=false）");
        }
        throw new WebException(403, "人工创建的知识默认只读：要 AI 直接改，请在 AI 面板授权笔记 "
                + note.key + " 或块 " + blockId + "；否则用 kb_propose_block 提议，由人采纳");
    }

    /**
     * AI 直接改写一个块的正文（标题可选一并改）。
     *
     * 只动这一块：标题行与 ID 行原样保留，ID 行上的 author/status/sensitivity 是这块的身份与治理状态，
     * 重写正文不该把它们抹掉。落盘走与人编辑同一条保存路径，版本号、块目录、差量索引都照常。
     */
    public AiWriteOutcome aiUpdateBlock(String actor, String blockId, String title, String body) {
        synchronized (writeLock) {
            String id = normalizeBlockId(blockId);
            if (id.indexOf('#') >= 0) {
                throw new WebException(400, "索引子块不能直接改写，请用所属知识块 ID: " + id);
            }
            AiBlock visible = aiBlock(id);
            if (!MountedSources.LOCAL.equals(visible.source())) {
                throw new WebException(403, "挂载的只读知识源不能改写: " + visible.source());
            }
            NoteDto note = aiNote(visible.noteKey());
            requireAiWrite(note, visible.blockId(), visible.author());
            String text = note.bodyMd == null ? "" : note.bodyMd;
            if (!BlockSensitivity.hasIdLine(text, visible.blockId())) {
                throw new WebException(409, "这块还没有 ID 行，改写保不住块身份：请先在桌面端保存一次补齐 ID");
            }
            String newBody = body == null ? "" : body.strip();
            if (newBody.isEmpty()) {
                throw new WebException(400, "正文不能为空");
            }
            requireWriteSize(newBody);
            KnowledgeBlock block = service.blockRepository().getBlock(visible.blockId())
                    .orElseThrow(() -> new WebException(404, "知识块不存在: " + visible.blockId()));
            try {
                note.bodyMd = BlockSpanEditor.replace(text, block, title, newBody);
            } catch (IllegalStateException e) {
                throw new WebException(409, e.getMessage());
            }
            note.updatedAt = System.currentTimeMillis();
            service.save(note);
            indexer.indexNote(note);
            events.publish("notes", Map.of("reason", "saved", "key", note.key, "version", note.version));
            events.publish("ai", Map.of("reason", "updated", "blockId", visible.blockId(), "actor", actor == null ? "" : actor));
            logger.info("[AI] 直接改写块 {} → {} v{} actor={}", visible.blockId(), note.key, note.version, actor);
            return writeOutcome(note.key, visible.blockId(), note.version,
                    "已改写 " + visible.blockId() + "（" + note.key + " v" + note.version + "）");
        }
    }

    /**
     * AI 直接追加一个新块（{@code author=ai}、draft）。
     *
     * 默认不开放：往人写的笔记里塞内容要人点头，所以没授权时返回 403 并指回提议通道，
     * 而不是悄悄改成提议——agent 需要知道自己这次到底写没写进去。
     */
    public AiWriteOutcome aiAppendBlock(String actor, String noteKey, String domain, String topic,
                                        String title, String body, String scope, List<String> sources) {
        synchronized (writeLock) {
            requireWriteEnabled();
            NoteDto target;
            if (noteKey != null && !noteKey.isBlank()) {
                target = aiNote(noteKey);
            } else {
                NoteDto suggested = suggestTarget(domain, topic);
                if (suggested == null) {
                    throw new WebException(409, "没找到合适的目标笔记，请指定 noteKey");
                }
                target = aiNote(suggested.key);
            }
            boolean direct = AppConfig.getInstance().getBoolean(ConfigKeys.KB_AI_APPEND_DIRECT)
                    || (grantsEnabled() && grants.allowsNote(target.key));
            if (!direct) {
                throw new WebException(403, "笔记 " + target.key + " 未开放 AI 直接追加：请在 AI 面板授权这篇，"
                        + "或改用 kb_propose_block 进人工审核队列");
            }
            if (title == null || title.isBlank()) {
                throw new WebException(400, "缺少标题");
            }
            if (title.length() > AiInbox.maxTitle()) {
                throw new WebException(400, "标题过长（上限 " + AiInbox.maxTitle() + " 字）");
            }
            String newBody = body == null ? "" : body.strip();
            if (newBody.isEmpty()) {
                throw new WebException(400, "正文不能为空");
            }
            requireWriteSize(newBody);
            String blockId = AppConfig.getInstance().getBoolean(ConfigKeys.KB_ID_AUTO_ASSIGN)
                    ? freshBlockId(target) : null;
            AiInbox.Proposal content = new AiInbox.Proposal(null, System.currentTimeMillis(), actor,
                    target.key, domain, topic, title.strip(), newBody, scope,
                    sources == null ? List.of() : sources);
            target.bodyMd = appendSection(target, content, blockId);
            target.updatedAt = System.currentTimeMillis();
            service.save(target);
            indexer.indexNote(target);
            events.publish("notes", Map.of("reason", "saved", "key", target.key, "version", target.version));
            events.publish("ai", Map.of("reason", "appended", "key", target.key, "actor", actor == null ? "" : actor));
            logger.info("[AI] 直接追加块 {} → {} v{} actor={}", blockId, target.key, target.version, actor);
            return writeOutcome(target.key, blockId, target.version,
                    "已追加到 " + target.key + (blockId == null ? "（未补块 ID）" : "，块 " + blockId));
        }
    }

    /**
     * 落盘成功不等于检索立刻能看到：stdio 进程与抢锁失败的网页端都是只读接入索引，
     * {@code indexNote} 会被跳过。这时如实回报，否则 agent 以为改完就能搜到，下一步检索不到又改一遍。
     */
    private AiWriteOutcome writeOutcome(String noteKey, String blockId, int version, String message) {
        if (!indexer.isReadOnly()) {
            return new AiWriteOutcome(noteKey, blockId, version, "written", message);
        }
        return new AiWriteOutcome(noteKey, blockId, version, "written-index-pending",
                message + "；本进程只读接入索引，改动已落盘，检索要等持锁端（桌面端/网页端）更新索引后才变");
    }

    private static void requireWriteSize(String body) {
        int max = AppConfig.getInstance().getInt(ConfigKeys.KB_AI_WRITE_MAX_CHARS);
        if (body.length() > max) {
            throw new WebException(400, "正文过长（上限 " + max + " 字），请拆成几块");
        }
    }

    /**
     * AI 写入权限的全貌，agent 与面板共用：不必靠试错摸边界。
     * 授权清单只列 AI 当前看得见的目标——把一篇 human 笔记的授权报给 agent，
     * 等于从授权清单里泄露「这里还有你看不到的东西」。人看全量走 {@link #aiGrants()}。
     */
    public AiWritePolicy aiWritePolicy() {
        AppConfig cfg = AppConfig.getInstance();
        List<AiGrantView> visible = new ArrayList<>();
        for (AiGrantView g : aiGrants()) {
            if (!g.expired() && grantTargetVisible(g)) {
                visible.add(g);
            }
        }
        return new AiWritePolicy(
                cfg.getBoolean(ConfigKeys.MCP_WRITE_ENABLED),
                cfg.getBoolean(ConfigKeys.KB_AI_WRITE_AI_OWN),
                cfg.getBoolean(ConfigKeys.KB_AI_WRITE_HUMAN),
                cfg.getBoolean(ConfigKeys.KB_AI_APPEND_DIRECT),
                cfg.getBoolean(ConfigKeys.KB_AI_GRANTS_ENABLED),
                cfg.getInt(ConfigKeys.KB_AI_GRANT_TTL_DAYS),
                cfg.getInt(ConfigKeys.KB_AI_WRITE_MAX_CHARS),
                visible);
    }

    private boolean grantTargetVisible(AiGrantView g) {
        if (AiWriteGrants.KIND_NOTE.equals(g.kind())) {
            return isAiVisible(service.loadByKey(g.target()));
        }
        return service.blockRepository().getBlock(g.target()).map(b -> {
            NoteDto note = service.loadByKey(b.noteKey());
            String body = note == null || note.bodyMd == null ? "" : note.bodyMd;
            return isAiVisible(note) && IndexBlocks.visibleToAi(b, body);
        }).orElse(false);
    }

    public List<AiGrantView> aiGrants() {
        long now = System.currentTimeMillis();
        List<AiGrantView> out = new ArrayList<>();
        for (AiWriteGrants.Grant g : grants.list()) {
            out.add(new AiGrantView(g.kind(), g.target(), grantDesc(g), g.by(), g.at(), g.until(),
                    g.reason(), g.expired(now)));
        }
        return out;
    }

    private String grantDesc(AiWriteGrants.Grant g) {
        if (AiWriteGrants.KIND_NOTE.equals(g.kind())) {
            NoteDto note = service.loadByKey(g.target());
            return note == null ? "" : IndexBlocks.descOf(note);
        }
        return service.blockRepository().getBlock(g.target()).map(KnowledgeBlock::title).orElse("");
    }

    /**
     * 人授予 AI 直接写入权限。目标必须存在，否则授权清单里会攒下指向空气的条目。
     * 不要求目标当前 AI 可见：可见性与写权限是两件事，人可以先授权再开放可见性。
     */
    public AiGrantView grantAiWrite(String kind, String target, String reason, Integer days) {
        String k = AiWriteGrants.KIND_BLOCK.equals(kind) ? AiWriteGrants.KIND_BLOCK : AiWriteGrants.KIND_NOTE;
        String t = k.equals(AiWriteGrants.KIND_BLOCK) ? grantBlockId(target)
                : (target == null ? "" : target.strip());
        if (t.isEmpty()) {
            throw new WebException(400, "缺少授权目标");
        }
        if (k.equals(AiWriteGrants.KIND_NOTE)) {
            NoteDto note = service.loadByKey(t);
            if (note == null || note.deleted) {
                throw new WebException(404, "笔记不存在: " + t);
            }
        } else if (service.blockRepository().getBlock(t).isEmpty()) {
            throw new WebException(404, "知识块不存在: " + t);
        }
        int ttl = days == null ? AppConfig.getInstance().getInt(ConfigKeys.KB_AI_GRANT_TTL_DAYS) : days;
        if (ttl < 0) {
            throw new WebException(400, "有效天数不能为负");
        }
        AiWriteGrants.Grant g = grants.grant(k, t, SearchLog.ACTOR_HUMAN, reason, ttl);
        events.publish("ai", Map.of("reason", "granted", "kind", k, "target", t));
        return new AiGrantView(g.kind(), g.target(), grantDesc(g), g.by(), g.at(), g.until(), g.reason(), false);
    }

    public OkResponse revokeAiWrite(String kind, String target) {
        String k = AiWriteGrants.KIND_BLOCK.equals(kind) ? AiWriteGrants.KIND_BLOCK : AiWriteGrants.KIND_NOTE;
        String t = k.equals(AiWriteGrants.KIND_BLOCK) ? grantBlockId(target)
                : (target == null ? "" : target.strip());
        if (!grants.revoke(k, t)) {
            throw new WebException(404, "没有这条授权: " + k + " " + t);
        }
        events.publish("ai", Map.of("reason", "revoked", "kind", k, "target", t));
        return new OkResponse(true, "已撤销 " + t + " 的 AI 写入授权");
    }

    private NoteDto aiNote(String key) {
        NoteDto note = key == null ? null : service.loadByKey(key);
        if (!isAiVisible(note)) {
            throw new WebException(404, "笔记不存在: " + key);
        }
        return note;
    }

    private static boolean isAiVisible(NoteDto note) {
        return note != null && !note.deleted
                && NoteDto.VISIBILITY_AI.equals(note.effectiveVisibility());
    }

    // ==================== AI 提议的人工审核 ====================

    public List<ProposalView> proposals() {
        List<ProposalView> out = new ArrayList<>();
        for (AiInbox.Proposal p : inbox.list()) {
            NoteDto target = suggestedTarget(p);
            out.add(new ProposalView(p, target == null ? null : target.key,
                    target == null ? null : target.desc));
        }
        return out;
    }

    public List<SearchLog.Feedback> feedback(int limit, String verdict) {
        return searchLog.recentFeedback(limit, verdict);
    }

    /** AI 面板首屏：开关状态 + 待审数量 + 待处理反馈 + AI 可见语料规模。 */
    public Map<String, Object> aiOverview() {
        AppConfig cfg = AppConfig.getInstance();
        AiTopics topics = aiTopics();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mcpEnabled", cfg.getBoolean(ConfigKeys.MCP_ENABLED));
        out.put("writeEnabled", cfg.getBoolean(ConfigKeys.MCP_WRITE_ENABLED));
        out.put("pending", inbox.list().size());
        out.put("feedbackWrong", searchLog.recentFeedback(Integer.MAX_VALUE, "wrong").size());
        out.put("feedbackOutdated", searchLog.recentFeedback(Integer.MAX_VALUE, "outdated").size());
        out.put("aiNoteCount", topics.noteCount());
        out.put("aiBlockCount", topics.blockCount());
        out.put("inboxFile", inbox.file().toString());
        out.put("writePolicy", aiWritePolicy());
        return out;
    }

    /**
     * 采纳一条提议：追加成一个新块，走正常保存与差量索引路径。
     *
     * 新块一律 draft + {@code author=ai}，要不要升 verified 由人另行决定——采纳只是
     * 「同意把它放进知识库」，不是「同意它已经是对的」。
     */
    public AcceptOutcome acceptProposal(String id, String noteKeyOverride) {
        synchronized (writeLock) {
            AiInbox.Proposal p = inbox.take(id);
            if (p == null) {
                throw new WebException(404, "提议不存在或已处理: " + id);
            }
            try {
                NoteDto target = resolveTarget(p, noteKeyOverride);
                String blockId = AppConfig.getInstance().getBoolean(ConfigKeys.KB_ID_AUTO_ASSIGN)
                        ? freshBlockId(target) : null;
                target.bodyMd = appendSection(target, p, blockId);
                target.updatedAt = System.currentTimeMillis();
                service.save(target);
                indexer.indexNote(target);
                String reported = containingBlock(target.key, blockId);
                events.publish("notes", Map.of("reason", "saved", "key", target.key, "version", target.version));
                events.publish("ai", Map.of("reason", "accepted", "id", id, "key", target.key));
                String message = "已采纳到 " + target.key + (reported == null ? "（未补块 ID）" : "，块 " + reported);
                if (!NoteDto.VISIBILITY_AI.equals(target.effectiveVisibility())) {
                    message += "；这篇是 " + target.effectiveVisibility() + " 可见，AI 检索不到它";
                }
                logger.info("[AI] 采纳提议 {} → {} {}", id, target.key, reported);
                return new AcceptOutcome(target.key, reported, target.version, message);
            } catch (RuntimeException e) {
                inbox.restore(p);
                throw e;
            }
        }
    }

    public OkResponse rejectProposal(String id) {
        synchronized (writeLock) {
            AiInbox.Proposal p = inbox.take(id);
            if (p == null) {
                throw new WebException(404, "提议不存在或已处理: " + id);
            }
            events.publish("ai", Map.of("reason", "rejected", "id", id));
            logger.info("[AI] 驳回提议 {} actor={}", id, p.actor());
            return new OkResponse(true, "已驳回 " + id);
        }
    }

    /** 提议正文 + 适用/来源脚注。脚注用引用块，免得被当成知识本身读进去。 */
    private static String blockTextOf(AiInbox.Proposal p) {
        StringBuilder sb = new StringBuilder(p.body().strip());
        List<String> footer = new ArrayList<>();
        if (p.scope() != null) {
            footer.add("适用：" + p.scope());
        }
        if (p.sources() != null && !p.sources().isEmpty()) {
            footer.add("来源：" + String.join("、", p.sources()));
        }
        if (!footer.isEmpty()) {
            sb.append("\n\n> ").append(String.join("\n> ", footer));
        }
        return sb.toString();
    }

    /**
     * 采纳后对外报的块 ID。整篇单文档的日志里新写的 ID 行不再自成一块，
     * 直接报它等于给出一个取不到的 ID；追加总在文末，承载它的就是最后一块。
     */
    private String containingBlock(String noteKey, String blockId) {
        if (blockId == null || service.blockRepository().getBlock(blockId).isPresent()) {
            return blockId;
        }
        List<KnowledgeBlock> blocks = service.blockRepository().listBlocks(noteKey);
        return blocks.isEmpty() ? null : blocks.get(blocks.size() - 1).id();
    }

    /**
     * 把提议追加成一个新块：标题用这篇笔记的主切分级，标题下紧跟写好的 ID 行。
     *
     * ID 行自己就是切分边界，新块因此一定自成一块，光靠标题可能被并进上一条。
     * {@code author=ai}、{@code scope=} 与能归成块 ID 的 {@code src=} 都与新块在同一次保存里落盘：
     * 先 save 再改 ID 行会多出一个版本号，另一端同步时看着像有人连改两次。
     * 来源里的自由文本（如「会话结论」）不进 src=——那会在体检里变成假的悬空引用，它留在正文脚注里。
     */
    private String appendSection(NoteDto target, AiInbox.Proposal p, String blockId) {
        String title = p.title().replaceAll("^#+\\s*", "").replaceAll("\\s+", " ").strip();
        int level = Math.max(1, new DefaultChunker().primaryLevel(target.bodyMd,
                ChunkProfile.forNote(target.noteType, target.layer).maxHeadingLevel()));
        String idLine = blockId == null ? ""
                : BlockIdCodec.format(new BlockIdCodec.IdLine(blockId, proposalAttrs(p))) + "\n";
        String trimmed = target.bodyMd == null ? "" : target.bodyMd.stripTrailing();
        return (trimmed.isEmpty() ? "" : trimmed + "\n\n")
                + "#".repeat(level) + " " + title + "\n" + idLine + "\n" + blockTextOf(p) + "\n";
    }

    private static Map<String, String> proposalAttrs(AiInbox.Proposal p) {
        Map<String, String> attrs = new LinkedHashMap<>();
        attrs.put(BlockIdCodec.ATTR_AUTHOR, BlockIdCodec.AUTHOR_AI);
        String scope = p.scope() == null ? "" : p.scope().strip();
        if (!scope.isEmpty()) {
            attrs.put(BlockIdCodec.ATTR_SCOPE, scope);
        }
        List<String> refs = new ArrayList<>();
        if (p.sources() != null) {
            for (String raw : p.sources()) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                String ref = BlockSensitivity.knowledgeId(BlockIdCodec.normalizeRef(raw));
                if (BlockIdCodec.isValidId(ref) && !refs.contains(ref)) {
                    refs.add(ref);
                }
            }
        }
        if (!refs.isEmpty()) {
            attrs.put(BlockIdCodec.ATTR_SOURCES, String.join(",", refs));
        }
        return attrs;
    }

    /** 新块 ID：避开本篇已有的和别的笔记占用的，落盘时补 ID 的那一遍才不会把它换掉。 */
    private String freshBlockId(NoteDto target) {
        Set<String> used = new LinkedHashSet<>();
        for (KnowledgeBlock b : service.blockRepository().listBlocks(target.key)) {
            used.add(b.id());
        }
        return BlockIdGenerator.next(id -> used.contains(id)
                || service.blockRepository().isIdTakenByOtherNote(id, target.key));
    }

    private NoteDto resolveTarget(AiInbox.Proposal p, String override) {
        String key = override != null && !override.isBlank() ? override.strip() : p.noteKey();
        if (key != null) {
            NoteDto note = service.loadByKey(key);
            if (note == null) {
                throw new WebException(404, "目标笔记不存在: " + key);
            }
            if (note.deleted) {
                throw new WebException(409, "目标笔记在回收站里: " + key);
            }
            if (note.encrypted) {
                throw new WebException(423, "私密笔记的正文在服务端只是密文，不能往里追加块: " + key);
            }
            return note;
        }
        NoteDto suggested = suggestTarget(p);
        if (suggested == null) {
            throw new WebException(409, "没找到合适的目标笔记，请在采纳时指定一篇");
        }
        return service.loadByKey(suggested.key);
    }

    /**
     * 面板上显示的落点，必须与采纳时真正写入的那一篇一致：提议显式带了 noteKey 就用它，
     * 没有（或那篇已不在）才按 domain/topic 找。两者不一致时人看着建议点采纳，内容却落到别处。
     */
    private NoteDto suggestedTarget(AiInbox.Proposal p) {
        String key = p.noteKey();
        if (key != null && !key.isBlank()) {
            NoteDto note = service.loadByKey(key.strip());
            if (note != null && !note.deleted) {
                return note;
            }
        }
        return suggestTarget(p);
    }

    /** 该主题下最近更新的、开放给 AI 的 curated 笔记；没有就退到「待分类」，再没有就交给人指定。 */
    private NoteDto suggestTarget(AiInbox.Proposal p) {
        return suggestTarget(p.domain(), p.topic());
    }

    private NoteDto suggestTarget(String domain, String topic) {
        String d = domain == null || domain.isBlank() ? NoteDto.DEFAULT_DOMAIN : domain.strip();
        String t = topic == null || topic.isBlank() ? NoteDto.DEFAULT_TOPIC : topic.strip();
        NoteDto found = newestCurated(d, t);
        if (found == null && (!NoteDto.DEFAULT_DOMAIN.equals(d) || !NoteDto.DEFAULT_TOPIC.equals(t))) {
            found = newestCurated(NoteDto.DEFAULT_DOMAIN, NoteDto.DEFAULT_TOPIC);
        }
        return found;
    }

    /**
     * 落点只建议 AI 可见的笔记：采纳是为了让这块知识以后能被检索到，
     * 落进 human 笔记或随笔里等于白采纳。真要放到别处，人在采纳时显式指定，那条路仍然开着。
     */
    private NoteDto newestCurated(String domain, String topic) {
        return repository.findAllMetadata().stream()
                .filter(WebContext::isAiVisible)
                .filter(n -> n.key != null && !n.key.isBlank())
                .filter(n -> NoteDto.LAYER_CURATED.equals(NoteDto.orDefault(n.layer, NoteDto.DEFAULT_LAYER)))
                .filter(n -> domain.equals(NoteDto.orDefault(n.domain, NoteDto.DEFAULT_DOMAIN))
                        && topic.equals(NoteDto.orDefault(n.topic, NoteDto.DEFAULT_TOPIC)))
                .max(Comparator.comparingLong(n -> n.updatedAt))
                .orElse(null);
    }

    // ==================== 配置 ====================

    public ConfigResponse config() {
        AppConfig cfg = AppConfig.getInstance();
        List<ConfigItem> items = new ArrayList<>();
        List<String> categories = new ArrayList<>();
        for (ConfigKeys.Category c : ConfigKeys.Category.values()) {
            if (c == ConfigKeys.Category.ABOUT) {
                continue;
            }
            categories.add(c.label);
        }
        for (ConfigKeys k : ConfigKeys.values()) {
            boolean secret = SECRET_KEYS.contains(k);
            items.add(new ConfigItem(k.key, k.label, k.category.name(), k.category.label,
                    secret ? maskOf(cfg.getString(k)) : currentValue(cfg, k),
                    String.valueOf(k.def), typeOf(k), k.min, k.max, k.needsReindex, secret));
        }
        Map<String, Object> web = new LinkedHashMap<>();
        web.put("enabled", cfg.getBoolean(ConfigKeys.WEB_ENABLED));
        web.put("bind", cfg.getString(ConfigKeys.WEB_BIND));
        web.put("port", cfg.getInt(ConfigKeys.WEB_PORT));
        web.put("sessionTtl", cfg.getInt(ConfigKeys.WEB_SESSION_TTL));
        web.put("syncEnabled", cfg.getBoolean(ConfigKeys.WEB_SYNC_ENABLED));
        web.put("sessions", auth.activeSessions());
        web.put("subscribers", events.subscriberCount());
        return new ConfigResponse(items, categories, cfg.isMasterPasswordSet(), web, indexer.status());
    }

    /**
     * 主密码盐值。单独一条接口，而不是塞进 /api/config：
     * 设置页每次加载都要拉全量配置，把主密码材料混在里面等于随手多发一份，
     * 而只有真的要校验主密码的那一步才需要它。
     */
    public Map<String, Object> masterParams() {
        AppConfig cfg = AppConfig.getInstance();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("set", cfg.isMasterPasswordSet());
        out.put("salt", cfg.isMasterPasswordSet() ? cfg.getString(AppConfig.MASTER_PASSWORD_SALT, "") : "");
        return out;
    }

    /**
     * 校验浏览器派生出的主密码校验值。
     *
     * 主密码本身仍然只在浏览器里做 PBKDF2，服务端只见到结果，
     * 这条接口把一个 boolean 换成了「服务端才有的判据」，代价是一次往返。
     */
    public Map<String, Object> masterVerify(String presentedVerifier) {
        if (presentedVerifier == null || presentedVerifier.isBlank()) {
            throw new WebException(400, "缺少校验值");
        }
        AppConfig cfg = AppConfig.getInstance();
        String stored = cfg.getString(AppConfig.MASTER_PASSWORD_VERIFIER, "");
        boolean ok = !stored.isBlank() && MessageDigest.isEqual(
                stored.strip().getBytes(StandardCharsets.UTF_8),
                presentedVerifier.strip().getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            logger.warn("[Web] 主密码校验失败");
        }
        return Map.of("ok", ok);
    }

    /**
     * 取回一个被遮蔽的机密配置项真值。
     *
     * 只有登录会话走得到（agent 令牌不在 WebMain 的白名单里），每次取回留一条日志：
     * 令牌被谁看过，事后至少查得出来。
     */
    public Map<String, Object> revealSecret(String key) {
        ConfigKeys k = ConfigKeys.byKey(key);
        if (k == null || !SECRET_KEYS.contains(k)) {
            throw new WebException(400, "不是可取回的机密配置项: " + key);
        }
        logger.info("[Web] 已取回机密配置项 {}", k.key);
        String value = AppConfig.getInstance().getString(k);
        return Map.of("key", k.key, "value", value == null ? "" : value);
    }

    public List<String> updateConfig(ConfigRequest req) {
        AppConfig cfg = AppConfig.getInstance();
        List<String> needsReindex = new ArrayList<>();
        synchronized (writeLock) {
            if (req.changes != null) {
                for (Map.Entry<String, String> e : req.changes.entrySet()) {
                    String key = e.getKey();
                    String value = e.getValue() == null ? "" : e.getValue().strip();
                    ConfigKeys k = ConfigKeys.byKey(key);
                    if (k != null) {
                        if (SECRET_KEYS.contains(k) && SECRET_MASK.equals(value)) {
                            // 设置页把掩码原样提交回来了，不能当成新值写进配置
                            continue;
                        }
                        if (k.isBoolean()) {
                            if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                                throw new WebException(400, k.label + " 只能是 true/false");
                            }
                            cfg.set(k, value.toLowerCase(Locale.ROOT));
                        } else if (k.isNumeric()) {
                            double num;
                            try {
                                num = Double.parseDouble(value);
                            } catch (NumberFormatException ex) {
                                throw new WebException(400, k.label + " 必须是数字");
                            }
                            if (!k.inRange(num)) {
                                throw new WebException(400, k.label + " 超出范围 [" + k.min + ", " + k.max + "]");
                            }
                            cfg.set(k, value);
                        } else {
                            cfg.set(k, value);
                        }
                        if (k.needsReindex) {
                            needsReindex.add(k.key);
                        }
                    } else if (EXTRA_WRITABLE_KEYS.contains(key)) {
                        cfg.setString(key, value);
                        if ("vector.provider".equals(key)) {
                            needsReindex.add(key);
                        }
                    } else {
                        throw new WebException(400, "未知配置项: " + key);
                    }
                }
            }
            if (req.masterSalt != null && req.masterVerifier != null
                    && !req.masterSalt.isBlank() && !req.masterVerifier.isBlank()) {
                // 主密码校验值由浏览器派生后写入，服务端全程不见主密码
                cfg.setString(AppConfig.MASTER_PASSWORD_SALT, req.masterSalt.strip());
                cfg.setString(AppConfig.MASTER_PASSWORD_VERIFIER, req.masterVerifier.strip());
            }
            cfg.save();
        }
        events.publish("config", Map.of("needsReindex", needsReindex));
        return needsReindex;
    }

    // ==================== 同步 ====================

    public SyncStatus syncStatus() {
        AppConfig cfg = AppConfig.getInstance();
        boolean configured = DbSyncService.getInstance().isEnabled();
        boolean enabled = configured && cfg.getBoolean(ConfigKeys.WEB_SYNC_ENABLED);
        String message;
        if (!configured) {
            message = "未配置坚果云账号，同步由桌面端负责";
        } else if (!enabled) {
            message = "网页端同步已关闭（web.sync.enabled=false），避免与桌面端抢版本";
        } else {
            message = lastSyncMessage;
        }
        return new SyncStatus(enabled, configured, cfg.getString(ConfigKeys.CLOUD_PROVIDER),
                cfg.getString(ConfigKeys.NUTSTORE_SYNC_PATH), cfg.getInt(ConfigKeys.SYNC_AUTO_UPLOAD_INTERVAL),
                cfg.getBoolean(ConfigKeys.BEHAVIOR_SYNC_ON_START), cfg.getBoolean(ConfigKeys.BEHAVIOR_SYNC_ON_EXIT),
                message);
    }

    public SyncOutcome syncUpload() {
        return runSync(true);
    }

    public SyncOutcome syncPull() {
        return runSync(false);
    }

    private SyncOutcome runSync(boolean upload) {
        if (!syncStatus().enabled()) {
            throw new WebException(409, syncStatus().message());
        }
        long t0 = System.currentTimeMillis();
        events.publish("sync", Map.of("state", "running", "direction", upload ? "upload" : "pull"));
        boolean ok;
        try {
            ok = upload ? DbSyncService.getInstance().syncToCloud() : DbSyncService.getInstance().syncFromCloud();
        } catch (Exception e) {
            logger.error("[Web] 同步失败: {}", e.getMessage(), e);
            ok = false;
        }
        if (!upload) {
            service.rebuildIndexFromFiles();
        }
        long took = System.currentTimeMillis() - t0;
        lastSyncAt = System.currentTimeMillis();
        lastSyncMessage = (upload ? "上传" : "下载") + (ok ? "完成" : "失败") + "，耗时 " + took + "ms";
        events.publish("sync", Map.of("state", ok ? "done" : "failed", "direction", upload ? "upload" : "pull",
                "tookMs", took, "message", lastSyncMessage));
        events.publish("notes", Map.of("reason", "sync", "direction", upload ? "upload" : "pull"));
        return new SyncOutcome(ok, lastSyncMessage, took);
    }

    // ==================== 资源 ====================

    public AssetOutcome saveAsset(String key, String fileName, byte[] data) {
        NoteDto note = requireNote(key);
        String safe = safeAssetName(fileName);
        synchronized (writeLock) {
            Path saved = storage.saveAsset(note.id, safe, data);
            events.publish("notes", Map.of("reason", "asset", "key", key, "name", safe));
            return new AssetOutcome(safe, assetUrl(key, safe), saved.toFile().length());
        }
    }

    public byte[] readAsset(String key, String fileName) {
        requireNote(key);
        String safe = safeAssetName(fileName);
        Path folder = storage.findNoteFolderByKey(key);
        if (folder == null) {
            throw new WebException(404, "笔记目录不存在");
        }
        Path assets = folder.resolve("assets").toAbsolutePath().normalize();
        Path target = assets.resolve(safe).normalize();
        if (!target.startsWith(assets) || !Files.isRegularFile(target)) {
            throw new WebException(404, "资源不存在: " + safe);
        }
        try {
            return Files.readAllBytes(target);
        } catch (IOException e) {
            throw new WebException(500, "读取资源失败: " + e.getMessage());
        }
    }

    public static String assetUrl(String key, String name) {
        return "/api/notes/" + key + "/assets/" + name;
    }

    private static String safeAssetName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            throw new WebException(400, "缺少文件名");
        }
        String base = fileName.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        String safe = base.replaceAll("[^A-Za-z0-9._\\-]", "_");
        if (safe.isEmpty() || safe.equals(".") || safe.equals("..") || safe.length() > 120) {
            throw new WebException(400, "文件名不合法");
        }
        return safe;
    }

    // ==================== 系统 ====================

    public Map<String, Object> system() {
        Map<String, Object> out = new LinkedHashMap<>();
        KbDirectory.Snapshot snap = tree();
        out.put("app", "FastPig Web");
        out.put("baseDir", baseDir.toString());
        out.put("notesDir", storage.getNotesDir().toString());
        out.put("dbPath", repository.getDbPath());
        out.put("noteCount", snap.noteCount());
        out.put("topicCount", snap.topicCount());
        out.put("domainCount", snap.domains().size());
        out.put("blockCount", snap.blockCount());
        out.put("javaVersion", System.getProperty("java.version"));
        out.put("startedAt", startedAt);
        out.put("uptimeMs", System.currentTimeMillis() - startedAt);
        out.put("lastSyncAt", lastSyncAt);
        out.put("index", indexer.status());
        out.put("sync", syncStatus());
        out.put("masterPasswordSet", AppConfig.getInstance().isMasterPasswordSet());
        out.put("autosaveSeconds", AppConfig.getInstance().getInt(ConfigKeys.EDITOR_AUTOSAVE_INTERVAL));
        out.put("previewSectionOnKb", AppConfig.getInstance().getInt(ConfigKeys.PREVIEW_SECTION_ON_KB));
        out.put("previewSectionOffKb", AppConfig.getInstance().getInt(ConfigKeys.PREVIEW_SECTION_OFF_KB));
        return out;
    }

    public Map<String, Object> hello() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("index", indexer.status());
        out.put("sync", syncStatus());
        out.put("time", System.currentTimeMillis());
        return out;
    }

    // ==================== 内部 ====================

    private NoteDto requireNote(String key) {
        NoteDto note = repository.findByKey(key);
        if (note == null) {
            throw new WebException(404, "笔记不存在: " + key);
        }
        return note;
    }

    private int blockCountOf(String key) {
        return service.blockRepository().blockCounts().getOrDefault(key, 0);
    }

    private NoteMeta metaOf(NoteDto n, int blockCount) {
        String folder = n.folderPath == null || n.folderPath.isBlank() ? n.key
                : baseDir.relativize(Path.of(n.folderPath).toAbsolutePath()).toString().replace('\\', '/');
        return new NoteMeta(n.id, n.key, n.title, n.desc,
                NoteDto.orDefault(n.domain, NoteDto.DEFAULT_DOMAIN),
                NoteDto.orDefault(n.topic, NoteDto.DEFAULT_TOPIC),
                NoteDto.orDefault(n.noteType, NoteDto.DEFAULT_NOTE_TYPE),
                NoteDto.orDefault(n.layer, NoteDto.DEFAULT_LAYER),
                NoteDto.orDefault(n.visibility, NoteDto.DEFAULT_VISIBILITY),
                n.aliases == null ? List.of() : n.aliases,
                n.tags == null ? List.of() : n.tags,
                n.encrypted, n.encrypted, n.deleted,
                n.createdAt, n.updatedAt, n.version, blockCount, n.contentHash, folder);
    }

    private NoteDetail detailOf(NoteDto n, int blockCount) {
        NoteMeta meta = metaOf(n, blockCount);
        if (n.encrypted) {
            return new NoteDetail(meta, null, n.bodyMd, new CryptoPayload(n.cipherIv,
                    n.pwdSalt, n.pwdIv, n.pwdWrappedDek, n.masterSalt, n.masterIv, n.masterWrappedDek),
                    n.assets == null ? List.of() : n.assets);
        }
        return new NoteDetail(meta, n.bodyMd == null ? "" : n.bodyMd, null, null,
                n.assets == null ? List.of() : n.assets);
    }

    private void applyClassification(NoteDto note, SaveRequest req) {
        if (req.domain != null && !req.domain.isBlank()) {
            note.domain = req.domain.strip();
        }
        if (req.topic != null && !req.topic.isBlank()) {
            note.topic = req.topic.strip();
        }
        if (req.noteType != null) {
            note.noteType = NoteDto.normalizeNoteType(req.noteType);
        }
        if (req.layer != null) {
            note.layer = NoteDto.normalizeLayer(req.layer);
        }
        if (req.visibility != null) {
            note.visibility = NoteDto.normalizeVisibility(req.visibility);
        }
    }

    private void applyEnvelope(NoteDto note, SaveRequest req) {
        if (req.cipherIv == null || req.cipherIv.isBlank() || req.bodyMd == null || req.bodyMd.isBlank()) {
            throw new WebException(400, "私密笔记缺少密文或 IV");
        }
        if (req.pwdWrappedDek == null || req.pwdWrappedDek.isBlank()) {
            throw new WebException(400, "私密笔记缺少密码包裹的密钥");
        }
        note.encrypted = true;
        note.bodyMd = req.bodyMd;
        note.cipherIv = req.cipherIv;
        note.pwdSalt = req.pwdSalt;
        note.pwdIv = req.pwdIv;
        note.pwdWrappedDek = req.pwdWrappedDek;
        note.masterSalt = req.masterSalt;
        note.masterIv = req.masterIv;
        note.masterWrappedDek = req.masterWrappedDek;
        note.assets = req.assets;
        note.runtimeDek = null;
        note.locked = false;
    }

    private static String requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw new WebException(400, "首行必须包含快捷命令");
        }
        String trimmed = key.strip();
        if (trimmed.length() > 64 || trimmed.contains(" ") || trimmed.contains("\n")) {
            throw new WebException(400, "快捷命令不能含空格或换行，且不超过 64 字符");
        }
        return trimmed;
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }

    /**
     * 档位默认过滤 + 请求参数 → 实际过滤条件。
     *
     * visibility 参数只能在档位白名单以内再收窄：缺省不填或填了档位不允许的值，都不许把
     * 「本档位看不见」的内容放进来。之前这里直接用人家的参数，tier=ai 因此等于没过滤。
     */
    static SearchFilter filterFor(SearchProfile profile, Map<String, String> params) {
        SearchFilter base = SearchFilter.forProfile(profile);
        Set<String> allowed = base.visibilities();
        Set<String> requested = setParam(params.get("visibility"));
        // 空 include 集在 SearchFilter 里是「不限」，不是「什么都不给」，所以只在有白名单时才校验
        if (!allowed.isEmpty() && !allowed.containsAll(requested)) {
            throw new WebException(400, "tier=" + profile.name().toLowerCase(Locale.ROOT)
                    + " 档位只允许 visibility=" + String.join("/", allowed)
                    + "，收到 " + String.join("/", requested));
        }
        return new SearchFilter(
                setParam(params.get("domain")), setParam(params.get("topic")), setParam(params.get("type")),
                base.statuses(), requested.isEmpty() ? allowed : requested, setParam(params.get("layer")),
                base.excludeStatuses(), base.excludeLayers(), base.excludeSensitivities());
    }

    private static Set<String> setParam(String value) {
        if (value == null || value.isBlank()) {
            return Set.of();
        }
        return new LinkedHashSet<>(Arrays.asList(value.split(",")));
    }

    /** 机密项在 /api/config 里的替身；长度固定，避免从掩码反推真值长度。 */
    private static final String SECRET_MASK = "••••••••";

    private static String maskOf(String value) {
        return value == null || value.isEmpty() ? "" : SECRET_MASK;
    }

    private static String currentValue(AppConfig cfg, ConfigKeys k) {
        if (k.isBoolean()) {
            return String.valueOf(cfg.getBoolean(k));
        }
        if (k.def instanceof Integer) {
            return String.valueOf(cfg.getInt(k));
        }
        if (k.def instanceof Long) {
            return String.valueOf(cfg.getLong(k));
        }
        if (k.def instanceof Double) {
            return String.valueOf(cfg.getDouble(k));
        }
        return cfg.getString(k);
    }

    private static String typeOf(ConfigKeys k) {
        if (k.isBoolean()) {
            return "boolean";
        }
        if (k.def instanceof Double) {
            return "double";
        }
        if (k.isNumeric()) {
            return "int";
        }
        return "string";
    }

    @Override
    public void close() {
        indexer.close();
        service.close();
        searchLog.close();
        logger.info("[Web] 核心资源已释放");
    }
}