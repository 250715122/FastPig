package com.gt.kb.shard;

import com.gt.NoteDto;
import com.gt.kb.chunk.ChunkProfile;
import com.gt.kb.chunk.DefaultChunker;
import com.gt.kb.id.BlockIdAssigner;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.storage.NoteFileStorage;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 把 v1 单文件笔记（{@code note.md}）迁移成分片目录（{@code _meta.yaml} + 分片）。
 *
 * 迁移只搬动字节：front matter 转元数据，正文按块边界切进分片，拼接回去必须与迁移前逐字一致。
 * 每篇写完先校验「块 ID 集合 + 每块正文 hash + 整篇正文」三件事，任何一项不符就撤回该篇、
 * 保留原 {@code note.md}，绝不让半迁移的目录留在磁盘上。{@code _kb/format.yaml} 最后写，
 * 且只在全量迁移且零失败时写；带 {@code --only} 的部分迁移不翻转整库标记。
 *
 * 用法：
 *   StorageMigrationV2                      迁移全部，先自动备份 notes
 *   StorageMigrationV2 --dry-run            只报告分片规划，不落任何文件
 *   StorageMigrationV2 --only key1,key2     只迁移指定笔记（不写 format.yaml）
 *   StorageMigrationV2 --notes <dir>        指定笔记目录
 *   StorageMigrationV2 --allow-unsynced     跳过「本地有未同步修改」检查
 *   StorageMigrationV2 --check-cloud        联网确认云端没有比本地更新的数据（只读）
 *   StorageMigrationV2 --no-assign-ids      无 ID 的块直接报错，不自动补 ID
 *   StorageMigrationV2 --rollback <备份目录> 用备份还原，并移除 format.yaml
 *
 * 迁移前默认给缺 ID / 重复 ID 的块补 ID：只增删 ID 注释行，正文逐字不变，且随整棵 notes
 * 一起先备份；补过 ID 的笔记块身份会变，迁移后需要重建索引。正文里的换行符（含 CRLF）
 * 原样保留在分片里。迁移时关闭 FastPig，并先让同步把本地改动传完。
 * 生产环境执行迁移属于数据操作，需要先备份、dry-run 并人工确认。
 */
public final class StorageMigrationV2 {

    private static final DateTimeFormatter BACKUP_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmm");
    private static final Pattern SHARD_FILE = Pattern.compile("^\\d{4}(?:-\\d+)?\\.md$");
    private static final long MTIME_TOLERANCE_MS = 2000L;

    public static final String STATUS_MIGRATED = "migrated";
    public static final String STATUS_DRY_RUN = "dry-run";
    public static final String STATUS_SKIP_V2 = "skip-v2";
    public static final String STATUS_SKIP_ENCRYPTED = "skip-encrypted";
    public static final String STATUS_SKIP_FILTER = "skip-filter";
    public static final String STATUS_FAILED = "failed";

    private StorageMigrationV2() {
    }

    public static final class Options {
        public boolean dryRun;
        public boolean allowUnsynced;
        public boolean checkCloud;
        /** 无 ID / 重复 ID 的块自动补 ID（只增删 ID 注释行）；关掉后这类笔记直接失败。 */
        public boolean assignIds = true;
        public Set<String> only = Set.of();
        public PrintStream out = System.out;
    }

    /** 单篇结果。maxShardBytes 是规划/写入后最大分片的 UTF-8 字节数。 */
    public record NoteResult(String key, String policy, int shards, long maxShardBytes, int blocks,
                             long millis, String status, String detail) {
    }

    public record Summary(int scanned, int alreadyV2, int encrypted, int filtered, int migrated,
                          int failed, int idsAssigned, Path backupDir, boolean formatWritten,
                          boolean blocked, List<String> problems, List<NoteResult> notes) {
    }

    public static void main(String[] args) {
        int code;
        try {
            code = runCli(args);
        } catch (Exception e) {
            System.err.println("迁移失败: " + e.getMessage());
            code = 1;
        }
        System.exit(code);
    }

