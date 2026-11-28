package com.gt.sync;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.cloud.CloudFileInfo;
import com.gt.cloud.CloudStorageFactory;
import com.gt.cloud.CloudStorageProvider;
import com.gt.config.ConfigKeys;
import com.gt.kb.KbDirectory;
import com.gt.kb.Taxonomy;
import com.gt.kb.shard.BlockMerge;
import com.gt.kb.shard.NoteMeta;
import com.gt.kb.shard.ShardManifest;
import com.gt.kb.shard.ShardedNoteStore;
import com.gt.kb.shard.StorageFormat;
import com.gt.service.NoteService;
import com.gt.storage.NoteFileStorage;
import com.gt.vector.VectorSearchManager;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 笔记文件同步服务
 * 实现文件级增量同步
 * 
 * 同步策略：
 * - 上传：扫描本地 notes/ 目录，对比 lastSyncTime，上传变更的文件
 * - 下载：获取云端文件列表，对比本地，下载新增/更新的文件
 * - 冲突：比较 version 字段，高版本胜出，相同则比较 updatedAt
 */
public class NoteFileSync {

    private static final Logger logger = LogManager.getLogger(NoteFileSync.class);
    private static NoteFileSync instance;

    // WebDAV 的修改时间只精确到秒，双向比较都留这个容差，否则同一份配置会来回传
    private static final long MTIME_TOLERANCE_MS = 2000L;

    private final NoteFileStorage fileStorage;
    private final CloudStorageProvider cloudProvider;
    private NoteService noteService;

    /** 云端笔记格式高于本机支持时置位，本轮同步据此中止并提示升级。 */
    private volatile String abortMessage;
    /** 本轮有多少篇云端分片笔记因为本机还是 v1 而跳过下载，用于汇总提示迁移。 */
    private final AtomicInteger migrationHints = new AtomicInteger();

    public NoteFileSync(NoteFileStorage fileStorage) {
        this(fileStorage, CloudStorageFactory.getProvider());
    }

    NoteFileSync(NoteFileStorage fileStorage, CloudStorageProvider cloudProvider) {
        this.fileStorage = fileStorage;
        this.cloudProvider = cloudProvider;
    }

    public static synchronized NoteFileSync getInstance() {
        if (instance == null) {
            instance = new NoteFileSync(NoteFileStorage.getInstance());
        }
        return instance;
    }

    public void setNoteService(NoteService noteService) {
        this.noteService = noteService;
    }

