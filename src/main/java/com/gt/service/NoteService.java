package com.gt.service;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.NoteRepository;
import com.gt.config.ConfigKeys;
import com.gt.crypto.NoteEncryptionService;
import com.gt.kb.chunk.ChunkProfile;
import com.gt.kb.chunk.DefaultChunker;
import com.gt.kb.govern.SensitiveRules;
import com.gt.kb.govern.SensitiveScanner;
import com.gt.kb.id.BlockAttributes;
import com.gt.kb.id.BlockIdAssigner;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.id.BlockSensitivity;
import com.gt.kb.id.BlockStatus;
import com.gt.kb.id.BlockUpdatedAt;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.repo.BlockCatalog;
import com.gt.kb.repo.BlockRepository;
import com.gt.kb.repo.SingleFileBlockRepository;
import com.gt.kb.text.BlockSpanEditor;
import com.gt.storage.NoteFileStorage;
import com.gt.vector.VectorSearchManager;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 笔记业务服务
 * 统一协调文件存储和 SQLite 索引
 * 
 * 数据流：
 * - 保存：同时写入文件和更新索引
 * - 加载：从索引查元数据，从文件读正文
 * - 搜索：查询索引返回结果
 */
public class NoteService implements AutoCloseable {

    private static final Logger logger = LogManager.getLogger(NoteService.class);
    private static NoteService instance;

    private final NoteRepository repository;
    private final NoteFileStorage fileStorage;
    private final SingleFileBlockRepository blockRepository;

    public NoteService(NoteRepository repository, NoteFileStorage fileStorage) {
        this.repository = repository;
        this.fileStorage = fileStorage;
        this.blockRepository = new SingleFileBlockRepository(fileStorage, new BlockCatalog(repository.getDbPath()));
    }

    public static synchronized NoteService getInstance(NoteRepository repository) {
        if (instance == null) {
            instance = new NoteService(repository, NoteFileStorage.getInstance());
        }
        return instance;
    }

    /** 块仓库，供 AI 档位检索回源取完整块正文；健康报告也经由它读目录全量行。 */
    public SingleFileBlockRepository blockRepository() {
        return blockRepository;
    }

    /**
     * 释放块目录持有的数据库连接。退出前必须调用：
     * Windows 上未释放的连接会一直锁住 fastpig.db，备份/替换库文件都会失败。
     */
    public void close() {
        blockRepository.close();
    }

    /**
     * 保存笔记
     * 同时写入文件和更新索引
     *
     * @return 本次补块 ID 的结果，调用方（编辑器）据此把新增的 ID 行插回编辑区
     */
    public BlockIdAssigner.Result save(NoteDto note) {
        if (note == null || note.id == null) {
            throw new IllegalArgumentException("笔记或笔记ID不能为空");
        }

        // 旧正文必须在任何补全之前取：补 ID / 敏感标记 / upd 都会改这份文件，
        // 历史要留的是用户上次看到的版本，不是被治理标记处理过的中间态
        String previousBody = previousBodyOf(note);

        // 自动递增版本号
        autoIncrementVersion(note);

        // 补 ID 必须在算哈希之前：哈希要对应真正落盘的正文
        BlockIdAssigner.Result ids = assignBlockIds(note);

        // 敏感标记跟着补 ID 走：ID 行是标记的唯一载体，先有行才写得上去
        markSensitive(note);

        // 更新日期放在敏感标记之后：两者都只改 ID 行，互不覆盖
        maintainBlockUpdatedAt(note);

        // 内容真的变了才留旧版本；只改治理属性（状态/敏感/upd）不算一次内容变化
        recordBlockHistory(note, previousBody);

        // 内容哈希按明文计算：密文每次保存都换新 IV，用密文算哈希会让同步永远认为有变更
        note.contentHash = computeHash(note.bodyMd);

        // 私密笔记：落盘前把正文换成密文，写完再还原成明文供编辑器继续使用
        String plaintextBody = null;
        if (note.encrypted) {
            try {
                plaintextBody = NoteEncryptionService.sealForSave(note);
            } catch (Exception e) {
                throw new RuntimeException("加密笔记失败: " + e.getMessage(), e);
            }
        }

        try {
            // 保存到文件
            fileStorage.saveToFile(note);

            // 更新文件夹路径
            Path folderPath = fileStorage.getNoteFolderPath(note);
            note.folderPath = folderPath.toString();

            // 更新索引（不存储正文，只存储元数据）
            repository.saveIndex(note);
        } finally {
            // 无论成败都要把明文放回内存，否则编辑器里会突然变成一串 Base64
            if (plaintextBody != null) {
                note.bodyMd = plaintextBody;
            }
        }

        if (note.encrypted) {
            // 向量索引里的标题和摘要是明文，私密笔记必须整体移出
            VectorSearchManager.getInstance().removeNoteIndex(note.key);
            // 清掉历史迁移可能残留在库里的明文正文
            repository.clearBodyMd(note.id);
        } else {
            // 更新向量索引（异步），块级差量：只重算内容变化的块
            VectorSearchManager.getInstance().indexNote(note);
        }

        // 块目录是派生索引，读的是刚落盘的文件：私密笔记切不出块，等同清空它的目录行。
        // 文件和主索引都已写成功，这里失败只该告警，不能把保存报成失败。
        try {
            blockRepository.refreshNote(note.key);
        } catch (RuntimeException e) {
            logger.warn("[NoteService] 块目录刷新失败: {} - {}", note.key, e.getMessage());
        }

        logger.info("[NoteService] 已保存笔记: " + note.key + " (id=" + note.id + ", version=" + note.version
                + (note.encrypted ? ", encrypted" : "") + ")");
        return ids;
    }