    private static int runCli(String[] args) throws IOException {
        Options options = new Options();
        Path notesDir = Paths.get(System.getProperty("user.dir"), "notes");
        Path rollbackDir = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--dry-run" -> options.dryRun = true;
                case "--allow-unsynced" -> options.allowUnsynced = true;
                case "--check-cloud" -> options.checkCloud = true;
                case "--no-assign-ids" -> options.assignIds = false;
                case "--notes" -> notesDir = Paths.get(requireValue(args, ++i, "--notes"));
                case "--only" -> options.only = parseOnly(requireValue(args, ++i, "--only"));
                case "--rollback" -> rollbackDir = Paths.get(requireValue(args, ++i, "--rollback"));
                case "--help", "-h" -> {
                    printUsage();
                    return 0;
                }
                default -> {
                    System.err.println("未知参数: " + args[i]);
                    printUsage();
                    return 2;
                }
            }
        }

        if (rollbackDir != null) {
            return rollback(notesDir, rollbackDir, options.out) ? 0 : 1;
        }
        Summary summary = run(notesDir, options);
        return exitCode(summary);
    }

    public static int exitCode(Summary summary) {
        if (summary.blocked()) {
            return 1;
        }
        return summary.failed() > 0 ? 3 : 0;
    }

    private static void printUsage() {
        System.out.println("用法: java -cp FastPig.jar com.gt.kb.shard.StorageMigrationV2"
                + " [--dry-run] [--only key1,key2] [--notes <dir>] [--allow-unsynced]"
                + " [--check-cloud] [--no-assign-ids] [--rollback <备份目录>]");
    }

    private static String requireValue(String[] args, int index, String name) {
        if (index >= args.length) {
            throw new IllegalArgumentException(name + " 缺少参数值");
        }
        return args[index];
    }

    private static Set<String> parseOnly(String raw) {
        Set<String> out = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String key = part.strip();
            if (!key.isEmpty()) {
                out.add(key);
            }
        }
        return out;
    }

    // ==================== 迁移 ====================

    public static Summary run(Path notesDir, Options options) {
        PrintStream out = options.out;
        List<String> problems = new ArrayList<>();
        List<NoteResult> results = new ArrayList<>();

        if (!Files.isDirectory(notesDir)) {
            problems.add("笔记目录不存在: " + notesDir);
            return blockedSummary(0, 0, 0, 0, problems, results, options);
        }
        Path baseDir = notesDir.toAbsolutePath().normalize().getParent();
        NoteFileStorage storage;
        try {
            storage = new NoteFileStorage(baseDir.toString());
        } catch (RuntimeException e) {
            problems.add("无法初始化笔记存储: " + e.getMessage());
            return blockedSummary(0, 0, 0, 0, problems, results, options);
        }
        if (!storage.getNotesDir().toAbsolutePath().normalize().equals(notesDir.toAbsolutePath().normalize())) {
            problems.add("笔记目录必须名为 notes: " + notesDir);
            return blockedSummary(0, 0, 0, 0, problems, results, options);
        }

        List<Path> folders = listFolders(notesDir);
        List<Target> targets = new ArrayList<>();
        int scanned = 0;
        int alreadyV2 = 0;
        int encrypted = 0;
        int filtered = 0;
        for (Path folder : folders) {
            String folderName = folder.getFileName().toString();
            if (ShardedNoteStore.isSharded(folder)) {
                scanned++;
                alreadyV2++;
                continue;
            }
            Path noteFile = folder.resolve(ShardedNoteStore.NOTE_FILE_NAME);
            if (!Files.isRegularFile(noteFile)) {
                continue;
            }
            scanned++;
            NoteDto note;
            String rawContent;
            try {
                rawContent = Files.readString(noteFile, StandardCharsets.UTF_8);
                note = storage.loadFromFile(folder);
            } catch (IOException e) {
                results.add(new NoteResult(folderName, "-", 0, 0, 0, 0, STATUS_FAILED,
                        "读取 note.md 失败: " + e.getMessage()));
                continue;
            }
            if (note == null) {
                results.add(new NoteResult(folderName, "-", 0, 0, 0, 0, STATUS_FAILED, "解析 note.md 失败"));
                continue;
            }
            String key = note.key == null || note.key.isBlank() ? folderName : note.key;
            if (note.encrypted) {
                encrypted++;
                results.add(new NoteResult(key, "-", 0, 0, 0, 0, STATUS_SKIP_ENCRYPTED, "加密笔记保持 v1"));
                continue;
            }
            if (!options.only.isEmpty() && !matchesOnly(options.only, key, folderName)) {
                filtered++;
                results.add(new NoteResult(key, "-", 0, 0, 0, 0, STATUS_SKIP_FILTER, "不在 --only 列表"));
                continue;
            }
            targets.add(new Target(folder, folderName, key, note, rawContent));
        }

        List<String> blockers = new ArrayList<>();
        checkUnsynced(notesDir, targets, options.allowUnsynced, blockers, out);
        if (options.checkCloud) {
            checkCloud(notesDir, blockers, out);
        }
        if (!blockers.isEmpty()) {
            problems.addAll(blockers);
            return blockedSummary(scanned, alreadyV2, encrypted, filtered, problems, results, options);
        }

        List<Convertible> convertible = new ArrayList<>();
        Set<String> usedIds = collectUsedIds(targets);
        int idsAssigned = 0;
        for (Target target : targets) {
            String rawBody = rawBody(target);
            if (rawBody == null) {
                results.add(fail(target.key(), "note.md 缺少 front matter，无法确定 id/key"));
                continue;
            }
            List<KnowledgeBlock> blocks = blocksOf(target, rawBody);
            String idProblem = checkBlockIds(blocks);
            int assignedNow = 0;
            if (idProblem != null && options.assignIds) {
                BlockIdAssigner.Result assigned = assignMissingIds(target, rawBody, blocks, usedIds);
                if (assigned != null) {
                    rawBody = assigned.body();
                    assignedNow = assigned.assigned() + assigned.reassigned();
                    blocks = blocksOf(target, rawBody);
                    idProblem = checkBlockIds(blocks);
                }
            }
            if (idProblem != null) {
                results.add(fail(target.key(), idProblem));
                continue;
            }
            for (KnowledgeBlock block : blocks) {
                if (BlockIdCodec.isValidId(block.id())) {
                    usedIds.add(block.id());
                }
            }
            idsAssigned += assignedNow;
            convertible.add(new Convertible(target, rawBody, assignedNow));
        }

        Path backupDir = null;
        if (!options.dryRun && !convertible.isEmpty()) {
            try {
                backupDir = backup(notesDir);
                out.println("已备份 notes → " + backupDir);
            } catch (IOException e) {
                problems.add("备份失败，迁移中止: " + e.getMessage());
                return blockedSummary(scanned, alreadyV2, encrypted, filtered, problems, results, options);
            }
        }

        int migrated = 0;
        int failed = countFailed(results);
        for (Convertible item : convertible) {
            NoteResult result = options.dryRun ? planOnly(item) : convert(item);
            results.add(result);
            if (STATUS_MIGRATED.equals(result.status())) {
                migrated++;
            } else if (STATUS_FAILED.equals(result.status())) {
                failed++;
            }
        }

        boolean formatWritten = false;
        if (!options.dryRun && failed == 0 && options.only.isEmpty() && migrated > 0) {
            try {
                StorageFormat.writeV2(notesDir);
                formatWritten = true;
                out.println("已写 " + StorageFormat.formatFile(notesDir));
            } catch (IOException e) {
                failed++;
                problems.add("写 format.yaml 失败: " + e.getMessage());
            }
        }

        if (!options.dryRun && failed == 0 && options.only.isEmpty() && migrated == 0
                && alreadyV2 == 0 && encrypted == 0 && scanned == 0) {
            problems.add("没有可迁移的笔记");
        }

        Summary summary = new Summary(scanned, alreadyV2, encrypted, filtered, migrated, failed,
                idsAssigned, backupDir, formatWritten, false, problems, results);
        printReport(summary, options);
        return summary;
    }

    private record Target(Path folder, String folderName, String key, NoteDto note, String rawContent) {
    }

    private record Convertible(Target target, String rawBody, int idsAssigned) {
    }

    private static NoteResult fail(String key, String detail) {
        return new NoteResult(key, "-", 0, 0, 0, 0, STATUS_FAILED, detail);
    }

    private static int countFailed(List<NoteResult> results) {
        int n = 0;
        for (NoteResult r : results) {
            if (STATUS_FAILED.equals(r.status())) {
                n++;
            }
        }
        return n;
    }

    private static boolean matchesOnly(Set<String> only, String key, String folderName) {
        return only.contains(key) || only.contains(folderName);
    }

    /** front matter 之后的原始正文；没有 front matter 时返回 null（无 id 可迁）。 */
    private static String rawBody(Target target) {
        int offset = NoteFileStorage.bodyOffset(target.rawContent());
        if (offset <= 0) {
            return null;
        }
        return target.rawContent().substring(offset);
    }

    /**
     * 阶段 1 的前置检查：每个知识块都必须已有合法且不重复的 {@code ku_} ID。
     * 无 ID 的块由切分器给 {@code tmp_} 临时 ID，直接迁移会把这些块的身份丢掉。
     */
    private static String checkBlockIds(List<KnowledgeBlock> blocks) {
        Set<String> seen = new LinkedHashSet<>();
        for (KnowledgeBlock block : blocks) {
            if (!BlockIdCodec.isValidId(block.id())) {
                return "存在无 ID 的知识块（行 " + block.startLine() + "），自动补 ID 未生效，请先手工补 ID";
            }
            if (!seen.add(block.id())) {
                return "块 ID 重复: " + block.id();
            }
        }
        return null;
    }

    private static List<KnowledgeBlock> blocksOf(Target target, String body) {
        NoteDto note = target.note();
        return new DefaultChunker().chunk(target.key(), note.desc, body,
                ChunkProfile.forNote(note.noteType, note.layer));
    }

    /** 全库已用块 ID：补 ID 时避开别的笔记，免得跨笔记撞车。 */
    private static Set<String> collectUsedIds(List<Target> targets) {
        Set<String> ids = new java.util.HashSet<>();
        for (Target target : targets) {
            String body = rawBody(target);
            if (body == null) {
                continue;
            }
            for (KnowledgeBlock block : blocksOf(target, body)) {
                if (BlockIdCodec.isValidId(block.id())) {
                    ids.add(block.id());
                }
            }
        }
        return ids;
    }

    /**
     * 给缺 ID / 重复 ID 的块补 ID。只增删 ID 注释行，正文逐字不变；自检不通过就返回 null。
     * 结果只用于本次迁移，不单独改写 note.md（整棵 notes 已先备份）。
     */
    private static BlockIdAssigner.Result assignMissingIds(Target target, String body,
                                                           List<KnowledgeBlock> blocks,
                                                           Set<String> usedIds) {
        Set<String> own = new java.util.HashSet<>();
        for (KnowledgeBlock block : blocks) {
            if (BlockIdCodec.isValidId(block.id())) {
                own.add(block.id());
            }
        }
        NoteDto note = target.note();
        try {
            BlockIdAssigner.Result result = BlockIdAssigner.assign(target.key(), note.desc, body,
                    ChunkProfile.forNote(note.noteType, note.layer),
                    id -> usedIds.contains(id) && !own.contains(id));
            if (!result.changed() || !BlockIdAssigner.preservesText(body, result.body())) {
                return null;
            }
            return result;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** dry-run：只做分片规划，报告分片数与最大分片，不写盘。 */
    private static NoteResult planOnly(Convertible item) {
        long start = System.nanoTime();
        Target target = item.target();
        ShardPlanner.Plan plan;
        try {
            plan = plan(target, item.rawBody());
            for (ShardPlanner.PlannedShard shard : plan.shards()) {
                validateShardName(shard.name());
            }
        } catch (RuntimeException e) {
            return fail(target.key(), "规划失败: " + e.getMessage());
        }
        return result(target, plan, start, STATUS_DRY_RUN, item.idsAssigned() > 0
                ? "dry-run，将补 " + item.idsAssigned() + " 个块 ID；未写盘"
                : "dry-run，未写盘");
    }

    private static NoteResult convert(Convertible item) {
        long start = System.nanoTime();
        Target target = item.target();
        Path folder = target.folder();
        String rawBody = item.rawBody();
        List<String> before;
        try {
            before = blockHashes(target, rawBody);
        } catch (RuntimeException e) {
            return fail(target.key(), e.getMessage());
        }

        ShardPlanner.Plan plan;
        List<String> written = new ArrayList<>();
        try {
            plan = plan(target, rawBody);
            for (ShardPlanner.PlannedShard shard : plan.shards()) {
                validateShardName(shard.name());
                ShardFiles.atomicWrite(folder.resolve(shard.name() + ".md"), shard.text());
                written.add(shard.name());
            }
            writeManifest(target, plan);
            writeMeta(target, plan);
        } catch (IOException | RuntimeException e) {
            rollbackNote(folder, written, target.rawContent());
            return fail(target.key(), "写入分片失败，已撤回该篇: " + e.getMessage());
        }

        String problem = validate(target, rawBody, before);
        if (problem != null) {
            rollbackNote(folder, written, target.rawContent());
            return fail(target.key(), "校验不一致，已撤回该篇: " + problem);
        }

        // 校验通过才删 note.md；失败路径上原文件一动没动
        try {
            Files.deleteIfExists(folder.resolve(ShardedNoteStore.NOTE_FILE_NAME));
        } catch (IOException e) {
            rollbackNote(folder, written, target.rawContent());
            return fail(target.key(), "删除 note.md 失败，已撤回该篇: " + e.getMessage());
        }
        return result(target, plan, start, STATUS_MIGRATED, item.idsAssigned() > 0
                ? "已迁移，补了 " + item.idsAssigned() + " 个块 ID"
                : "已迁移");
    }

    private static ShardPlanner.Plan plan(Target target, String rawBody) {
        NoteDto note = target.note();
        ShardPolicy policy = ShardPolicy.forNote(note.noteType, note.layer);
        int maxKb = policy == ShardPolicy.YEAR
                ? com.gt.AppConfig.getInstance().getInt(com.gt.config.ConfigKeys.KB_SHARD_LOG_MAX_KB)
                : com.gt.AppConfig.getInstance().getInt(com.gt.config.ConfigKeys.KB_SHARD_MAX_KB);
        int maxBlocks = com.gt.AppConfig.getInstance().getInt(com.gt.config.ConfigKeys.KB_SHARD_MAX_BLOCKS);
        return ShardPlanner.plan(target.key(), note.desc, note.noteType, note.layer, rawBody,
                policy, List.of(), Map.of(), Math.max(8, maxKb) * 1024, maxBlocks);
    }

    private static void writeManifest(Target target, ShardPlanner.Plan plan) throws IOException {
        Path folder = target.folder();
        ShardManifest manifest = new ShardManifest();
        manifest.metaVersion = target.note().version;
        for (ShardPlanner.PlannedShard shard : plan.shards()) {
            Path file = folder.resolve(shard.name() + ".md");
            ShardManifest.ShardInfo info = new ShardManifest.ShardInfo();
            info.hash = ShardFiles.sha256(shard.text());
            info.size = ShardFiles.utf8Length(shard.text());
            info.mtime = Files.getLastModifiedTime(file).toMillis();
            manifest.shards.put(shard.name(), info);
        }
        for (ShardPlanner.Placement p : plan.blocks()) {
            ShardManifest.BlockInfo info = new ShardManifest.BlockInfo();
            info.shard = p.shard();
            info.start = p.shardStart();
            info.end = p.shardEnd();
            info.bodyStart = p.bodyStart();
            info.bodyEnd = p.bodyEnd();
            info.hash = p.hash();
            manifest.blocks.put(p.blockId(), info);
        }
        manifest.write(folder);
    }

    private static void writeMeta(Target target, ShardPlanner.Plan plan) throws IOException {
        NoteDto note = target.note();
        ShardPolicy policy = ShardPolicy.forNote(note.noteType, note.layer);
        note.shardPolicy = policy.value;
        NoteMeta meta = NoteMeta.from(note);
        meta.shardPolicy = policy;
        meta.shards = new ArrayList<>();
        for (ShardPlanner.PlannedShard shard : plan.shards()) {
            meta.shards.add(shard.name());
        }
        meta.preamble = plan.preamble();
        meta.deletedBlocks = new ArrayList<>();
        meta.write(target.folder().resolve(NoteMeta.FILE_NAME));
    }

    private static NoteResult result(Target target, ShardPlanner.Plan plan, long startNanos,
                                     String status, String detail) {
        long max = 0;
        for (ShardPlanner.PlannedShard shard : plan.shards()) {
            max = Math.max(max, ShardFiles.utf8Length(shard.text()));
        }
        ShardPolicy policy = ShardPolicy.forNote(target.note().noteType, target.note().layer);
        return new NoteResult(target.key(), policy.value, plan.shards().size(), max,
                plan.blocks().size(), (System.nanoTime() - startNanos) / 1_000_000L, status, detail);
    }

    /** 迁移自检：整篇正文逐字一致 + 块 ID 集合与每块正文 hash 完全一致。 */
    private static String validate(Target target, String rawBody, List<String> before) {
        NoteDto restored;
        String afterBody;
        try {
            ShardedNoteStore store = new ShardedNoteStore(target.folder());
            restored = store.load(target.folder());
            afterBody = restored.bodyMd;
        } catch (IOException e) {
            return "重新读回失败: " + e.getMessage();
        }
        if (!rawBody.equals(afterBody)) {
            return "整篇正文与迁移前不一致";
        }
        List<String> after;
        try {
            after = blockHashes(target, afterBody);
        } catch (RuntimeException e) {
            return e.getMessage();
        }
        if (!before.equals(after)) {
            return "块 ID/hash 集合变化（迁移前 " + before.size() + " 项，迁移后 " + after.size() + " 项）";
        }
        return null;
    }

    /** 块 ID → 正文 hash，按 ID 排序；同一篇里 ID 重复直接报错。 */
    private static List<String> blockHashes(Target target, String body) {
        List<KnowledgeBlock> blocks = blocksOf(target, body);
        Map<String, String> map = new TreeMap<>();
        for (KnowledgeBlock block : blocks) {
            if (map.put(block.id(), block.contentHash()) != null) {
                throw new IllegalStateException("块 ID 重复: " + block.id());
            }
        }
        List<String> out = new ArrayList<>(map.size());
        for (Map.Entry<String, String> e : map.entrySet()) {
            out.add(e.getKey() + "=" + e.getValue());
        }
        return out;
    }

    /** 撤回一篇：删掉本次写的分片/元数据，保留（或恢复）原 note.md。 */
    private static void rollbackNote(Path folder, List<String> shards, String rawContent) {
        for (String name : shards) {
            try {
                Files.deleteIfExists(folder.resolve(name + ".md"));
            } catch (IOException ignored) {
                // 尽力而为；备份目录还在，最坏情况手工还原
            }
        }
        try {
            Files.deleteIfExists(folder.resolve(NoteMeta.FILE_NAME));
            Files.deleteIfExists(folder.resolve(ShardManifest.FILE_NAME));
        } catch (IOException ignored) {
        }
        try {
            ShardFiles.atomicWrite(folder.resolve(ShardedNoteStore.NOTE_FILE_NAME), rawContent);
        } catch (IOException e) {
            System.err.println("恢复 note.md 失败，请从备份还原: " + folder + " - " + e.getMessage());
        }
    }

    private static Summary blockedSummary(int scanned, int alreadyV2, int encrypted, int filtered,
                                          List<String> problems, List<NoteResult> results,
                                          Options options) {
        Summary summary = new Summary(scanned, alreadyV2, encrypted, filtered, 0, 0, 0, null, false,
                true, problems, results);
        printReport(summary, options);
        return summary;
    }

    private static void validateShardName(String name) {
        if (name == null || !SHARD_FILE.matcher(name + ".md").matches()) {
            throw new IllegalStateException("非法分片名: " + name);
        }
    }

    // ==================== 前置检查 ====================

    /**
     * 本地有未同步修改时拒绝迁移：迁移会把 note.md 拆成一批新文件，
     * 如果云端还停在旧版而本地同步状态又没结算，下一次同步会把两种格式混着推。
     */
    private static void checkUnsynced(Path notesDir, List<Target> targets, boolean allow,
                                      List<String> blockers, PrintStream out) {
        if (allow || targets.isEmpty()) {
            return;
        }
        Path metaFile = notesDir.resolve(com.gt.sync.SyncMetadata.META_FILE_NAME);
        if (!Files.isRegularFile(metaFile)) {
            out.println("提示: 没有 .sync_meta.json，跳过「本地未同步修改」检查");
            return;
        }
        com.gt.sync.SyncMetadata syncMeta = com.gt.sync.SyncMetadata.load(notesDir);
        for (Target target : targets) {
            Path noteFile = target.folder().resolve(ShardedNoteStore.NOTE_FILE_NAME);
            com.gt.sync.SyncMetadata.FileMetadata fm = syncMeta.getFiles().get(target.folderName());
            if (fm == null) {
                blockers.add(target.key() + ": 从未同步过（云端还没有这篇笔记的基线）");
                continue;
            }
            try {
                long mtime = Files.getLastModifiedTime(noteFile).toMillis();
                long size = Files.size(noteFile);
                if (Math.abs(mtime - fm.lastModified) > MTIME_TOLERANCE_MS || size != fm.size) {
                    blockers.add(target.key() + ": 本地有未同步修改");
                }
            } catch (IOException e) {
                blockers.add(target.key() + ": 读取 note.md 状态失败: " + e.getMessage());
            }
        }
        if (!blockers.isEmpty()) {
            blockers.add(0, "迁移前请先启动 FastPig 完成一次云同步（或加 --allow-unsynced 明确跳过）");
        }
    }

    /** 只读检查云端 .sync_meta.json：云端更晚说明另一台设备有更新，必须先拉到本地。 */
    private static void checkCloud(Path notesDir, List<String> blockers, PrintStream out) {
        try {
            com.gt.cloud.CloudStorageProvider provider = com.gt.cloud.CloudStorageFactory.getProvider();
            if (!provider.isEnabled()) {
                out.println("提示: 云存储未启用，跳过云端更新检查");
                return;
            }
            byte[] data = provider.download(com.gt.sync.SyncMetadata.META_FILE_NAME);
            if (data == null || data.length == 0) {
                out.println("提示: 云端没有 .sync_meta.json，跳过云端更新检查");
                return;
            }
            com.gt.sync.SyncMetadata cloudMeta = com.gt.sync.SyncMetadata.parseFromJson(
                    new String(data, StandardCharsets.UTF_8));
            if (cloudMeta == null) {
                blockers.add("云端 .sync_meta.json 无法解析");
                return;
            }
            long local = com.gt.sync.SyncMetadata.load(notesDir).getLastSyncTime();
            if (cloudMeta.getLastSyncTime() > local + MTIME_TOLERANCE_MS) {
                blockers.add("云端有比本地更新的数据（云端同步时间更晚），请先同步到本地再迁移");
            }
        } catch (RuntimeException e) {
            blockers.add("云端更新检查失败: " + e.getMessage());
        }
    }

    // ==================== 备份 / 回退 ====================

    private static Path backup(Path notesDir) throws IOException {
        Path parent = notesDir.toAbsolutePath().normalize().getParent();
        String stamp = BACKUP_STAMP.format(LocalDateTime.now());
        Path target = parent.resolve("notes_backup_v1_" + stamp);
        int seq = 2;
        while (Files.exists(target)) {
            target = parent.resolve("notes_backup_v1_" + stamp + "-" + seq++);
        }
        copyTree(notesDir, target);
        return target;
    }

    /**
     * 回退：备份里的笔记目录覆盖回 notes，并删掉迁移新增的 _meta.yaml/分片/manifest。
     * 迁移之后新建的笔记目录没有出现在备份里，保持不动；format.yaml 直接移除。
     */
    public static boolean rollback(Path notesDir, Path backupDir, PrintStream out) {
        if (!Files.isDirectory(backupDir)) {
            out.println("备份目录不存在: " + backupDir);
            return false;
        }
        if (backupDir.toAbsolutePath().normalize().equals(notesDir.toAbsolutePath().normalize())) {
            out.println("备份目录不能是 current notes 目录本身");
            return false;
        }
        int restored = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(backupDir)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                Path current = notesDir.resolve(name);
                if (Files.isDirectory(entry)) {
                    if (!name.startsWith(".") && !name.startsWith("_")) {
                        removeShardArtifacts(current);
                        restored++;
                    }
                    copyTree(entry, current);
                } else {
                    Files.createDirectories(notesDir);
                    Files.copy(entry, current, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException e) {
            out.println("回退失败: " + e.getMessage());
            return false;
        }
        try {
            StorageFormat.remove(notesDir);
        } catch (IOException e) {
            out.println("移除 format.yaml 失败: " + e.getMessage());
            return false;
        }
        out.println("已回退 " + restored + " 个笔记目录，format.yaml 已移除；"
                + "迁移后新建、备份中没有的目录保持原样");
        return true;
    }

    private static void removeShardArtifacts(Path folder) throws IOException {
        if (!Files.isDirectory(folder)) {
            return;
        }
        Files.deleteIfExists(folder.resolve(NoteMeta.FILE_NAME));
        Files.deleteIfExists(folder.resolve(ShardManifest.FILE_NAME));
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder)) {
            for (Path file : stream) {
                String name = file.getFileName().toString();
                if (Files.isRegularFile(file) && SHARD_FILE.matcher(name).matches()
                        && !name.endsWith(".conflict.md")) {
                    Files.deleteIfExists(file);
                }
            }
        }
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path path : walk.sorted().toList()) {
                Path target = to.resolve(from.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static List<Path> listFolders(Path notesDir) {
        List<Path> out = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(notesDir)) {
            for (Path path : stream) {
                String name = path.getFileName().toString();
                if (Files.isDirectory(path) && !name.startsWith(".") && !name.startsWith("_")) {
                    out.add(path);
                }
            }
        } catch (IOException e) {
            return out;
        }
        out.sort(Comparator.comparing(p -> p.getFileName().toString()));
        return out;
    }

    // ==================== 报告 ====================

    /** 报告文本：命令行与设置页共用同一份口径。 */
    public static String describe(Summary summary, boolean dryRun) {
        StringBuilder sb = new StringBuilder();
        sb.append("扫描笔记: ").append(summary.scanned()).append(" 篇")
                .append("（已是 v2 ").append(summary.alreadyV2())
                .append("，加密跳过 ").append(summary.encrypted())
                .append("，--only 滤掉 ").append(summary.filtered()).append("）\n");
        if (summary.blocked()) {
            sb.append("迁移未开始：前置检查未通过\n");
        }
        if (!dryRun) {
            sb.append("迁移成功: ").append(summary.migrated())
                    .append(" 篇，失败: ").append(summary.failed()).append(" 篇\n");
        }
        for (NoteResult r : summary.notes()) {
            if (STATUS_SKIP_V2.equals(r.status()) || STATUS_SKIP_FILTER.equals(r.status())) {
                continue;
            }
            if (STATUS_SKIP_ENCRYPTED.equals(r.status())) {
                sb.append("  [跳过] ").append(r.key()).append("（加密，保持 v1）\n");
                continue;
            }
            sb.append(String.format("  [%s] %s policy=%s 分片=%d 最大=%dB 块=%d 耗时=%dms %s%n",
                    STATUS_FAILED.equals(r.status()) ? "失败" : (STATUS_MIGRATED.equals(r.status()) ? "完成" : "规划"),
                    r.key(), r.policy(), r.shards(), r.maxShardBytes(), r.blocks(), r.millis(),
                    r.detail() == null ? "" : r.detail()));
        }
        if (dryRun) {
            sb.append("--dry-run：未写任何文件，未做备份");
            if (summary.idsAssigned() > 0) {
                sb.append("；正式迁移会补 ").append(summary.idsAssigned()).append(" 个缺失/重复的块 ID");
            }
            sb.append('\n');
        }
        for (String problem : summary.problems()) {
            sb.append("问题: ").append(problem).append('\n');
        }
        if (!dryRun && summary.migrated() > 0) {
            sb.append(summary.formatWritten()
                    ? "整库格式标记已写，新笔记将使用分片格式\n"
                    : "未写 format.yaml（存在失败项或用了 --only），未迁移的笔记仍按 v1 读取，可修复后重跑\n");
            if (summary.idsAssigned() > 0) {
                sb.append("迁移时补了 ").append(summary.idsAssigned())
                        .append(" 个块 ID（只增 ID 注释行）：块 ID 有变化，请重建索引。\n");
            } else {
                sb.append("索引内容与迁移前一致（块 ID/hash 不变），无需重建。\n");
            }
            sb.append("重启 FastPig 即可。\n");
        }
        return sb.toString();
    }

    private static void printReport(Summary summary, Options options) {
        options.out.print(describe(summary, options.dryRun));
    }
}