    /**
     * 上传同步到云端
     */
    public boolean syncToCloud() {
        if (!cloudProvider.isEnabled()) {
            logger.info("[NoteFileSync] 云存储未启用，跳过上传");
            return false;
        }

        logger.info("[NoteFileSync] 开始上传同步到云端...");
        long startTime = System.currentTimeMillis();
        boolean overallOk = true;
        abortMessage = null;
        migrationHints.set(0);

        Path notesDir = fileStorage.getNotesDir();
        SyncUploadState uploadState = SyncUploadState.load(notesDir);
        try {
            SyncMetadata syncMeta = SyncMetadata.load(notesDir);
            normalizeSyncMeta(syncMeta);
            long lastSyncTime = syncMeta.getLastSyncTime();

            logger.info("[NoteFileSync] 上次同步时间: " + new Date(lastSyncTime));

            // 确保云端根目录存在
            boolean rootOk = cloudProvider.createDirectory("");
            if (!rootOk) {
                logger.error("[NoteFileSync] 创建云端根目录失败，终止上传");
                return false;
            }

            // 获取云端已存在的笔记列表（用于判断本地笔记是否需要上传）
            Set<String> cloudFolders = new HashSet<>();
            boolean cloudHasMeta = false;
            try {
                List<CloudFileInfo> cloudFiles = cloudProvider.listFiles("");
                for (CloudFileInfo f : cloudFiles) {
                    if (f.isDirectory() && isNoteFolderName(f.getName())) {
                        cloudFolders.add(f.getName());
                    } else if (!f.isDirectory() && SyncMetadata.META_FILE_NAME.equals(f.getName())) {
                        cloudHasMeta = true;
                    }
                }
                logger.info("[NoteFileSync] 云端已有 {} 个笔记", cloudFolders.size());
            } catch (Exception e) {
                logger.warn("[NoteFileSync] 获取云端笔记列表失败，将上传所有本地笔记: {}", e.getMessage());
            }

            // 分片笔记的冲突判定要对照云端逐文件 hash；元数据很小，每轮先拉一份（失败按缺失处理）
            SyncMetadata cloudMeta = downloadCloudMeta();

            int uploadedCount = 0;
            int skippedCount = 0;
            int failedCount = 0;
            int conflictCount = 0;
            int consecutiveFailures = 0;
            int sinceProgressSave = 0;
            long abortAfterFailures = Math.max(1,
                    AppConfig.getInstance().getLong(ConfigKeys.SYNC_ABORT_AFTER_FAILURES));
            long progressSaveEvery = AppConfig.getInstance().getLong(ConfigKeys.SYNC_PROGRESS_SAVE_EVERY);
            java.util.List<String> conflictList = new java.util.ArrayList<>();

            // 先统计需要上传的文件数
            java.util.List<Path> toUpload = new java.util.ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(notesDir)) {
                for (Path folderPath : stream) {
                    if (!Files.isDirectory(folderPath)) continue;
                    String folderName = folderPath.getFileName().toString();
                    if (!isNoteFolderName(folderName)) continue;
                    
                    if (shouldUpload(folderPath, lastSyncTime, syncMeta, cloudFolders, uploadState)) {
                        toUpload.add(folderPath);
                    } else {
                        skippedCount++;
                    }
                }
            }

            int total = toUpload.size();
            logger.info("[云同步上传] 需要上传: {} 个, 跳过: {} 个（未修改）", total, skippedCount);
            if (total > 0) {
                for (Path p : toUpload) {
                    logger.debug("  待上传: {}", p.getFileName().toString());
                }
            }

            // 上传文件（带进度显示和冲突检测）
            if (total > 0) {
                logger.debug("正在上传...");
            }
            
            for (int i = 0; i < toUpload.size(); i++) {
                if (abortMessage != null) {
                    overallOk = false;
                    break;
                }
                Path folderPath = toUpload.get(i);
                String folderName = folderPath.getFileName().toString();
                System.out.print("  [" + (i + 1) + "/" + total + "] " + folderName + " ... ");
                logger.info("[NoteFileSync] 上传进度: " + (i + 1) + "/" + total);
                
                // 上传前检查云端版本，防止覆盖更新的数据
                boolean skipUpload;
                if (ShardedNoteStore.isSharded(folderPath)) {
                    skipUpload = skipShardedUpload(folderPath, folderName, uploadState, cloudMeta);
                } else if (cloudProvider.exists(folderName + "/" + NoteMeta.FILE_NAME)) {
                    logger.warn("[NoteFileSync] 云端 {} 已是分片格式，本机还是 v1 单文件；请先在本机执行迁移，跳过上传", folderName);
                    skipUpload = true;
                } else {
                    skipUpload = checkUploadConflict(folderPath, folderName);
                }
                if (skipUpload) {
                    conflictCount++;
                    conflictList.add(folderName);
                    logger.warn("[NoteFileSync] 上传冲突（云端版本更高或格式不一致）: {}", folderName);
                    continue; // 跳过上传
                }
                
                if (uploadNoteFolder(folderPath, uploadState, !cloudFolders.contains(folderName))) {
                    uploadedCount++;
                    consecutiveFailures = 0;
                    updateSyncMetadata(syncMeta, folderPath);
                    // 中途退出也不能丢基线，否则下一轮会把已传的笔记全部重传
                    if (progressSaveEvery > 0 && ++sinceProgressSave >= progressSaveEvery) {
                        uploadState.save(notesDir);
                        syncMeta.save(notesDir);
                        sinceProgressSave = 0;
                    }
                    logger.debug("上传成功: {}", folderName);
                } else {
                    failedCount++;
                    overallOk = false;
                    consecutiveFailures++;
                    logger.error("上传失败: {}", folderName);
                    if (consecutiveFailures >= abortAfterFailures) {
                        logger.warn("[NoteFileSync] 连续 {} 篇上传失败，疑似云端限流或网络异常，中止本轮；"
                                + "剩余 {} 篇留给下次同步重试", consecutiveFailures, total - i - 1);
                        break;
                    }
                }
            }

            // 格式高于本机支持时整轮停写：旧代码不能拿自己的格式覆盖新格式的云端
            if (abortMessage != null) {
                logger.error("[NoteFileSync] 同步中止: {}", abortMessage);
                return false;
            }

            // 处理已删除的笔记：同步删除云端
            int deletedCount = syncDeletedNotesToCloud(notesDir, syncMeta);

            // 知识库配置（词表等）走独立通道，失败不影响笔记同步结果
            if (!syncKbConfigToCloud(uploadState)) {
                logger.warn("[NoteFileSync] 知识库配置上传未完成");
            }

            // 保存元数据：
            // - 无论整体是否成功，都保存已成功上传的条目，避免下次重复上传
            // - 只有整体成功且确有变更时才更新 lastSyncTime（时间戳一变 meta 就不一样了，
            //   零变更轮次必须保持内容不变，下面的 hash 跳过才生效）
            if (overallOk && uploadedCount + deletedCount > 0) {
                syncMeta.setLastSyncTime(System.currentTimeMillis());
            }
            syncMeta.save(notesDir);

            // 上传 .sync_meta.json 到云端（用于跨设备版本比较）
            boolean metaOk = uploadSyncMetaToCloud(syncMeta, uploadState, cloudHasMeta);
            if (!metaOk) {
                overallOk = false;
            }

            long elapsed = System.currentTimeMillis() - startTime;
            logger.info("[NoteFileSync] 上传同步完成: 成功 {} 个, 失败 {} 个, 冲突 {} 个, 删除 {} 个, 跳过 {} 个, 耗时 {}ms", 
                uploadedCount, failedCount, conflictCount, deletedCount, skippedCount, elapsed);
            
            // 如果有冲突，提示用户
            if (conflictCount > 0) {
                logger.warn("检测到版本冲突的笔记（云端版本更高，已跳过上传）: {}", conflictList);
            }

            warnMigrationHints();

            return overallOk;

        } catch (Exception e) {
            logger.error("[NoteFileSync] 上传同步失败: " + e.getMessage());
            e.printStackTrace();
            return false;
        } finally {
            // 中途失败也要记住已传成功的文件，下一轮只补剩下的
            uploadState.save(notesDir);
        }
    }

    /**
     * 同步删除已标记为 deleted 的笔记到云端
     * @param notesDir 本地笔记目录
     * @param syncMeta 同步元数据
     * @return 成功删除的笔记数量
     */
    private int syncDeletedNotesToCloud(Path notesDir, SyncMetadata syncMeta) {
        int deletedCount = 0;
        java.util.List<Path> toDelete = new java.util.ArrayList<>();
        
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(notesDir)) {
            for (Path folderPath : stream) {
                if (!Files.isDirectory(folderPath)) continue;
                String folderName = folderPath.getFileName().toString();
                if (!isNoteFolderName(folderName)) continue;
                
                // 检查该笔记是否被标记为已删除
                Path metaFile = folderPath.resolve(NoteMeta.FILE_NAME);
                if (Files.isRegularFile(metaFile)) {
                    try {
                        if (NoteMeta.read(metaFile).deleted) {
                            toDelete.add(folderPath);
                        }
                    } catch (IOException e) {
                        logger.warn("[NoteFileSync] 读取分片元数据失败: " + metaFile);
                    }
                    continue;
                }
                Path noteFile = folderPath.resolve("note.md");
                if (Files.exists(noteFile)) {
                    try {
                        String content = Files.readString(noteFile);
                        if (isNoteDeleted(content)) {
                            toDelete.add(folderPath);
                        }
                    } catch (IOException e) {
                        logger.warn("[NoteFileSync] 读取笔记文件失败: " + noteFile);
                    }
                }
            }
        } catch (IOException e) {
            logger.error("[NoteFileSync] 遍历笔记目录失败: " + e.getMessage());
            return 0;
        }
        
        if (toDelete.isEmpty()) {
            return 0;
        }
        
        logger.info("[云同步删除] 需要删除: {} 个已删除的笔记", toDelete.size());
        
        for (Path folderPath : toDelete) {
            String folderName = folderPath.getFileName().toString();
            System.out.print("  删除 " + folderName + " ... ");
            
            try {
                // 1. 删除云端目录
                boolean cloudDeleted = cloudProvider.delete(folderName);
                if (cloudDeleted) {
                    logger.info("[NoteFileSync] 已删除云端笔记: " + folderName);
                }
                
                // 2. 删除本地目录（彻底删除）
                deleteLocalFolder(folderPath);
                
                // 3. 从元数据中移除
                syncMeta.getFiles().remove(folderName);
                
                deletedCount++;
                logger.debug("删除成功: {}", folderName);
                
            } catch (Exception e) {
                logger.error("[NoteFileSync] 删除笔记失败: {} - {}", folderName, e.getMessage());
            }
        }
        
        if (deletedCount > 0) {
            logger.info("[NoteFileSync] 已从云端删除 " + deletedCount + " 个笔记");
        }
        
        return deletedCount;
    }
    
    /**
     * 判断目录名是否代表一篇笔记。
     * 以 . 开头的是隐藏/元数据目录，以 _ 开头的是知识库内部数据（如 _kb 内容配置），
     * 两者都不参与笔记的上传、下载与删除。
     */
    /**
     * all 聚合退役为派生视图（{@link KbDirectory}）：云端残留的 all 不再下载回本地，
     * 本地那份也不再上传，避免一个旧清单继续在设备之间来回覆盖。
     */
    private static boolean isNoteFolderName(String name) {
        return !name.startsWith(".") && !name.startsWith("_")
                && !KbDirectory.AGGREGATE_KEY.equals(name);
    }

    /**
     * 上传 notes/_kb 下的知识库配置（词表等）。
     * 这些文件没有 note.md，也没有版本号，走独立通道，按内容 hash 判断是否变化。
     */
    private boolean syncKbConfigToCloud(SyncUploadState state) {
        Path kbDir = fileStorage.getNotesDir().resolve(Taxonomy.KB_DIR);
        if (!Files.isDirectory(kbDir)) {
            return true;
        }
        boolean fileCompare = AppConfig.getInstance().getBoolean(ConfigKeys.SYNC_FILE_COMPARE_ENABLED);
        try {
            Map<String, Long> cloudTimes = cloudKbFileTimes();
            List<Path> files;
            try (Stream<Path> walk = Files.walk(kbDir)) {
                files = walk.filter(Files::isRegularFile).toList();
            }
            boolean dirCreated = false;
            boolean ok = true;
            for (Path file : files) {
                String relative = kbDir.relativize(file).toString().replace("\\", "/");
                if (isLocalOnlyKbEntry(relative)) {
                    continue;
                }
                String stateKey = Taxonomy.KB_DIR + "/" + relative;
                String remotePath = stateKey;
                Long cloudTime = cloudTimes.get(relative);
                long localTime = Files.getLastModifiedTime(file).toMillis();
                long size = Files.size(file);

                byte[] data = null;
                String hash = null;
                if (fileCompare) {
                    // 配置很小，每轮直接按内容 hash 判断：WebDAV 返回的修改时间不可靠，
                    // 之前就因为它每轮都重传一次 taxonomy.yaml
                    data = Files.readAllBytes(file);
                    hash = SyncUploadState.sha256(data);
                    SyncUploadState.FileState st = state.getFile(stateKey);
                    if (cloudTime != null && st != null && hash.equals(st.hash)) {
                        state.recordFile(stateKey, size, localTime, hash);
                        continue;
                    }
                    // 升级后首次运行没有本地记录：云端不比本地旧，说明上次已传过，记下即可
                    if (cloudTime != null && st == null && localTime <= cloudTime + MTIME_TOLERANCE_MS) {
                        state.recordFile(stateKey, size, localTime, hash);
                        continue;
                    }
                } else if (cloudTime != null && localTime <= cloudTime + MTIME_TOLERANCE_MS) {
                    continue;
                }

                if (!dirCreated) {
                    cloudProvider.createDirectory(Taxonomy.KB_DIR);
                    dirCreated = true;
                }
                byte[] payload = (data != null) ? data : Files.readAllBytes(file);
                if (cloudProvider.upload(remotePath, payload)) {
                    if (fileCompare) {
                        state.recordFile(stateKey, size, localTime,
                                hash != null ? hash : SyncUploadState.sha256(payload));
                    }
                    logger.info("[NoteFileSync] 已上传知识库配置: {}", remotePath);
                } else {
                    logger.error("[NoteFileSync] 上传知识库配置失败: {}", remotePath);
                    ok = false;
                }
            }
            return ok;
        } catch (Exception e) {
            logger.error("[NoteFileSync] 上传知识库配置失败: {}", e.getMessage());
            return false;
        }
    }

    /** 下载云端 notes/_kb 配置，本地更新的不动。 */
    private boolean syncKbConfigFromCloud() {
        Path notesDir = fileStorage.getNotesDir();
        Path kbDir = notesDir.resolve(Taxonomy.KB_DIR);
        boolean fileCompare = AppConfig.getInstance().getBoolean(ConfigKeys.SYNC_FILE_COMPARE_ENABLED);
        SyncUploadState state = fileCompare ? SyncUploadState.load(notesDir) : null;
        boolean stateChanged = false;
        try {
            for (CloudFileInfo info : cloudProvider.listFilesRecursive(Taxonomy.KB_DIR)) {
                if (info.isDirectory()) {
                    continue;
                }
                String relative = info.getPath().substring(Taxonomy.KB_DIR.length() + 1);
                if (isLocalOnlyKbEntry(relative)) {
                    continue;
                }
                Path local = kbDir.resolve(relative);
                if (Files.exists(local)
                        && Files.getLastModifiedTime(local).toMillis() + MTIME_TOLERANCE_MS >= info.getLastModified()) {
                    continue;
                }
                downloadFile(info.getPath(), local);
                if (state != null) {
                    // 刚下载的就是云端那份，记下来，下一轮上传不必再传回去
                    byte[] data = Files.readAllBytes(local);
                    state.recordFile(info.getPath(), data.length,
                            Files.getLastModifiedTime(local).toMillis(), SyncUploadState.sha256(data));
                    stateChanged = true;
                }
            }
            return true;
        } catch (Exception e) {
            logger.error("[NoteFileSync] 下载知识库配置失败: {}", e.getMessage());
            return false;
        } finally {
            if (stateChanged) {
                state.save(notesDir);
            }
        }
    }

    /**
     * _kb 下只属于本机的派生内容，不参与云同步。
     *
     * health/ 是知识库健康报告：每天重生成、只反映本机块目录与索引状态，
     * 传上去会和另一台设备的版本互相覆盖，还会把本机治理细节带到云端。
     */
    private static boolean isLocalOnlyKbEntry(String relative) {
        String path = relative.replace("\\", "/");
        // format.yaml 是本机存储迁移状态，同步过去会让另一台没迁移的设备悄悄改写作格式
        return path.equals(StorageFormat.FORMAT_FILE)
                || path.equals(com.gt.kb.govern.KbHealthReport.DIR)
                || path.startsWith(com.gt.kb.govern.KbHealthReport.DIR + "/");
    }

    /** 云端 _kb 文件修改时间，key 为相对 _kb 的路径；目录不存在时返回空表。 */
    private Map<String, Long> cloudKbFileTimes() {
        Map<String, Long> times = new HashMap<>();
        try {
            for (CloudFileInfo info : cloudProvider.listFilesRecursive(Taxonomy.KB_DIR)) {
                if (!info.isDirectory()) {
                    times.put(info.getPath().substring(Taxonomy.KB_DIR.length() + 1), info.getLastModified());
                }
            }
        } catch (Exception e) {
            logger.warn("[NoteFileSync] 读取云端知识库配置列表失败: {}", e.getMessage());
        }
        return times;
    }
    
    /**
     * 检查笔记内容是否标记为已删除
     */
    private boolean isNoteDeleted(String content) {
        if (content == null || !content.startsWith("---")) {
            return false;
        }
        
        int endIndex = content.indexOf("---", 3);
        if (endIndex == -1) {
            return false;
        }
        
        String frontMatter = content.substring(3, endIndex);
        for (String line : frontMatter.split("\n")) {
            line = line.trim();
            if (line.startsWith("deleted:")) {
                String value = line.substring(8).trim();
                return "true".equalsIgnoreCase(value);
            }
        }
        
        return false;
    }
    
    /**
     * 递归删除本地文件夹
     */
    private void deleteLocalFolder(Path folder) throws IOException {
        if (!Files.exists(folder)) {
            return;
        }
        
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder)) {
            for (Path entry : stream) {
                if (Files.isDirectory(entry)) {
                    deleteLocalFolder(entry);
                } else {
                    Files.delete(entry);
                }
            }
        }
        Files.delete(folder);
    }

    /**
     * 从云端下载同步（无状态回调）
     */
    public boolean syncFromCloud() {
        return syncFromCloud(null);
    }

    /**
     * 从云端下载同步
     * 优先使用云端 .sync_meta.json 进行版本号快速比较
     * 使用 5 线程并发下载，每个任务间隔 0.3 秒
     * @param statusCallback 状态回调，用于更新 UI 状态栏
     */
    public boolean syncFromCloud(Consumer<String> statusCallback) {
        if (!cloudProvider.isEnabled()) {
            logger.info("[NoteFileSync] 云存储未启用，跳过下载");
            return false;
        }

        updateStatus(statusCallback, "正在检查云端文件...");
        logger.info("[NoteFileSync] 开始从云端下载同步...");
        long startTime = System.currentTimeMillis();
        abortMessage = null;
        migrationHints.set(0);

        try {
            Path notesDir = fileStorage.getNotesDir();
            SyncMetadata localMeta = SyncMetadata.load(notesDir);
            boolean metaChanged = normalizeSyncMeta(localMeta);
            SyncUploadState downloadState = SyncUploadState.load(notesDir);

            // 词表先落地，后续分类与治理才有依据
            if (!syncKbConfigFromCloud()) {
                logger.warn("[NoteFileSync] 知识库配置下载未完成");
            }

            // 尝试下载云端的 .sync_meta.json 进行快速版本比较
            SyncMetadata cloudMeta = downloadCloudMeta();
            boolean useVersionCompare = (cloudMeta != null && !cloudMeta.getFiles().isEmpty());

            // 获取云端文件夹列表
            List<CloudFileInfo> cloudFolders = cloudProvider.listFiles("");
            logger.info("[NoteFileSync] 云端笔记文件夹: " + cloudFolders.size() + " 个");

            // 先筛选出需要下载的文件夹
            List<DownloadTask> toDownload = new ArrayList<>();
            AtomicInteger skippedCount = new AtomicInteger(0);

            int totalFolders = (int) cloudFolders.stream().filter(f -> f.isDirectory() && isNoteFolderName(f.getName())).count();
            int checkCount = 0;
            
            if (useVersionCompare) {
                logger.info("[NoteFileSync] 使用版本号快速比较模式...");
            } else {
                logger.info("[NoteFileSync] 开始检查 " + totalFolders + " 个文件夹...");
            }

            for (CloudFileInfo cloudFolder : cloudFolders) {
                if (!cloudFolder.isDirectory()) {
                    continue;
                }

                String folderName = cloudFolder.getName();
                if (!isNoteFolderName(folderName)) {
                    continue;
                }

                checkCount++;
                Path localFolder = notesDir.resolve(folderName);

                boolean needDownload;
                if (useVersionCompare) {
                    // 快速版本比较：直接对比版本号
                    needDownload = shouldDownloadByVersion(folderName, localFolder, localMeta, cloudMeta);
                } else {
                    // 传统模式：逐个检查（慢）
                    if (checkCount % 10 == 0 || checkCount == totalFolders) {
                        logger.info("[NoteFileSync] 检查进度: " + checkCount + "/" + totalFolders);
                        updateStatus(statusCallback, "正在检查云端文件 " + checkCount + "/" + totalFolders + "...");
                    }
                    needDownload = shouldDownload(cloudFolder, localFolder, localMeta);
                }

                if (needDownload) {
                    toDownload.add(new DownloadTask(folderName, localFolder, cloudFolder));
                } else {
                    skippedCount.incrementAndGet();
                }
            }

            int totalToDownload = toDownload.size();
            logger.info("[NoteFileSync] 需要下载: " + totalToDownload + " 个, 跳过: " + skippedCount.get() + " 个");

            AtomicInteger downloadedCount = new AtomicInteger(0);
            AtomicInteger failedCount = new AtomicInteger(0);
            AtomicInteger progressCount = new AtomicInteger(0);
            // 用于线程安全地收集本次成功下载的任务（用于后续更新元数据/触发向量索引）
            List<DownloadTask> completedTasks = Collections.synchronizedList(new ArrayList<>());

            if (totalToDownload > 0) {
                updateStatus(statusCallback, "正在下载 0/" + totalToDownload + " 个文件...");
                
                // 使用 5 线程的线程池
                int threadCount = Math.min(5, totalToDownload);
                ExecutorService executor = Executors.newFixedThreadPool(threadCount);
                List<Future<Boolean>> futures = new ArrayList<>();

                logger.info("[NoteFileSync] 启动 " + threadCount + " 线程并发下载...");

                // 用于状态回调的 final 引用
                final Consumer<String> callback = statusCallback;
                final int total = totalToDownload;

                // 提交所有任务到线程池，每提交一个间隔 0.3 秒
                for (int i = 0; i < toDownload.size(); i++) {
                    final DownloadTask task = toDownload.get(i);

                    futures.add(executor.submit(() -> {
                        int current = progressCount.incrementAndGet();
                        logger.info("[NoteFileSync] 下载进度: " + current + "/" + total + " - " + task.folderName);
                        updateStatus(callback, "正在下载 " + current + "/" + total + " 个文件...");
                        
                        boolean success = downloadNoteFolder(task.folderName, task.localFolder);
                        if (success) {
                            downloadedCount.incrementAndGet();
                            completedTasks.add(task);
                        } else {
                            failedCount.incrementAndGet();
                        }
                        return success;
                    }));

                    // 每提交一个任务后延迟 0.3 秒，避免请求过于密集
                    if (i < toDownload.size() - 1) {
                        Thread.sleep(300);
                    }
                }

                // 等待所有任务完成
                executor.shutdown();
                boolean finished = executor.awaitTermination(60, TimeUnit.MINUTES);
                if (!finished) {
                    logger.error("[NoteFileSync] 下载超时，强制终止");
                    executor.shutdownNow();
                }

                // 批量更新同步元数据
                for (DownloadTask task : completedTasks) {
                    updateSyncMetadataFromCloud(localMeta, task.folderName, task.cloudInfo);
                    // 刚下载的文件就是云端那份：登记成上传基线，别让下一轮上传再传回去
                    recordFolderState(downloadState, task.localFolder);
                }
            }

            // 重建索引
            if (downloadedCount.get() > 0 && noteService != null) {
                updateStatus(statusCallback, "正在重建索引...");
                logger.info("[NoteFileSync] 重建索引...");
                noteService.rebuildIndexFromFiles();
            }

            // 增量触发向量索引：仅对本次成功下载的笔记进行索引（避免启动全量重建）
            if (!completedTasks.isEmpty()) {
                int triggered = 0;
                for (DownloadTask task : completedTasks) {
                    try {
                        NoteDto note = fileStorage.loadFromFile(task.localFolder);
                        if (note == null) {
                            continue;
                        }
                        if (note.deleted) {
                            continue;
                        }
                        String noteKey = (note.key != null && !note.key.isEmpty()) ? note.key : task.folderName;
                        note.key = noteKey;
                        VectorSearchManager.getInstance().indexNote(note);
                        triggered++;
                    } catch (Exception e) {
                        logger.warn("[NoteFileSync] 触发向量索引失败: {} - {}", task.folderName, e.getMessage());
                    }
                }
                logger.info("[NoteFileSync] 本次同步触发向量索引: {} 条", triggered);
            }

            // 更新同步时间并保存；没有下载时保持内容不变，
            // 免得下一轮上传把一模一样的 meta 再传一次
            if (downloadedCount.get() > 0) {
                localMeta.setLastSyncTime(System.currentTimeMillis());
            }
            localMeta.save(notesDir);
            if (downloadedCount.get() > 0) {
                downloadState.save(notesDir);
            }

            // 如果有下载，同时更新云端的 .sync_meta.json
            if (downloadedCount.get() > 0) {
                SyncUploadState uploadState = SyncUploadState.load(notesDir);
                uploadSyncMetaToCloud(localMeta, uploadState, true);
                uploadState.save(notesDir);
            }

            long elapsed = System.currentTimeMillis() - startTime;
            logger.info("[NoteFileSync] 下载同步完成: 成功 " + downloadedCount.get() + " 个, 失败 " + failedCount.get() + " 个, 跳过 " + skippedCount.get() + " 个, 耗时 " + elapsed + "ms");

            warnMigrationHints();
            if (abortMessage != null) {
                logger.error("[NoteFileSync] 同步中止: {}", abortMessage);
                updateStatus(statusCallback, "同步中止：云端格式高于本机支持，请升级客户端");
                return false;
            }

            updateStatus(statusCallback, "云同步完成");
            return true;

        } catch (Exception e) {
            logger.error("[NoteFileSync] 下载同步失败: " + e.getMessage());
            e.printStackTrace();
            updateStatus(statusCallback, "云同步失败");
            return false;
        }
    }
    
    /**
     * 更新状态回调（线程安全）
     */
    private void updateStatus(Consumer<String> callback, String status) {
        if (callback != null) {
            callback.accept(status);
        }
    }

    /**
     * 下载任务封装类
     */
    private static class DownloadTask {
        final String folderName;
        final Path localFolder;
        final CloudFileInfo cloudInfo;

        DownloadTask(String folderName, Path localFolder, CloudFileInfo cloudInfo) {
            this.folderName = folderName;
            this.localFolder = localFolder;
            this.cloudInfo = cloudInfo;
        }
    }

    /**
     * 启动时同步（无状态回调）
     */
    public void syncOnStart() {
        syncOnStart(null);
    }

    /**
     * 启动时同步（智能决定上传还是下载）
     * 注意：首次启动时不自动上传大量文件，避免触发云端限流
     * @param statusCallback 状态回调，用于更新 UI 状态栏
     */
    public void syncOnStart(Consumer<String> statusCallback) {
        if (!cloudProvider.isEnabled()) {
            updateStatus(statusCallback, "云存储未启用");
            return;
        }

        updateStatus(statusCallback, "正在检查云端...");
        logger.info("[NoteFileSync] 启动时同步检查...");

        try {
            // 检查云端是否有数据
            List<CloudFileInfo> cloudFolders = cloudProvider.listFiles("");
            int cloudCount = (int) cloudFolders.stream().filter(f -> f.isDirectory() && isNoteFolderName(f.getName())).count();

            // 检查本地是否有数据
            Path notesDir = fileStorage.getNotesDir();
            int localCount = 0;
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(notesDir)) {
                for (Path path : stream) {
                    if (Files.isDirectory(path) && isNoteFolderName(path.getFileName().toString())) {
                        localCount++;
                    }
                }
            }

            logger.info("[NoteFileSync] 本地: " + localCount + " 个, 云端: " + cloudCount + " 个");

            if (cloudCount > 0) {
                // 云端有数据，下载同步
                syncFromCloud(statusCallback);
            } else if (localCount > 0 && cloudCount == 0) {
                // 本地有数据但云端为空（首次迁移场景）
                // 不自动上传，提示用户手动同步
                logger.info("[NoteFileSync] ⚠️ 检测到首次迁移场景（本地 " + localCount + " 个，云端 0 个）");
                logger.info("[NoteFileSync] ⚠️ 为避免触发云端限流，请手动按 Alt+S 上传");
                logger.info("[NoteFileSync] ⚠️ 上传过程中请耐心等待，每个文件间隔 200ms");
                updateStatus(statusCallback, "就绪（云端为空，按Alt+S上传）");
            } else {
                updateStatus(statusCallback, "就绪");
            }

        } catch (Exception e) {
            logger.error("[NoteFileSync] 启动同步失败: " + e.getMessage());
            updateStatus(statusCallback, "同步失败");
        }
    }

    /**
     * 上传前检查云端版本，防止覆盖更新的数据
     * 
     * @return true 如果检测到冲突（云端版本更高），false 如果无冲突（可以上传）
     */
    private boolean checkUploadConflict(Path folderPath, String folderName) {
        try {
            // 读取本地笔记
            NoteDto localNote = fileStorage.loadFromFile(folderPath);
            if (localNote == null) {
                return false; // 本地无法读取，无法判断冲突
            }
            
            // 尝试下载云端 note.md
            String remotePath = folderName + "/note.md";
            byte[] cloudData = cloudProvider.download(remotePath);
            
            if (cloudData == null) {
                return false; // 云端不存在，无冲突，可以上传
            }
            
            // 解析云端版本号
            String cloudContent = new String(cloudData, StandardCharsets.UTF_8);
            int cloudVersion = parseVersion(cloudContent);
            
            // 比较版本号
            if (cloudVersion > localNote.version) {
                logger.warn("[NoteFileSync] 检测到上传冲突: " + folderName + 
                    " (本地 v" + localNote.version + " < 云端 v" + cloudVersion + ")");
                return true; // 冲突！云端版本更高
            }
            
            return false; // 无冲突，可以上传
            
        } catch (Exception e) {
            logger.error("[NoteFileSync] 检查上传冲突失败: " + folderName + " - " + e.getMessage());
            return false; // 出错时允许上传（保守策略）
        }
    }

    /**
     * 判断是否需要上传
     * 
     * 比较逻辑：
     * 1. 如果云端不存在该笔记，需要上传（即使本地元数据有记录）
     * 2. 如果 SyncMetadata 中没有记录，说明是新文件，需要上传
     * 3. 如果文件修改时间或大小与记录不同，说明文件有变化，需要上传
     * 4. 额外检查 assets 目录是否有新增文件
     * 
     * @param folderPath 本地笔记文件夹路径
     * @param lastSyncTime 上次同步时间
     * @param syncMeta 同步元数据
     * @param cloudFolders 云端已存在的笔记文件夹名称集合
     */
    private boolean shouldUpload(Path folderPath, long lastSyncTime, SyncMetadata syncMeta,
            Set<String> cloudFolders, SyncUploadState uploadState) {
        try {
            boolean sharded = ShardedNoteStore.isSharded(folderPath);
            Path noteFile = folderPath.resolve("note.md");
            if (!sharded && !Files.exists(noteFile)) {
                return false;
            }

            // 检查元数据中是否有记录
            // 纯 key 目录，relativePath 直接使用目录名（key）；v2 以 _meta.yaml 为入口
            String relativePath = folderPath.getFileName().toString();
            String entryKey = sharded ? relativePath + "/" + NoteMeta.FILE_NAME : relativePath;
            Path entryFile = sharded ? folderPath.resolve(NoteMeta.FILE_NAME) : noteFile;
            SyncMetadata.FileMetadata fm = syncMeta.getFiles().get(entryKey);

            // 检查云端是否存在该笔记
            // 如果云端不存在，即使本地元数据有记录也需要上传（可能是之前上传失败或云端被误删）
            if (!cloudFolders.isEmpty() && !cloudFolders.contains(relativePath)) {
                logger.info("[NoteFileSync] 云端不存在，需要上传: " + relativePath);
                return true;
            }

            if (fm == null) {
                // 没有记录，说明是新文件，需要上传
                logger.info("[NoteFileSync] 新笔记需要上传: " + relativePath);
                return true;
            }

            long fileModified = Files.getLastModifiedTime(entryFile).toMillis();
            long fileSize = Files.size(entryFile);

            // 元数据自愈：如果历史 size/mtime 为 0，则用当前实际值修复，避免全量上传
            if (fm.lastModified == 0 || fm.size == 0) {
                logger.warn("[NoteFileSync] 元数据自愈，强制上传: {} (旧: size={}, mtime={})", relativePath, fm.size, fm.lastModified);
                fm.lastModified = fileModified;
                fm.size = fileSize;
                syncMeta.updateFile(entryKey, fileModified, fileSize, "");
                return true; // 修复后强制本次上传，确保云端同步
            }

            // 分片笔记按内容判定：元数据只在版本/字段变化时改内容，块级编辑可能只动分片
            if (sharded && AppConfig.getInstance().getBoolean(ConfigKeys.SYNC_FILE_COMPARE_ENABLED)) {
                String metaHash = SyncUploadState.sha256(Files.readAllBytes(entryFile));
                if (fm.hash == null || fm.hash.isEmpty() || !metaHash.equals(fm.hash)) {
                    logger.info("[NoteFileSync] 分片元数据有变化: " + relativePath);
                    return true;
                }
                if (folderHasUnsyncedFiles(folderPath, relativePath, uploadState)) {
                    logger.info("[NoteFileSync] 分片或附件未上传: " + relativePath);
                    return true;
                }
                return false;
            }

            // 比较文件修改时间和大小与 SyncMetadata 中记录的值
            // 只有当修改时间或大小变化时才需要上传
            if (fileModified != fm.lastModified || fileSize != fm.size) {
                logger.info("[NoteFileSync] 文件已修改: " + relativePath + 
                    " (时间: " + fm.lastModified + " -> " + fileModified + 
                    ", 大小: " + fm.size + " -> " + fileSize + ")");
                return true;
            }

            // 检查 assets 目录是否有新增或修改的文件
            Path assetsDir = folderPath.resolve("assets");
            if (Files.exists(assetsDir) && Files.isDirectory(assetsDir)) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(assetsDir)) {
                    for (Path assetFile : stream) {
                        if (Files.isRegularFile(assetFile)) {
                            long assetModified = Files.getLastModifiedTime(assetFile).toMillis();
                            // 如果资源文件修改时间晚于上次记录的同步时间，需要上传
                            if (assetModified > fm.lastModified) {
                                logger.info("[NoteFileSync] 资源文件有更新: " + assetFile.getFileName());
                                return true;
                            }
                        }
                    }
                }
            }

            return false;

        } catch (IOException e) {
            return true; // 出错时尝试上传
        }
    }

    /**
     * 基于版本号快速判断是否需要下载
     * 只比较版本号，不调用 API，速度快
     */
    private boolean shouldDownloadByVersion(String folderName, Path localFolder, 
            SyncMetadata localMeta, SyncMetadata cloudMeta) {
        
        // 本地不存在，需要下载
        if (!Files.exists(localFolder)) {
            logger.info("[NoteFileSync] 新笔记（本地不存在）: " + folderName);
            return true;
        }

        // 云端是分片格式：以 _meta.yaml 的版本记录判断，和 v1 note.md 的记录互不相干
        SyncMetadata.FileMetadata cloudV2 = cloudMeta.getFiles().get(folderName + "/" + NoteMeta.FILE_NAME);
        if (cloudV2 != null && cloudV2.version > 0) {
            return shouldDownloadSharded(folderName, localFolder, localMeta, cloudV2.version);
        }

        // 获取云端版本号
        SyncMetadata.FileMetadata cloudFm = cloudMeta.getFiles().get(folderName);
        if (cloudFm == null) {
            // 云端 meta 中没有记录，但云端文件夹存在
            // 如果本地不存在，需要下载
            if (!Files.exists(localFolder)) {
                logger.info("[NoteFileSync] 新笔记（meta不完整但本地不存在）: " + folderName);
                return true;
            }
            // 本地存在但 meta 不完整，跳过（保守策略）
            return false;
        }
        int cloudVersion = cloudFm.version;

        // 获取本地版本号
        SyncMetadata.FileMetadata localFm = localMeta.getFiles().get(folderName);
        int localVersion = 0;
        if (localFm != null && localFm.version > 0) {
            localVersion = localFm.version;
        } else {
            // 本地 meta 没有版本号，从文件读取
            Path noteFile = localFolder.resolve("note.md");
            if (Files.exists(noteFile)) {
                localVersion = parseVersionFromFile(noteFile);
            }
        }

        // 比较版本号
        if (cloudVersion > localVersion) {
            logger.info("[NoteFileSync] 云端版本更高: " + folderName + 
                " (本地 v" + localVersion + " < 云端 v" + cloudVersion + ")");
            return true;
        }

        return false;
    }

    /** 云端分片笔记的版本比较：本机还是 v1 时只提示迁移，不动本地文件。 */
    private boolean shouldDownloadSharded(String folderName, Path localFolder,
            SyncMetadata localMeta, int cloudVersion) {
        if (!ShardedNoteStore.isSharded(localFolder)) {
            if (Files.isRegularFile(localFolder.resolve("note.md"))) {
                migrationHints.incrementAndGet();
                logger.warn("[NoteFileSync] 云端 {} 是分片格式，本机还是 v1 单文件；跳过下载，请先在本机执行迁移", folderName);
                return false;
            }
            // 本地目录里没有 note.md 也没有元数据：按新笔记下载
            return true;
        }
        int localVersion = 0;
        NoteMeta meta = readLocalMeta(localFolder);
        if (meta != null) {
            localVersion = meta.version;
        } else {
            SyncMetadata.FileMetadata fm = localMeta.getFiles().get(folderName + "/" + NoteMeta.FILE_NAME);
            if (fm != null) {
                localVersion = fm.version;
            }
        }
        if (cloudVersion > localVersion) {
            logger.info("[NoteFileSync] 云端分片版本更高: " + folderName
                    + " (本地 v" + localVersion + " < 云端 v" + cloudVersion + ")");
            return true;
        }
        return false;
    }

    /**
     * 判断是否需要下载（传统模式，需要调用 API）
     */
    private boolean shouldDownload(CloudFileInfo cloudFolder, Path localFolder, SyncMetadata syncMeta) {
        String folderName = cloudFolder.getName();
        
        // 本地不存在，需要下载
        if (!Files.exists(localFolder)) {
            logger.info("[NoteFileSync] 新笔记（本地不存在）: " + folderName);
            return true;
        }

        // 分片目录与 v1 单文件不互相覆盖，版本判定只在同一格式内做
        boolean remoteSharded = cloudProvider.exists(folderName + "/" + NoteMeta.FILE_NAME);
        boolean localSharded = ShardedNoteStore.isSharded(localFolder);
        if (remoteSharded) {
            if (!localSharded && Files.isRegularFile(localFolder.resolve("note.md"))) {
                migrationHints.incrementAndGet();
                logger.warn("[NoteFileSync] 云端 {} 是分片格式，本机还是 v1 单文件；跳过下载，请先在本机执行迁移", folderName);
                return false;
            }
            NoteMeta remoteMeta = downloadCloudNoteMeta(folderName);
            if (remoteMeta == null) {
                return false;
            }
            NoteMeta localMeta = readLocalMeta(localFolder);
            int localVersion = localMeta == null ? 0 : localMeta.version;
            if (remoteMeta.version > localVersion) {
                logger.info("[NoteFileSync] 云端分片版本更高: " + folderName
                        + " (本地 v" + localVersion + " < 云端 v" + remoteMeta.version + ")");
                return true;
            }
            return false;
        }
        if (localSharded) {
            logger.warn("[NoteFileSync] 本机 {} 已迁移为分片格式，云端还是 v1 单文件；跳过下载，等待本机上传", folderName);
            return false;
        }

        try {
            Path localNoteFile = localFolder.resolve("note.md");
            if (!Files.exists(localNoteFile)) {
                logger.info("[NoteFileSync] 新笔记（note.md不存在）: " + folderName);
                return true;
            }

            long localModified = Files.getLastModifiedTime(localNoteFile).toMillis();
            long localSize = Files.size(localNoteFile);

            // 获取云端 note.md 的精确信息，仅用于存在性与大小参考；mtime 不参与更新判定（坚果云 mtime=上传时间）
            CloudFileInfo noteInfo = cloudProvider.getFileInfo(folderName + "/note.md");
            if (noteInfo == null) {
                // 无法获取信息，记录本地状态并跳过，等待下次
                syncMeta.updateFileWithCloudTime(folderName, localModified, localSize, localModified);
                return false;
            }

            long cloudSize = noteInfo.getSize();

            // 检查同步元数据：是否已经同步过这个文件夹（key 为键）
            SyncMetadata.FileMetadata fm = syncMeta.getFiles().get(folderName);
            
            if (fm == null) {
                // 首次：仅当大小不同才下载；mtime 不作为判定依据
                if (cloudSize > 0 && cloudSize != localSize) {
                    logger.info("[NoteFileSync] 首次记录且大小不同，需下载: " + folderName);
                    return true;
                }
                // 记录并跳过
                syncMeta.updateFileWithCloudTime(folderName, localModified, localSize, localModified);
                return false;
            }

            // 元数据缺损自愈：历史 size/mtime 为 0 时直接修复并强制下载
            if ((fm.size == 0 && localSize > 0) || fm.cloudModified == 0) {
                logger.warn("[NoteFileSync] 元数据自愈，强制下载: {} (旧: size={}, cloudModified={})", folderName, fm.size, fm.cloudModified);
                long fixedCloud = (fm.cloudModified == 0) ? localModified : fm.cloudModified;
                fm.size = localSize;
                fm.cloudModified = fixedCloud;
                syncMeta.updateFileWithCloudTime(folderName, localModified, localSize, fixedCloud);
                return true; // 修复后强制本次下载，确保本地同步
            }

            // 云端大小与记录相同 → 云端没变，直接跳过
            if (cloudSize > 0 && cloudSize == fm.size) {
                return false;  // 不需要下载
            }

            // 云端大小变了，需要版本判定
            logger.info("[NoteFileSync] 同步版本判定: " + folderName + " (云端 size: " + cloudSize + ", 记录 size: " + fm.size + ")");
            return resolveConflictIfNeeded(localFolder, folderName);

        } catch (Exception e) {
            return true; // 出错时尝试下载
        }
    }
    
    /**
     * 检查是否需要下载（避免不必要的下载）
     */
    private boolean resolveConflictIfNeeded(Path localFolder, String cloudFolderName) {
        try {
            // 读取本地笔记
            NoteDto localNote = fileStorage.loadFromFile(localFolder);
            if (localNote == null) {
                return true; // 本地无法读取，下载云端版本
            }

            // 下载云端笔记内容来比较版本
            String remotePath = cloudFolderName + "/note.md";
            byte[] cloudData = cloudProvider.download(remotePath);
            if (cloudData == null) {
                return false; // 云端无法读取，保持本地版本
            }

            // 临时解析云端笔记
            String cloudContent = new String(cloudData, StandardCharsets.UTF_8);
            int cloudVersion = parseVersion(cloudContent);
            long cloudUpdatedAt = parseUpdatedAt(cloudContent);

            // 版本号高的胜出
            if (cloudVersion > localNote.version) {
                logger.info("[NoteFileSync] 云端版本更高: " + cloudFolderName + " (本地 v" + localNote.version + " < 云端 v" + cloudVersion + ")");
                return true; // 下载云端版本
            } else if (cloudVersion < localNote.version) {
                logger.info("[NoteFileSync] 本地版本更高: " + cloudFolderName + " (本地 v" + localNote.version + " > 云端 v" + cloudVersion + ")");
                return false; // 保持本地版本
            } else {
                // 版本相同，比较更新时间
                if (cloudUpdatedAt > localNote.updatedAt) {
                    logger.info("[NoteFileSync] 版本相同但云端更新: " + cloudFolderName);
                    return true;
                }
                // 版本相同且本地更新或相同，跳过下载
                return false;
            }

        } catch (Exception e) {
            logger.error("[NoteFileSync] 冲突检测失败: " + e.getMessage());
            return true; // 出错时下载云端版本
        }
    }

    /**
     * 从内容中解析版本号
     */
    private int parseVersion(String content) {
        int idx = content.indexOf("version:");
        if (idx < 0) return 1;
        int endIdx = content.indexOf("\n", idx);
        if (endIdx < 0) endIdx = content.length();
        String value = content.substring(idx + 8, endIdx).trim();
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    /**
     * 从内容中解析更新时间
     */
    private long parseUpdatedAt(String content) {
        int idx = content.indexOf("updatedAt:");
        if (idx < 0) return 0;
        int endIdx = content.indexOf("\n", idx);
        if (endIdx < 0) endIdx = content.length();
        String value = content.substring(idx + 10, endIdx).trim();
        try {
            return java.time.Instant.parse(value).toEpochMilli();
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 上传笔记文件夹
     */
    private boolean uploadNoteFolder(Path folderPath, SyncUploadState state, boolean force) {
        String folderName = folderPath.getFileName().toString();
        if (ShardedNoteStore.isSharded(folderPath)) {
            return uploadShardedNoteFolder(folderPath, state, force);
        }
        logger.info("[NoteFileSync] 上传文件夹: " + folderName);
        boolean fileCompare = AppConfig.getInstance().getBoolean(ConfigKeys.SYNC_FILE_COMPARE_ENABLED);

        try {
            // 确保云端目录存在
            cloudProvider.createDirectory(folderName);

            // 上传文件夹中的所有文件，按文件记录的状态跳过没变的（assets 不再整篇重传）
            try (Stream<Path> files = Files.walk(folderPath)) {
                List<Path> fileList = files.filter(Files::isRegularFile).collect(Collectors.toList());

                for (Path file : fileList) {
                    String remotePath = folderName + "/"
                            + folderPath.relativize(file).toString().replace("\\", "/");
                    long size = Files.size(file);
                    long mtime = Files.getLastModifiedTime(file).toMillis();
                    SyncUploadState.FileState st = fileCompare ? state.getFile(remotePath) : null;

                    // 大小和修改时间都没变，内容不会变；云端目录缺失（force）时除外
                    if (!force && st != null && st.size == size && st.mtime == mtime) {
                        continue;
                    }

                    byte[] data = Files.readAllBytes(file);
                    String hash = SyncUploadState.sha256(data);
                    if (!force && st != null && hash.equals(st.hash)) {
                        // 只是时间戳被动过，内容没变
                        state.recordFile(remotePath, size, mtime, hash);
                        continue;
                    }

                    if (!cloudProvider.upload(remotePath, data)) {
                        logger.error("[NoteFileSync] 上传失败: {}", remotePath);
                        return false;
                    }
                    if (fileCompare) {
                        state.recordFile(remotePath, size, mtime, hash);
                    }
                }
            }

            return true;

        } catch (IOException e) {
            logger.error("[NoteFileSync] 上传文件夹IO异常: {}", e.getMessage(), e);
            return false;
        } catch (Exception e) {
            logger.error("[NoteFileSync] 上传文件夹异常: {}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * 下载笔记文件夹（旧方法，保留兼容）
     */
    private boolean downloadNoteFolder(String folderName, Path localFolder) {
        logger.info("[NoteFileSync] 下载文件夹: " + folderName);

        try {
            boolean remoteSharded = cloudProvider.exists(folderName + "/" + NoteMeta.FILE_NAME);
            if (remoteSharded) {
                return downloadShardedNote(folderName, localFolder);
            }
            if (ShardedNoteStore.isSharded(localFolder)) {
                logger.warn("[NoteFileSync] 本机 {} 已是分片格式，云端还是 v1；跳过，不用单文件覆盖分片目录", folderName);
                return false;
            }

            // 确保本地目录存在
            if (!Files.exists(localFolder)) {
                Files.createDirectories(localFolder);
            }

            // 获取云端文件列表
            List<CloudFileInfo> cloudFiles = cloudProvider.listFiles(folderName);

            for (CloudFileInfo cloudFile : cloudFiles) {
                if (cloudFile.isDirectory()) {
                    // 递归处理子目录（如 assets）
                    String subDirName = cloudFile.getName();
                    Path localSubDir = localFolder.resolve(subDirName);
                    if (!Files.exists(localSubDir)) {
                        Files.createDirectories(localSubDir);
                    }

                    List<CloudFileInfo> subFiles = cloudProvider.listFiles(folderName + "/" + subDirName);
                    for (CloudFileInfo subFile : subFiles) {
                        if (!subFile.isDirectory()) {
                            downloadFileIfNewer(folderName + "/" + subDirName + "/" + subFile.getName(),
                                    localSubDir.resolve(subFile.getName()), subFile);
                        }
                    }
                } else {
                    // 下载文件
                    downloadFileIfNewer(folderName + "/" + cloudFile.getName(),
                            localFolder.resolve(cloudFile.getName()), cloudFile);
                }
            }

            return true;

        } catch (IOException e) {
            logger.error("[NoteFileSync] 下载文件夹失败: " + e.getMessage());
            return false;
        }
    }

    /** 本地已存在且大小、时间与云端一致时不重复下载 */
    private void downloadFileIfNewer(String remotePath, Path localPath, CloudFileInfo cloudInfo) throws IOException {
        if (Files.exists(localPath) && cloudInfo.getSize() > 0) {
            long localSize = Files.size(localPath);
            long localMtime = Files.getLastModifiedTime(localPath).toMillis();
            if (localSize == cloudInfo.getSize()
                    && localMtime + MTIME_TOLERANCE_MS >= cloudInfo.getLastModified()) {
                return;
            }
        }
        downloadFile(remotePath, localPath);
    }


    /**
     * 下载单个文件
     */
    private void downloadFile(String remotePath, Path localPath) throws IOException {
        byte[] data = cloudProvider.download(remotePath);
        if (data != null) {
            // 确保父目录存在
            Path parent = localPath.toAbsolutePath().getParent();
            if (!Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            // 先写临时文件再原子替换：中断时不会留下半个 note.md 或半个词表
            Path tmp = Files.createTempFile(parent, localPath.getFileName().toString(), ".tmp");
            try {
                Files.write(tmp, data);
                Files.move(tmp, localPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
            logger.info("[NoteFileSync] 已下载: " + localPath.getFileName());
        }
    }

    // ==================== 分片笔记（v2）同步 ====================

    /**
     * 下载一篇分片笔记。
     *
     * 顺序固定为「分片先全部读进内存 → 本地合并/落盘 → 元数据最后写 → 清理旧分片」：
     * 缺任何一片都不落盘，不会让本地出现半篇正文；冲突副本是同步产物，不参与清理。
     */
    private boolean downloadShardedNote(String folderName, Path localFolder) {
        try {
            byte[] metaData = cloudProvider.download(folderName + "/" + NoteMeta.FILE_NAME);
            if (metaData == null || metaData.length == 0) {
                logger.error("[NoteFileSync] 云端分片元数据缺失: {}", folderName);
                return false;
            }
            NoteMeta remoteMeta = NoteMeta.parse(new String(metaData, StandardCharsets.UTF_8));
            if (remoteMeta.format > StorageFormat.SUPPORTED_MAX) {
                abortMessage = "云端笔记 " + folderName + " 为格式 " + remoteMeta.format
                        + "，高于本机支持的上限 " + StorageFormat.SUPPORTED_MAX + "，请升级客户端后再同步";
                logger.error("[NoteFileSync] {}", abortMessage);
                return false;
            }
            boolean localSharded = ShardedNoteStore.isSharded(localFolder);
            if (!localSharded && Files.isRegularFile(localFolder.resolve("note.md"))) {
                migrationHints.incrementAndGet();
                logger.warn("[NoteFileSync] 云端 {} 是分片格式，本机是 v1 单文件，跳过下载；请先在本机执行迁移", folderName);
                return false;
            }

            // 分片先全部读进内存：缺一片就不落盘，避免本地出现半篇正文
            Map<String, byte[]> shardData = new LinkedHashMap<>();
            StringBuilder remoteBody = new StringBuilder();
            for (String shard : remoteMeta.shards) {
                byte[] data = cloudProvider.download(folderName + "/" + shard + ".md");
                if (data == null) {
                    logger.error("[NoteFileSync] 云端分片缺失: {}/{}", folderName, shard);
                    return false;
                }
                shardData.put(shard, data);
                remoteBody.append(new String(data, StandardCharsets.UTF_8));
            }

            NoteDto remoteNote = remoteMeta.toDto();
            remoteNote.bodyMd = remoteBody.toString();
            remoteNote.folderPath = localFolder.toString();

            if (localSharded) {
                NoteDto localNote = fileStorage.loadFromFile(localFolder);
                NoteMeta localMeta = readLocalMeta(localFolder);
                if (localNote == null || localMeta == null) {
                    logger.error("[NoteFileSync] 本机分片笔记读取失败，保留现场跳过下载: {}", folderName);
                    return false;
                }
                if (!remoteNote.bodyMd.equals(localNote.bodyMd) && !remoteNote.bodyMd.isBlank()) {
                    mergeAndSave(localFolder, localNote, localMeta, remoteNote, remoteMeta);
                    return true;
                }
            }

            Files.createDirectories(localFolder);
            for (Map.Entry<String, byte[]> e : shardData.entrySet()) {
                writeBytes(localFolder.resolve(e.getKey() + ".md"), e.getValue());
            }
            // 元数据原样落盘：别的版本写入的未知字段不丢
            writeBytes(localFolder.resolve(NoteMeta.FILE_NAME), metaData);
            // 行号缓存属于本机派生数据，分片一换就失效
            Files.deleteIfExists(localFolder.resolve(ShardManifest.FILE_NAME));
            deleteLocalStaleShards(localFolder, remoteMeta);
            downloadShardedAssets(folderName, localFolder);
            return true;
        } catch (Exception e) {
            logger.error("[NoteFileSync] 下载分片笔记失败: {} - {}", folderName, e.getMessage(), e);
            return false;
        }
    }

    /** 两端正文不同：按块 ID 合并，败者落成本机冲突副本，合并结果带新版本号保存。 */
    private void mergeAndSave(Path localFolder, NoteDto localNote, NoteMeta localMeta,
            NoteDto remoteNote, NoteMeta remoteMeta) {
        BlockMerge.Result result = BlockMerge.merge(localNote, localMeta, remoteNote, remoteMeta);
        writeConflictCopies(localFolder, localMeta, result.conflicts());
        NoteDto merged = result.merged() && remoteNote.updatedAt >= localNote.updatedAt ? remoteNote : localNote;
        merged.bodyMd = result.body();
        merged.version = Math.max(localMeta.version, remoteMeta.version) + 1;
        merged.updatedAt = System.currentTimeMillis();
        merged.folderPath = localFolder.toString();
        if (merged.key == null || merged.key.isEmpty()) {
            merged.key = localFolder.getFileName().toString();
        }
        fileStorage.getShardStore().save(merged, localFolder);
        logger.info("[NoteFileSync] 分片笔记已块级合并: {} 冲突块={} 版本=v{}",
                merged.key, result.conflicts().size(), merged.version);
    }

    /** 删除本地清单外的旧分片与 v1 note.md；冲突副本不是分片，保留。 */
    private void deleteLocalStaleShards(Path localFolder, NoteMeta meta) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(localFolder, "*.md")) {
            for (Path file : stream) {
                if (!Files.isRegularFile(file)) {
                    continue;
                }
                String name = file.getFileName().toString();
                String base = name.substring(0, name.length() - 3);
                if (!meta.shards.contains(base) && !ShardedNoteStore.isConflictFile(name)) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    private void downloadShardedAssets(String folderName, Path localFolder) {
        try {
            List<CloudFileInfo> assets = cloudProvider.listFiles(folderName + "/assets");
            for (CloudFileInfo info : assets) {
                if (info.isDirectory()) {
                    continue;
                }
                downloadFileIfNewer(folderName + "/assets/" + info.getName(),
                        localFolder.resolve("assets").resolve(info.getName()), info);
            }
        } catch (Exception e) {
            logger.warn("[NoteFileSync] 下载分片笔记附件失败: {} - {}", folderName, e.getMessage());
        }
    }

    /**
     * 上传分片笔记：分片 → 其它附件 → _meta.yaml 最后，再删云端清单外的旧分片。
     * 顺序保证任何时刻云端元数据列出的分片都是完整的一批。
     */
    private boolean uploadShardedNoteFolder(Path folderPath, SyncUploadState state, boolean force) {
        String folderName = folderPath.getFileName().toString();
        NoteMeta meta = readLocalMeta(folderPath);
        if (meta == null) {
            logger.error("[NoteFileSync] 本机分片元数据缺失或损坏，跳过上传: {}", folderName);
            return false;
        }
        if (meta.format > StorageFormat.SUPPORTED_MAX) {
            abortMessage = "本机笔记 " + folderName + " 格式高于本机支持的上限: " + meta.format;
            return false;
        }
        logger.info("[NoteFileSync] 上传分片笔记: {} 分片={}", folderName, meta.shards.size());
        try {
            cloudProvider.createDirectory(folderName);
            for (String shard : meta.shards) {
                Path file = folderPath.resolve(shard + ".md");
                if (!Files.isRegularFile(file)) {
                    logger.error("[NoteFileSync] 本机分片缺失，不能上传半篇正文: {}/{}", folderName, shard);
                    return false;
                }
                if (!uploadFileIfChanged(file, folderName + "/" + shard + ".md", state, force)) {
                    return false;
                }
            }
            try (Stream<Path> files = Files.walk(folderPath)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    String relative = folderPath.relativize(file).toString().replace("\\", "/");
                    if (relative.equals(NoteMeta.FILE_NAME) || relative.equals(ShardManifest.FILE_NAME)) {
                        continue;
                    }
                    // 顶层 .md：分片、残留 note.md、冲突副本都不上传
                    if (!relative.contains("/") && relative.endsWith(".md")) {
                        continue;
                    }
                    if (ShardedNoteStore.isConflictFile(file.getFileName().toString())) {
                        continue;
                    }
                    if (!uploadFileIfChanged(file, folderName + "/" + relative, state, force)) {
                        return false;
                    }
                }
            }
            if (!uploadFileIfChanged(folderPath.resolve(NoteMeta.FILE_NAME),
                    folderName + "/" + NoteMeta.FILE_NAME, state, force)) {
                return false;
            }
            deleteCloudStaleShards(folderName, meta);
            return true;
        } catch (IOException e) {
            logger.error("[NoteFileSync] 上传分片笔记失败: {} - {}", folderName, e.getMessage(), e);
            return false;
        }
    }

    /** 云端清单外的旧分片与 v1 note.md 删掉；冲突副本不动。 */
    private void deleteCloudStaleShards(String folderName, NoteMeta meta) {
        try {
            for (CloudFileInfo info : cloudProvider.listFiles(folderName)) {
                if (info.isDirectory()) {
                    continue;
                }
                String name = info.getName();
                if (!name.endsWith(".md") || ShardedNoteStore.isConflictFile(name)) {
                    continue;
                }
                String base = name.substring(0, name.length() - 3);
                boolean shardLike = base.equals("note") || base.matches("\\d{4}(-\\d+)?");
                if (shardLike && !meta.shards.contains(base)) {
                    if (cloudProvider.delete(folderName + "/" + name)) {
                        logger.info("[NoteFileSync] 已删除云端过期文件: {}/{}", folderName, name);
                    }
                }
            }
        } catch (Exception e) {
            logger.warn("[NoteFileSync] 清理云端旧分片失败: {} - {}", folderName, e.getMessage());
        }
    }

    /** 分片或附件与「已上传/已下载」记录对不上就视为有变化。 */
    private boolean folderHasUnsyncedFiles(Path folderPath, String folderName, SyncUploadState uploadState) {
        NoteMeta meta = readLocalMeta(folderPath);
        if (meta == null) {
            return true;
        }
        try {
            for (String shard : meta.shards) {
                Path file = folderPath.resolve(shard + ".md");
                if (!Files.isRegularFile(file)
                        || !fileMatchesState(file, folderName + "/" + shard + ".md", uploadState)) {
                    return true;
                }
            }
            Path assets = folderPath.resolve("assets");
            if (Files.isDirectory(assets)) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(assets)) {
                    for (Path file : stream) {
                        if (!Files.isRegularFile(file)) {
                            continue;
                        }
                        if (!fileMatchesState(file, folderName + "/assets/" + file.getFileName(), uploadState)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    private boolean fileMatchesState(Path file, String remotePath, SyncUploadState state) throws IOException {
        SyncUploadState.FileState st = state.getFile(remotePath);
        if (st == null) {
            return false;
        }
        long size = Files.size(file);
        long mtime = Files.getLastModifiedTime(file).toMillis();
        if (st.size == size && st.mtime == mtime) {
            return true;
        }
        // 时间戳被碰过但内容没变：刷新记录，下一轮不必再比
        byte[] data = Files.readAllBytes(file);
        String hash = SyncUploadState.sha256(data);
        if (hash.equals(st.hash)) {
            state.recordFile(remotePath, size, mtime, hash);
            return true;
        }
        return false;
    }

    /** 把文件夹里已落盘的文件登记到上传基线（下载完成后调用）。 */
    private void recordFolderState(SyncUploadState state, Path folder) {
        if (folder == null || !Files.isDirectory(folder)) {
            return;
        }
        String folderName = folder.getFileName().toString();
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                if (name.equals(ShardManifest.FILE_NAME) || ShardedNoteStore.isConflictFile(name)) {
                    continue;
                }
                String relative = folder.relativize(file).toString().replace("\\", "/");
                byte[] data = Files.readAllBytes(file);
                state.recordFile(folderName + "/" + relative, data.length,
                        Files.getLastModifiedTime(file).toMillis(), SyncUploadState.sha256(data));
            }
        } catch (IOException e) {
            logger.warn("[NoteFileSync] 记录下载文件状态失败: {} - {}", folderName, e.getMessage());
        }
    }

    /** 按文件上传：大小+修改时间一致直接跳过，否则比内容 hash；只有内容变了才 PUT。 */
    private boolean uploadFileIfChanged(Path file, String remotePath,
            SyncUploadState state, boolean force) throws IOException {
        boolean fileCompare = AppConfig.getInstance().getBoolean(ConfigKeys.SYNC_FILE_COMPARE_ENABLED);
        long size = Files.size(file);
        long mtime = Files.getLastModifiedTime(file).toMillis();
        SyncUploadState.FileState st = fileCompare ? state.getFile(remotePath) : null;
        if (!force && st != null && st.size == size && st.mtime == mtime) {
            return true;
        }
        byte[] data = Files.readAllBytes(file);
        String hash = SyncUploadState.sha256(data);
        if (!force && st != null && hash.equals(st.hash)) {
            state.recordFile(remotePath, size, mtime, hash);
            return true;
        }
        if (!cloudProvider.upload(remotePath, data)) {
            logger.error("[NoteFileSync] 上传失败: {}", remotePath);
            return false;
        }
        if (fileCompare) {
            state.recordFile(remotePath, size, mtime, hash);
        }
        return true;
    }

    /**
     * 分片笔记上传前的冲突判定。
     *
     * 版本更高的一侧先落地；版本相同但分片 hash 与云端记录不一致，说明两端都改过，
     * 先在本机合并再上传，避免整篇互相覆盖。
     *
     * @return true 表示本轮跳过上传（云端更高或已在本机合并）
     */
    private boolean skipShardedUpload(Path folderPath, String folderName,
            SyncUploadState uploadState, SyncMetadata cloudMeta) {
        NoteMeta local = readLocalMeta(folderPath);
        if (local == null) {
            logger.error("[NoteFileSync] 本机分片元数据缺失或损坏，跳过上传: {}", folderName);
            return true;
        }
        try {
            byte[] cloudData = cloudProvider.download(folderName + "/" + NoteMeta.FILE_NAME);
            if (cloudData == null) {
                // 云端还没有分片元数据：可能是不存在，也可能还是 v1 单文件
                byte[] cloudNote = cloudProvider.download(folderName + "/note.md");
                if (cloudNote == null) {
                    return false; // 云端为空，正常上传
                }
                int cloudVersion = parseVersion(new String(cloudNote, StandardCharsets.UTF_8));
                if (cloudVersion > local.version) {
                    logger.warn("[NoteFileSync] 云端 v1 笔记版本更高: {} (本地 v{} < 云端 v{})",
                            folderName, local.version, cloudVersion);
                    return true;
                }
                return false; // 上传会写 _meta.yaml 并清掉云端 note.md
            }
            NoteMeta cloud = NoteMeta.parse(new String(cloudData, StandardCharsets.UTF_8));
            if (cloud.format > StorageFormat.SUPPORTED_MAX) {
                abortMessage = "云端笔记 " + folderName + " 为格式 " + cloud.format
                        + "，高于本机支持的上限 " + StorageFormat.SUPPORTED_MAX + "，请升级客户端后再同步";
                logger.error("[NoteFileSync] {}", abortMessage);
                return true;
            }
            if (cloud.version > local.version) {
                logger.warn("[NoteFileSync] 云端分片版本更高: {} (本地 v{} < 云端 v{})，等待下载合并",
                        folderName, local.version, cloud.version);
                return true;
            }
            if (cloud.version == local.version
                    && shardContentDiverged(folderName, folderPath, local, cloudMeta, uploadState)) {
                logger.warn("[NoteFileSync] 两端各自修改了不同分片: {}，先在本机做块级合并", folderName);
                downloadShardedNote(folderName, folderPath);
                return true;
            }
            return false;
        } catch (Exception e) {
            logger.error("[NoteFileSync] 检查分片上传冲突失败: {} - {}", folderName, e.getMessage());
            return false;
        }
    }

    /**
     * 版本号相同但内容可能不同：用本机上次同步的基线 hash 做三方比较，
     * 区分「只有本机改了」「只有云端改了」「两端都改了」。
     * 只有本机改是正常上传；云端改过（或判断不了）才拉回来合并。
     */
    private boolean shardContentDiverged(String folderName, Path folderPath, NoteMeta local,
            SyncMetadata cloudMeta, SyncUploadState uploadState) {
        if (cloudMeta == null) {
            return false;
        }
        Map<String, SyncMetadata.FileMetadata> files = cloudMeta.getFiles();
        Set<String> names = new LinkedHashSet<>();
        for (String shard : local.shards) {
            names.add(shard + ".md");
        }
        String prefix = folderName + "/";
        for (String path : files.keySet()) {
            if (path.startsWith(prefix)) {
                String name = path.substring(prefix.length());
                if (name.matches("\\d{4}(-\\d+)?.md")) {
                    names.add(name);
                }
            }
        }
        for (String name : names) {
            SyncMetadata.FileMetadata fm = files.get(prefix + name);
            String cloudHash = fm == null ? null : fm.hash;
            String localHash = null;
            try {
                Path file = folderPath.resolve(name);
                if (Files.isRegularFile(file)) {
                    localHash = SyncUploadState.sha256(Files.readAllBytes(file));
                }
            } catch (IOException e) {
                return true;
            }
            String baseHash = null;
            if (uploadState != null) {
                SyncUploadState.FileState st = uploadState.getFile(prefix + name);
                baseHash = st == null ? null : st.hash;
            }
            if (localHash == null) {
                // 本地缺这个分片（云端新增或本机被删），没法只靠上传收场
                return true;
            }
            if (localHash.equals(cloudHash)) {
                continue;
            }
            if (cloudHash == null || cloudHash.isEmpty()) {
                if (baseHash == null) {
                    continue; // 本机新增的分片，云端从没见过
                }
                return true;
            }
            if (cloudHash.equals(baseHash)) {
                continue; // 云端没动过，是本机改的，正常上传
            }
            if (localHash.equals(baseHash)) {
                return true; // 本机没动过，是云端改的，先拉回来
            }
            return true; // 两端都改了（或没有基线可判断），合并
        }
        return false;
    }

    /**
     * 冲突败者落到 {@code <分片>.conflict-<设备名>-<时间>.md}。
     * 这类文件不在分片清单里、也不参与上传，不会被哪一侧的清理逻辑删掉。
     */
    private void writeConflictCopies(Path folder, NoteMeta meta, List<BlockMerge.Conflict> conflicts) {
        if (conflicts == null || conflicts.isEmpty()) {
            return;
        }
        Map<String, String> blockShard = Map.of();
        ShardManifest manifest = ShardManifest.read(folder);
        if (manifest != null) {
            blockShard = manifest.blockShards();
        }
        String device = deviceName();
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        String fallbackShard = meta.shards.isEmpty() ? "note" : meta.shards.get(0);
        int n = 0;
        for (BlockMerge.Conflict conflict : conflicts) {
            n++;
            String shard = conflict.blockId() == null ? "" : blockShard.getOrDefault(conflict.blockId(), "");
            if (shard.isEmpty()) {
                shard = fallbackShard;
            }
            String base = shard + ".conflict-" + device + "-" + stamp + (conflicts.size() > 1 ? "-" + n : "");
            String header = "<!-- 同步冲突副本：块 "
                    + (conflict.blockId() == null || conflict.blockId().isEmpty() ? "整篇" : conflict.blockId())
                    + " 的落败版本，来源设备 " + device + " -->\n\n";
            try {
                writeBytes(folder.resolve(base + ".md"),
                        (header + conflict.text()).getBytes(StandardCharsets.UTF_8));
                logger.info("[NoteFileSync] 已保存冲突副本: {}", base + ".md");
            } catch (IOException e) {
                logger.error("[NoteFileSync] 写冲突副本失败: {} - {}", base, e.getMessage());
            }
        }
    }

    /**
     * 冲突副本用的设备名：配置 sync.device.name 优先，空则取主机名。
     * 文件名里只留字母、数字、汉字与 . _ -，其余替换成下划线。
     */
    private static String deviceName() {
        String name = "";
        try {
            name = AppConfig.getInstance().getString(ConfigKeys.SYNC_DEVICE_NAME);
        } catch (Exception ignored) {
            // 配置未初始化时退回主机名
        }
        name = name == null ? "" : name.strip();
        if (name.isEmpty()) {
            try {
                name = InetAddress.getLocalHost().getHostName();
            } catch (Exception e) {
                name = "";
            }
        }
        name = name == null ? "" : name.strip();
        if (name.isEmpty()) {
            return "device";
        }
        String safe = name.replaceAll("[^A-Za-z0-9\\u4e00-\\u9fa5._-]", "_");
        return safe.isEmpty() ? "device" : safe;
    }

    /** 读本地 _meta.yaml；不存在或读不出来返回 null。 */
    private NoteMeta readLocalMeta(Path folder) {
        Path file = folder.resolve(NoteMeta.FILE_NAME);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return NoteMeta.read(file);
        } catch (IOException e) {
            logger.warn("[NoteFileSync] 读取分片元数据失败: {} - {}", file, e.getMessage());
            return null;
        }
    }

    /** 读云端 _meta.yaml；不存在返回 null。 */
    private NoteMeta downloadCloudNoteMeta(String folderName) {
        try {
            byte[] data = cloudProvider.download(folderName + "/" + NoteMeta.FILE_NAME);
            if (data == null || data.length == 0) {
                return null;
            }
            return NoteMeta.parse(new String(data, StandardCharsets.UTF_8));
        } catch (Exception e) {
            logger.warn("[NoteFileSync] 下载云端分片元数据失败: {} - {}", folderName, e.getMessage());
            return null;
        }
    }

    private void writeBytes(Path target, byte[] data) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent, target.getFileName().toString(), ".tmp");
        try {
            Files.write(tmp, data);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** 本轮有多少篇云端分片笔记因为本机还是 v1 而没处理，汇总提示一次。 */
    private void warnMigrationHints() {
        int hints = migrationHints.get();
        if (hints > 0) {
            logger.warn("[NoteFileSync] 云端有 {} 篇分片笔记未处理：本机对应笔记还是 v1 单文件格式，请先执行存储迁移", hints);
        }
    }

    /**
     * 更新同步元数据（上传后）
     */
    private void updateSyncMetadata(SyncMetadata syncMeta, Path folderPath) {
        String folderName = folderPath.getFileName().toString();
        if (ShardedNoteStore.isSharded(folderPath)) {
            updateShardedSyncMetadata(syncMeta, folderPath, folderName);
            return;
        }
        try {
            String relativePath = fileStorage.getNotesDir().relativize(folderPath).toString().replace("\\", "/");
            Path noteFile = folderPath.resolve("note.md");

            if (Files.exists(noteFile)) {
                long modified = Files.getLastModifiedTime(noteFile).toMillis();
                long size = Files.size(noteFile);
                
                // 读取 version（从 note.md front matter）
                int version = parseVersionFromFile(noteFile);
                
                syncMeta.updateFileWithVersion(relativePath, modified, size, version);
            }
        } catch (IOException e) {
            // ignore
        }
    }

    /**
     * 分片笔记的元数据记录：入口是 _meta.yaml（版本 + hash + 时间），
     * 每个分片各记一条 hash，供「版本相同但内容分歧」的判定使用。
     */
    private void updateShardedSyncMetadata(SyncMetadata syncMeta, Path folderPath, String folderName) {
        try {
            Path metaFile = folderPath.resolve(NoteMeta.FILE_NAME);
            NoteMeta meta = NoteMeta.read(metaFile);
            syncMeta.getFiles().remove(folderName);
            Set<String> keep = new HashSet<>();
            Path shardDir = folderPath;
            recordShardedFile(syncMeta, metaFile, folderName + "/" + NoteMeta.FILE_NAME, keep, meta.version);
            for (String shard : meta.shards) {
                Path file = shardDir.resolve(shard + ".md");
                if (Files.isRegularFile(file)) {
                    recordShardedFile(syncMeta, file, folderName + "/" + shard + ".md", keep, meta.version);
                }
            }
            List<String> stale = new ArrayList<>();
            for (String key : syncMeta.getFiles().keySet()) {
                if (key.startsWith(folderName + "/") && key.endsWith(".md") && !keep.contains(key)) {
                    stale.add(key);
                }
            }
            for (String key : stale) {
                syncMeta.getFiles().remove(key);
            }
        } catch (IOException e) {
            logger.warn("[NoteFileSync] 记录分片同步元数据失败: {} - {}", folderName, e.getMessage());
        }
    }

    private void recordShardedFile(SyncMetadata syncMeta, Path file, String key,
            Set<String> keep, int version) throws IOException {
        keep.add(key);
        byte[] data = Files.readAllBytes(file);
        SyncMetadata.FileMetadata fm = syncMeta.getFiles().computeIfAbsent(key, k -> new SyncMetadata.FileMetadata());
        fm.path = key;
        fm.lastModified = Files.getLastModifiedTime(file).toMillis();
        fm.size = data.length;
        fm.hash = SyncUploadState.sha256(data);
        fm.version = version;
        fm.cloudModified = fm.lastModified;
    }

    /**
     * 从 note.md 文件读取 version
     */
    private int parseVersionFromFile(Path noteFile) {
        try {
            String content = Files.readString(noteFile, StandardCharsets.UTF_8);
            return parseVersion(content);
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 更新同步元数据（下载后）
     * 必须记录本地文件的实际修改时间和大小，以便下次上传时正确比较
     */
    private void updateSyncMetadataFromCloud(SyncMetadata syncMeta, String folderName, CloudFileInfo cloudFolder) {
        try {
            Path localFolder = fileStorage.getNotesDir().resolve(folderName);
            if (ShardedNoteStore.isSharded(localFolder)) {
                updateShardedSyncMetadata(syncMeta, localFolder, folderName);
                return;
            }
            Path noteFile = localFolder.resolve("note.md");
            
            if (Files.exists(noteFile)) {
                // 读取本地文件的实际修改时间和大小
                long localModified = Files.getLastModifiedTime(noteFile).toMillis();
                long localSize = Files.size(noteFile);
                
                // 读取 version
                int version = parseVersionFromFile(noteFile);

                // 更新元数据（包含版本号）
                SyncMetadata.FileMetadata fm = syncMeta.getFiles().computeIfAbsent(folderName, k -> new SyncMetadata.FileMetadata());
                fm.path = folderName;
                fm.lastModified = localModified;
                fm.size = localSize;
                fm.version = version;
                fm.cloudModified = localModified; // 下载后本地时间即为云端时间

                logger.info("[NoteFileSync] 已记录同步信息: " + folderName + 
                    " (大小: " + localSize + ", 版本: v" + version + ")");
            }
        } catch (IOException e) {
            logger.error("[NoteFileSync] 更新元数据失败: " + folderName + " - " + e.getMessage());
        }
    }

    /**
     * 上传 .sync_meta.json 到云端
     */
    private boolean uploadSyncMetaToCloud(SyncMetadata syncMeta, SyncUploadState state, boolean cloudHasMeta) {
        try {
            byte[] data = syncMeta.toJson().getBytes(StandardCharsets.UTF_8);
            String hash = SyncUploadState.sha256(data);
            boolean skip = AppConfig.getInstance().getBoolean(ConfigKeys.SYNC_META_SKIP_UNCHANGED)
                    && cloudHasMeta
                    && hash.equals(state.getMetaHash());
            if (skip) {
                logger.debug("[NoteFileSync] .sync_meta.json 无变化，跳过上传");
                return true;
            }
            if (cloudProvider.upload(SyncMetadata.META_FILE_NAME, data)) {
                state.setMetaHash(hash);
                logger.info("[NoteFileSync] 已上传 .sync_meta.json 到云端 (" + data.length + " bytes)");
                return true;
            }
            logger.error("[NoteFileSync] 上传 .sync_meta.json 失败（upload 返回 false）");
            return false;
        } catch (Exception e) {
            logger.error("[NoteFileSync] 上传 .sync_meta.json 失败: " + e.getMessage());
            return false;
        }
    }

    /**
     * 从云端下载 .sync_meta.json
     * @return 云端的元数据，如果不存在或失败返回 null
     */
    private SyncMetadata downloadCloudMeta() {
        try {
            byte[] data = cloudProvider.download(".sync_meta.json");
            if (data == null || data.length == 0) {
                logger.info("[NoteFileSync] 云端没有 .sync_meta.json，将使用传统方式检查");
                return null;
            }
            String json = new String(data, StandardCharsets.UTF_8);
            SyncMetadata cloudMeta = SyncMetadata.parseFromJson(json);
            if (cloudMeta != null) {
                logger.info("[NoteFileSync] 已下载云端 .sync_meta.json (" + data.length + " bytes, " + cloudMeta.getFiles().size() + " 个文件记录)");
            }
            return cloudMeta;
        } catch (Exception e) {
            logger.error("[NoteFileSync] 下载云端 .sync_meta.json 失败: " + e.getMessage());
            return null;
        }
    }

    /**
     * 兼容旧 key--uuid 的元数据：将 key--uuid 归并为 key
     */
    private boolean normalizeSyncMeta(SyncMetadata meta) {
        Map<String, SyncMetadata.FileMetadata> files = meta.getFiles();
        Map<String, SyncMetadata.FileMetadata> normalized = new HashMap<>();
        boolean changed = false;

        for (Map.Entry<String, SyncMetadata.FileMetadata> e : files.entrySet()) {
            String key = e.getKey();
            SyncMetadata.FileMetadata fm = e.getValue();

            // 纯 key 已是新格式
            if (!key.contains("--")) {
                normalized.merge(key, fm, this::mergeMeta);
                continue;
            }

            // 旧格式 key--uuid，截断为 key
            String pureKey = key.substring(0, key.indexOf("--"));
            normalized.merge(pureKey, fm, this::mergeMeta);
            changed = true;
        }

        if (changed) {
            files.clear();
            files.putAll(normalized);
            logger.info("[NoteFileSync] 已规范化同步元数据 key (去除 --uuid)，条目数: " + files.size());
        }
        return changed;
    }

    /**
     * 合并元数据时，选择较新的 cloudModified/lastModified，size 取较大
     */
    private SyncMetadata.FileMetadata mergeMeta(SyncMetadata.FileMetadata a, SyncMetadata.FileMetadata b) {
        SyncMetadata.FileMetadata r = new SyncMetadata.FileMetadata();
        r.path = a.path != null ? a.path : b.path;
        r.lastModified = Math.max(a.lastModified, b.lastModified);
        r.cloudModified = Math.max(a.cloudModified, b.cloudModified);
        r.size = Math.max(a.size, b.size);
        r.hash = (a.hash != null && !a.hash.isEmpty()) ? a.hash : b.hash;
        return r;
    }

    public boolean isEnabled() {
        return cloudProvider.isEnabled();
    }
}