    /**
     * 落盘一篇正文已在客户端加密的私密笔记（网页端端到端加密）。
     *
     * 与 {@link #save} 的区别只有两处：不补块 ID（密文切不出块），不再二次封装正文。
     * 版本号、内容哈希、文件与索引写入、移出向量索引、清库内明文残留、刷新块目录，
     * 全部与 save 走同一套口径。服务端拿不到 DEK，因此明文哈希由客户端算好传入，
     * 否则同步会拿密文哈希与明文哈希比较，永远判定有变更。
     *
     * @param plaintextContentHash 明文正文的 MD5，与 {@code computeHash} 同口径
     */
    public BlockIdAssigner.Result saveSealed(NoteDto note, String plaintextContentHash) {
        if (note == null || note.id == null) {
            throw new IllegalArgumentException("笔记或笔记ID不能为空");
        }
        if (!note.encrypted) {
            throw new IllegalArgumentException("saveSealed 只用于私密笔记");
        }
        if (note.bodyMd == null || note.bodyMd.isEmpty()) {
            throw new IllegalArgumentException("密文正文为空，拒绝覆盖");
        }

        autoIncrementVersion(note);
        note.contentHash = plaintextContentHash == null ? "" : plaintextContentHash;

        fileStorage.saveToFile(note);
        note.folderPath = fileStorage.getNoteFolderPath(note).toString();
        repository.saveIndex(note);

        VectorSearchManager.getInstance().removeNoteIndex(note.key);
        repository.clearBodyMd(note.id);

        try {
            blockRepository.refreshNote(note.key);
        } catch (RuntimeException e) {
            logger.warn("[NoteService] 块目录刷新失败: {} - {}", note.key, e.getMessage());
        }

        logger.info("[NoteService] 已保存私密笔记(客户端加密): " + note.key + " (version=" + note.version + ")");
        return new BlockIdAssigner.Result(note.bodyMd, 0, 0, List.of());
    }

    /**
     * 落盘前给无 ID 的知识块补 ID，并换掉重复/被别的笔记占用的 ID。
     *
     * 私密笔记跳过：正文马上要换成密文，ID 行写进去也切不出块。
     * 补 ID 只是派生信息，失败或自检不通过都按原文保存，绝不能因此丢掉用户正文。
     */
    private BlockIdAssigner.Result assignBlockIds(NoteDto note) {
        String body = note.bodyMd;
        BlockIdAssigner.Result unchanged = new BlockIdAssigner.Result(body, 0, 0, List.of());
        if (note.encrypted || !AppConfig.getInstance().getBoolean(ConfigKeys.KB_ID_AUTO_ASSIGN)) {
            return unchanged;
        }
        try {
            BlockIdAssigner.Result result = BlockIdAssigner.assign(note.key, note.desc, body,
                    ChunkProfile.forNote(note.noteType, note.layer),
                    id -> blockRepository.isIdTakenByOtherNote(id, note.key));
            if (result.changed() && !BlockIdAssigner.preservesText(body, result.body())) {
                logger.error("[NoteService] 补块 ID 会改动正文，已放弃: {}", note.key);
                return unchanged;
            }
            note.bodyMd = result.body();
            return result;
        } catch (RuntimeException e) {
            logger.warn("[NoteService] 补块 ID 失败，按原文保存: {} - {}", note.key, e.getMessage());
            return unchanged;
        }
    }

    /**
     * 落盘前把扫描出的敏感级别补到块 ID 行上：high 退出 AI 档位，medium 在 AI 出口打码。
     *
     * 只升级不降级——人工标的 high 不会被一次「这回没扫到」的自动扫描撤掉，
     * 规则文件改了也不该顺手把旧标记抹平。与补 ID 同一性质：派生治理信息，
     * 失败或自检不通过都按原文保存，绝不能因此丢掉用户正文。
     */
    private void markSensitive(NoteDto note) {
        if (note.encrypted || !AppConfig.getInstance().getBoolean(ConfigKeys.KB_SENSITIVE_SCAN_ON_SAVE)) {
            return;
        }
        String body = note.bodyMd;
        try {
            String next = body;
            int marked = 0;
            for (SensitiveScanner.Finding f : SensitiveScanner.scan(note.key, note.desc, body,
                    ChunkProfile.forNote(note.noteType, note.layer), SensitiveRules.ambient())) {
                if (!f.changed()) {
                    continue;
                }
                String patched = BlockSensitivity.applyLevel(next, f.blockId(), f.effective());
                if (!patched.equals(next)) {
                    next = patched;
                    marked++;
                }
            }
            if (next.equals(body)) {
                return;
            }
            if (!BlockIdAssigner.preservesText(body, next)) {
                logger.error("[NoteService] 补敏感标记会改动正文，已放弃: {}", note.key);
                return;
            }
            note.bodyMd = next;
            logger.info("[NoteService] 已补敏感标记: {} {} 块", note.key, marked);
        } catch (RuntimeException e) {
            logger.warn("[NoteService] 敏感扫描失败，按原文保存: {} - {}", note.key, e.getMessage());
        }
    }

    /**
     * 落盘前给内容变化的块写 {@code upd=当天}。
     *
     * 「变化」的判据是块目录里的旧 contentHash：块哈希只覆盖面包屑/标题/正文，
     * ID 行上的属性不参与，所以写 upd 本身不会把块判成又变了一次。
     * 新块不写（没有「变更」可言，目录会记下首次见到它的时间），
     * 目录还没建过时整篇跳过。与补 ID、补敏感标记同一性质：失败按原文保存。
     */
    private void maintainBlockUpdatedAt(NoteDto note) {
        if (note.encrypted || !AppConfig.getInstance().getBoolean(ConfigKeys.KB_BLOCK_AUTO_UPD)) {
            return;
        }
        String body = note.bodyMd;
        try {
            Map<String, String> before = blockRepository.contentHashes(note.key);
            if (before.isEmpty()) {
                return;
            }
            Set<String> changed = new HashSet<>();
            for (KnowledgeBlock block : new DefaultChunker().chunk(note.key, note.desc, body,
                    ChunkProfile.forNote(note.noteType, note.layer))) {
                if (!BlockIdCodec.isValidId(block.id())) {
                    continue;
                }
                String old = before.get(block.id());
                if (old != null && !old.equals(block.contentHash())) {
                    changed.add(block.id());
                }
            }
            if (changed.isEmpty()) {
                return;
            }
            String next = BlockUpdatedAt.apply(body, changed, System.currentTimeMillis());
            if (next.equals(body)) {
                return;
            }
            if (!BlockIdAssigner.preservesText(body, next)) {
                logger.error("[NoteService] 补块更新日期会改动正文，已放弃: {}", note.key);
                return;
            }
            note.bodyMd = next;
            logger.info("[NoteService] 已更新块更新日期: {} {} 块", note.key, changed.size());
        } catch (RuntimeException e) {
            logger.warn("[NoteService] 维护块更新日期失败，按原文保存: {} - {}", note.key, e.getMessage());
        }
    }

    /** 上次落盘的正文；新笔记或读不到时为 null。只用于块历史，读失败不该影响保存。 */
    private String previousBodyOf(NoteDto note) {
        if (note.encrypted) {
            return null;
        }
        try {
            NoteDto old = loadByKey(note.key);
            return old == null || old.encrypted || old.bodyMd == null ? null : old.bodyMd;
        } catch (RuntimeException e) {
            logger.warn("[NoteService] 读旧正文失败，本次不留块历史: {} - {}", note.key, e.getMessage());
            return null;
        }
    }

    /**
     * 给内容变了的块留一份旧正文快照，供属性面板回滚。
     *
     * 「变了」按块哈希判定，与新块（上次还没有这个 ID）无关：新增块没有旧版本可回，
     * 只改 ID 行属性也不产生历史。整篇日志只改一行时切不出知识块，自然不记录。
     * 与补 ID/敏感标记同一性质：失败只告警，绝不能因此丢掉用户正文。
     */
    private void recordBlockHistory(NoteDto note, String previousBody) {
        int max = AppConfig.getInstance().getInt(ConfigKeys.KB_BLOCK_HISTORY_MAX);
        if (max <= 0 || note.encrypted || previousBody == null || previousBody.isEmpty()) {
            return;
        }
        try {
            ChunkProfile profile = ChunkProfile.forNote(note.noteType, note.layer);
            List<KnowledgeBlock> before = new DefaultChunker().chunk(note.key, note.desc, previousBody, profile);
            Map<String, String> after = new HashMap<>();
            for (KnowledgeBlock block : new DefaultChunker().chunk(note.key, note.desc, note.bodyMd, profile)) {
                after.put(block.id(), block.contentHash());
            }
            List<KnowledgeBlock> changed = new ArrayList<>();
            for (KnowledgeBlock block : before) {
                String hash = after.get(block.id());
                if (hash != null && !hash.equals(block.contentHash()) && BlockIdCodec.isValidId(block.id())) {
                    changed.add(block);
                }
            }
            if (changed.isEmpty()) {
                return;
            }
            blockRepository.recordHistory(note.key, Math.max(0, note.version - 1), changed,
                    System.currentTimeMillis(), max);
            logger.info("[NoteService] 已留块历史: {} {} 块", note.key, changed.size());
        } catch (RuntimeException e) {
            logger.warn("[NoteService] 记录块历史失败，继续保存: {} - {}", note.key, e.getMessage());
        }
    }

    /**
     * 改一个块的治理属性：type / scope / by / src，写在 ID 行上，不碰正文。
     *
     * 与 AI 直接改写、状态标记走同一条保存路径，目录与差量索引照常刷新。
     * 属性没变时不保存，另一端不会因为一次点击多出一个版本号。
     *
     * @return 保存后的笔记版本；没变化时是当前版本
     */
    public int updateBlockAttributes(String blockId, String type, String scope,
                                     String supersededBy, List<String> sources) {
        KnowledgeBlock block = blockRepository.getBlock(blockId)
                .orElseThrow(() -> new IllegalArgumentException("知识块不存在: " + blockId));
        NoteDto note = loadByKey(block.noteKey());
        if (note == null) {
            throw new IllegalArgumentException("笔记不存在: " + block.noteKey());
        }
        if (note.encrypted) {
            throw new IllegalStateException("私密笔记的正文在服务端只是密文，改不了块属性");
        }
        String body = note.bodyMd == null ? "" : note.bodyMd;
        String next = BlockAttributes.apply(body, block.id(), type, scope, supersededBy, sources);
        if (next.equals(body)) {
            return note.version;
        }
        note.bodyMd = next;
        note.updatedAt = System.currentTimeMillis();
        save(note);
        return note.version;
    }

    /**
     * 改一个块的治理状态：draft / verified / deprecated / archived，写在 ID 行上。
     *
     * 与 {@link #updateBlockAttributes} 同一条保存路径：没变化就不保存，索引与目录照常刷新。
     *
     * @return 保存后的笔记版本；没变化时是当前版本
     */
    public int updateBlockStatus(String blockId, String status) {
        KnowledgeBlock block = blockRepository.getBlock(blockId)
                .orElseThrow(() -> new IllegalArgumentException("知识块不存在: " + blockId));
        NoteDto note = loadByKey(block.noteKey());
        if (note == null) {
            throw new IllegalArgumentException("笔记不存在: " + block.noteKey());
        }
        if (note.encrypted) {
            throw new IllegalStateException("私密笔记的正文在服务端只是密文，改不了块状态");
        }
        String body = note.bodyMd == null ? "" : note.bodyMd;
        String next = BlockStatus.apply(body, block.id(), status);
        if (next.equals(body)) {
            return note.version;
        }
        note.bodyMd = next;
        note.updatedAt = System.currentTimeMillis();
        save(note);
        return note.version;
    }

    /** 回滚一个块到某一版历史正文之后的结果。 */
    public record RollbackOutcome(String noteKey, String blockId, int version, String title, boolean changed) {
    }

    /**
     * 把块回滚到指定历史版本：只恢复标题与正文，ID 行与当前治理状态保持不动。
     *
     * 回滚本身也是一次普通保存：会生成新版本号，并为主板当前内容再留一份历史，
     * 所以「回滚错了」可以再回滚回去。
     */
    public RollbackOutcome rollbackBlock(String blockId, long historyId) {
        BlockCatalog.HistoryRow row = blockRepository.historyEntry(historyId)
                .orElseThrow(() -> new IllegalArgumentException("历史版本不存在: " + historyId));
        String knowledge = BlockSensitivity.knowledgeId(blockId);
        if (!row.blockId().equals(knowledge)) {
            throw new IllegalArgumentException("历史版本 " + historyId + " 不属于块 " + knowledge);
        }
        KnowledgeBlock block = blockRepository.getBlock(knowledge)
                .orElseThrow(() -> new IllegalArgumentException("块已不存在，无法回滚: " + knowledge));
        NoteDto note = loadByKey(block.noteKey());
        if (note == null) {
            throw new IllegalArgumentException("笔记不存在: " + block.noteKey());
        }
        if (note.encrypted) {
            throw new IllegalStateException("私密笔记的正文在服务端只是密文，不能回滚");
        }
        String text = note.bodyMd == null ? "" : note.bodyMd;
        String next;
        try {
            next = BlockSpanEditor.replace(text, block, row.title(), row.body());
        } catch (IllegalStateException e) {
            throw new IllegalStateException("回滚不了：" + e.getMessage(), e);
        }
        if (next.equals(text)) {
            return new RollbackOutcome(note.key, knowledge, note.version, row.title(), false);
        }
        note.bodyMd = next;
        note.updatedAt = System.currentTimeMillis();
        save(note);
        return new RollbackOutcome(note.key, knowledge, note.version, row.title(), true);
    }

    /**
     * 主密码变更后，把所有私密笔记的 DEK 用新主密码重新包裹。
     *
     * 分两阶段：先把每篇都用旧主密码解开并全部校验通过，再统一落盘。
     * 不这么做的话，中途某篇解不开就会留下"一半用新主密码、一半用旧主密码"的
     * 混合状态，而旧主密码此时已经被覆盖，那半篇笔记的恢复通道就永久失效了。
     *
     * @return 重新包裹的笔记数量
     * @throws IllegalStateException 有笔记无法用旧主密码解开时抛出，此时不改动任何文件
     */
    public int rewrapAllWithNewMaster(char[] oldMaster, char[] newMaster) {
        List<NoteDto> encryptedNotes = repository.findAll().stream()
                .filter(n -> n.encrypted)
                .collect(Collectors.toList());

        if (encryptedNotes.isEmpty()) {
            return 0;
        }

        // 阶段一：全部解开，任何一篇失败就整体放弃
        List<NoteDto> unlocked = new java.util.ArrayList<>();
        List<String> failed = new java.util.ArrayList<>();
        try {
            for (NoteDto stub : encryptedNotes) {
                NoteDto note = load(stub.id);
                if (note == null || !note.encrypted) {
                    continue;
                }
                try {
                    NoteEncryptionService.unlock(note, oldMaster, true);
                    unlocked.add(note);
                } catch (Exception e) {
                    logger.error("[NoteService] 主密码解不开笔记: {} - {}", note.key, e.getMessage());
                    failed.add(note.key);
                }
            }

            if (!failed.isEmpty()) {
                throw new IllegalStateException(
                        "以下笔记无法用当前主密码解开，主密码未做任何修改：" + String.join("、", failed));
            }

            // 阶段二：重新包裹并落盘。中途失败就把已写的几篇退回旧主密码，
            // 避免它们的恢复通道指向一个即将被丢弃的密码
            List<NoteDto> done = new java.util.ArrayList<>();
            try {
                for (NoteDto note : unlocked) {
                    NoteEncryptionService.rewrapWithMaster(note, newMaster);
                    save(note);
                    done.add(note);
                }
            } catch (Exception e) {
                logger.error("[NoteService] 重新包裹中途失败，开始回滚已写入的 {} 篇", done.size(), e);
                for (NoteDto note : done) {
                    try {
                        NoteEncryptionService.rewrapWithMaster(note, oldMaster);
                        save(note);
                    } catch (Exception rollbackError) {
                        logger.error("[NoteService] 回滚失败: {} - 这篇只能用笔记密码打开",
                                note.key, rollbackError);
                    }
                }
                throw new IllegalStateException(
                        "重新包裹失败，已尝试回滚到原主密码，主密码未做修改：" + e.getMessage());
            }

            logger.info("[NoteService] 已用新主密码重新包裹 {} 篇私密笔记", done.size());
            return done.size();
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("重新包裹私密笔记失败: " + e.getMessage(), e);
        } finally {
            // 明文正文和 DEK 不留在内存里
            for (NoteDto note : unlocked) {
                NoteEncryptionService.lock(note);
                note.bodyMd = null;
            }
        }
    }

    /**
     * 加载笔记
     * 从索引查元数据，从文件读正文
     */
    public NoteDto load(String id) {
        // 先从索引获取元数据
        NoteDto indexData = repository.findById(id);
        if (indexData == null) {
            // 尝试直接从文件加载
            return fileStorage.loadById(id);
        }

        // 从文件读取正文：索引知道 key 就直接定位目录，v2 分片也走同一条路
        NoteDto fileData = indexData.key == null || indexData.key.isEmpty()
                ? null : fileStorage.loadByKey(indexData.key);
        // 目录名是 key 简化后的结果，可能撞名；id 对不上就回退全扫，宁慢不读错
        if (fileData == null || (indexData.id != null && !indexData.id.equals(fileData.id))) {
            fileData = fileStorage.loadById(id);
        }
        if (fileData != null) {
            // 合并：使用索引的元数据 + 文件的正文
            indexData.bodyMd = fileData.bodyMd;
            indexData.frontMatter = fileData.frontMatter;
            copyCryptoFields(fileData, indexData);
            // 分片笔记的分片策略只存在于 _meta.yaml，库里没有这一列
            indexData.shardPolicy = fileData.shardPolicy;
        }

        return indexData;
    }

    /**
     * 加密参数只存在于文件的 front matter，数据库索引里没有。
     * 合并时必须一并带过来，否则解锁时拿不到盐和包裹密钥。
     */
    private void copyCryptoFields(NoteDto from, NoteDto to) {
        to.encrypted = from.encrypted;
        to.cipherIv = from.cipherIv;
        to.pwdSalt = from.pwdSalt;
        to.pwdIv = from.pwdIv;
        to.pwdWrappedDek = from.pwdWrappedDek;
        to.masterSalt = from.masterSalt;
        to.masterIv = from.masterIv;
        to.masterWrappedDek = from.masterWrappedDek;
        to.assets = from.assets;
        to.locked = from.encrypted;
    }

    /**
     * 通过 key 加载笔记
     */
    public NoteDto loadByKey(String key) {
        NoteDto indexData = repository.findByKey(key);
        if (indexData == null) {
            return null;
        }

        // 从文件读取正文：key 直接定位目录，v1 单文件与 v2 分片都由 loadFromFile 分流
        NoteDto fileData = fileStorage.loadByKey(key);
        if (fileData == null || (indexData.id != null && !indexData.id.equals(fileData.id))) {
            fileData = fileStorage.loadById(indexData.id);
        }
        if (fileData != null) {
            indexData.bodyMd = fileData.bodyMd;
            indexData.frontMatter = fileData.frontMatter;
            copyCryptoFields(fileData, indexData);
            // 分片笔记的分片策略只存在于 _meta.yaml，库里没有这一列
            indexData.shardPolicy = fileData.shardPolicy;
        }

        return indexData;
    }

    /**
     * 搜索笔记（按 key 或文本）
     * 返回的结果不包含正文，需要单独加载
     */
    public List<NoteDto> search(String query, int limit) {
        return repository.searchByKeyOrText(query, limit);
    }

    /**
     * 按 key 前缀搜索
     */
    public List<NoteDto> searchByKeyPrefix(String prefix, int limit) {
        return repository.searchByKeyPrefix(prefix, limit);
    }

    /**
     * 按描述搜索
     */
    public List<NoteDto> searchByDesc(String query, int limit) {
        return repository.searchByDescContains(query, limit);
    }

    /**
     * 软删除笔记
     */
    public void delete(String id) {
        // 更新索引中的删除标记
        repository.softDelete(id);

        // 更新文件中的删除标记
        NoteDto note = fileStorage.loadById(id);
        if (note != null) {
            note.deleted = true;
            note.updatedAt = System.currentTimeMillis();
            fileStorage.saveToFile(note);
            
            // 移除向量索引
            VectorSearchManager.getInstance().removeNoteIndex(note.key);

            // 清掉块目录残留，否则检索回源还能取到已删除笔记的正文
            if (note.key != null && !note.key.isEmpty()) {
                blockRepository.refreshNote(note.key);
            }
        }

        logger.info("[NoteService] 已删除笔记: " + id);
    }

    /**
     * 恢复笔记
     */
    public void restore(String key) {
        // 更新索引中的删除标记
        repository.restoreByKey(key);

        // 更新文件中的删除标记
        NoteDto indexData = repository.findByKey(key);
        if (indexData != null) {
            NoteDto note = fileStorage.loadById(indexData.id);
            if (note != null) {
                note.deleted = false;
                note.updatedAt = System.currentTimeMillis();
                fileStorage.saveToFile(note);
                blockRepository.refreshNote(key);
            }
        }

        logger.info("[NoteService] 已恢复笔记: " + key);
    }

    /**
     * 从文件重建索引
     * 扫描 notes 目录，更新 SQLite 索引
     */
    public int rebuildIndexFromFiles() {
        logger.info("[NoteService] 开始从文件重建索引...");
        
        List<NoteDto> notes = fileStorage.scanAllNotes();
        int count = 0;

        for (NoteDto note : notes) {
            try {
                note.contentHash = computeHash(note.bodyMd);
                note.folderPath = fileStorage.getNoteFolderPath(note).toString();
                repository.saveIndex(note);
                // 块目录也是派生数据：云同步下载后不刷新，树形目录与块跳转就会停在旧行号上
                if (note.key != null && !note.key.isEmpty()) {
                    blockRepository.refreshNote(note.key);
                }
                count++;
            } catch (Exception e) {
                logger.error("[NoteService] 索引笔记失败: " + note.id + " - " + e.getMessage());
            }
        }

        logger.info("[NoteService] 索引重建完成，共 " + count + " 个笔记");
        return count;
    }

    /**
     * 自动递增版本号
     * 如果是新笔记，从 version=1 开始
     * 如果是已存在的笔记，在旧版本号基础上 +1
     */
    private void autoIncrementVersion(NoteDto note) {
        try {
            // 尝试读取旧笔记
            NoteDto oldNote = repository.findById(note.id);
            
            if (oldNote == null || oldNote.version <= 0) {
                // 新笔记或旧笔记无版本号，从 1 开始
                if (note.version <= 0) {
                    note.version = 1;
                }
                // 如果用户手动设置了版本号（>0），保留用户设置
            } else {
                // 已存在的笔记，自动递增
                note.version = oldNote.version + 1;
            }
            
            logger.debug("[NoteService] 版本号: " + note.key + " → v" + note.version);
            
        } catch (Exception e) {
            // 出错时保持原版本号或设为 1
            if (note.version <= 0) {
                note.version = 1;
            }
            logger.warn("[NoteService] 版本号递增失败，使用 v" + note.version + ": " + e.getMessage());
        }
    }

    /**
     * 计算内容哈希
     */
    private String computeHash(String content) {
        if (content == null || content.isEmpty()) {
            return "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] hash = md.digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 获取仓库实例
     */
    public NoteRepository getRepository() {
        return repository;
    }

    /**
     * 获取文件存储实例
     */
    public NoteFileStorage getFileStorage() {
        return fileStorage;
    }

    /**
     * 清理孤立笔记
     * 删除文件系统中存在但数据库中不存在的笔记文件夹
     * 
     * 注意：只清理本地文件，不删除云端文件！
     * 云端删除只在用户显式删除笔记时触发（通过 syncDeletedNotesToCloud）
     * 这样可以避免因同步失败导致误删云端数据
     */
    public int cleanupOrphanedNotes() {
        logger.info("[NoteService] 开始清理孤立笔记...");
        
        Path notesDir = fileStorage.getNotesDir();
        if (!Files.exists(notesDir)) {
            logger.info("[NoteService] notes 目录不存在，跳过清理");
            return 0;
        }
        
        int deletedCount = 0;
        
        try {
            // 获取数据库中所有笔记的 key，含回收站里软删除的那些。必须用
            // findAllKeysIncludingDeleted：正文只存在文件里，用未删除集合判定会把回收站
            // 笔记的本地文件当孤立文件删掉，之后恢复只能得到一篇空正文笔记。
            // 已退役的 all 聚合也在这份集合里——它虽然不再同步，本地副本仍要保留。
            Set<String> dbKeys = new HashSet<>(repository.findAllKeysIncludingDeleted());
            
            logger.info("[NoteService] 数据库中有 {} 个笔记", dbKeys.size());
            
            // 扫描 notes 目录下的所有文件夹
            try (var stream = Files.list(notesDir)) {
                List<Path> folders = stream.filter(Files::isDirectory).toList();
                
                for (Path folder : folders) {
                    String folderName = folder.getFileName().toString();
                    
                    // 跳过隐藏文件夹（以 . 开头）
                    if (folderName.startsWith(".")) {
                        continue;
                    }
                    
                    // 跳过知识库内部目录（以 _ 开头，如 _kb 内容配置）：
                    // 它们不在数据库里，按孤立笔记处理会被直接删掉
                    if (folderName.startsWith("_")) {
                        continue;
                    }
                    
                    // 检查数据库中是否存在
                    if (!dbKeys.contains(folderName)) {
                        logger.info("[NoteService] 发现孤立笔记: {}", folderName);
                        
                        try {
                            // 只删除本地文件，不删除云端
                            // 云端删除只在用户显式删除笔记时触发
                            deleteFolder(folder);
                            deletedCount++;
                            logger.info("[NoteService] 已删除本地孤立笔记: {}", folderName);
                        } catch (Exception e) {
                            logger.error("[NoteService] 删除孤立笔记失败: {} - {}", folderName, e.getMessage());
                        }
                    }
                }
            }
            
        } catch (Exception e) {
            logger.error("[NoteService] 清理孤立笔记失败: {}", e.getMessage(), e);
        }
        
        logger.info("[NoteService] 清理完成，删除了 {} 个本地孤立笔记", deletedCount);
        return deletedCount;
    }
    
    /**
     * 递归删除文件夹
     */
    private void deleteFolder(Path folder) throws Exception {
        Files.walk(folder)
            .sorted(Comparator.reverseOrder())
            .map(Path::toFile)
            .forEach(File::delete);
    }

}

