package com.gt.kb.chunk;

import com.gt.NoteDto;
import com.gt.kb.KbDirectory;
import com.gt.kb.govern.AiWriteGrants;
import com.gt.kb.id.BlockIdAssigner;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.id.BlockIdGenerator;
import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.shard.NoteMeta;
import com.gt.kb.shard.ShardManifest;
import com.gt.kb.shard.ShardedNoteStore;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * 切块规则 v3 的存量重切迁移：按 ATX 标题（级别不超过配置上限）重新切块，
 * 把旧块的 ID 搬到新块开头，并合并旧块的治理属性。
 *
 * 只增删/搬移 ID 注释行，正文一个字都不改，落盘前用
 * {@link BlockIdAssigner#preservesText} 逐篇自检。默认 dry-run，只出报告；
 * {@code --apply} 才落盘，且先整棵备份 notes。
 *
 * 一个旧 ID 行落在哪个新块的行范围内，它的属性就并进哪个新块：
 * <ul>
 *   <li>敏感度取最强（secret &gt; high &gt; medium &gt; none）；</li>
 *   <li>状态取最严（archived &gt; deprecated &gt; verified &gt; draft）；</li>
 *   <li>作者只有全部旧块都是 {@code author=ai} 才保留 ai，混入人工内容就退回人工（AI 只读）；</li>
 *   <li>type/scope/by 取值不一致时丢弃并写进冲突报告；src/ref 取并集；upd 取最晚。</li>
 * </ul>
 *
 * 一个旧 ID 如果被并进别的新块，它就不再存在于文件里，指向它的引用会悬空；
 * 报告里给出完整的「旧 ID → 新块 ID」映射与引用清单，评测集和授权清单据此重映射。
 *
 * 用法（先关闭 FastPig，桌面端和网页端共用同一份 notes）：
 * <pre>
 *   ChunkMigrationV3 --notes &lt;notes目录&gt; [--dry-run] [--only key1,key2] [--report &lt;目录&gt;]
 *   ChunkMigrationV3 --notes &lt;notes目录&gt; --apply
 *   ChunkMigrationV3 --notes &lt;notes目录&gt; --rollback &lt;备份目录&gt;
 * </pre>
 */
public final class ChunkMigrationV3 {

    public static final String STATUS_UNCHANGED = "unchanged";
    public static final String STATUS_WOULD_CHANGE = "would-change";
    public static final String STATUS_CHANGED = "changed";
    public static final String STATUS_FAILED = "failed";
    public static final String STATUS_SKIP_ENCRYPTED = "skip-encrypted";
    public static final String STATUS_SKIP_AGGREGATE = "skip-aggregate";
    public static final String STATUS_SKIP_NOT_V2 = "skip-not-v2";
    public static final String STATUS_SKIP_DELETED = "skip-deleted";
    public static final String STATUS_SKIP_FILTER = "skip-filter";

    public static final String DISPOSITION_SURVIVOR = "survivor";
    public static final String DISPOSITION_SWEPT = "swept";
    public static final String DISPOSITION_ORPHAN = "orphan";

    private static final DefaultChunker CHUNKER = new DefaultChunker();
    private static final DateTimeFormatter BACKUP_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmm");
    private static final java.util.regex.Pattern SHARD_FILE =
            java.util.regex.Pattern.compile("^\\d{4}(?:-\\d+)?\\.md$");
    private static final java.util.regex.Pattern UPD_VALUE =
            java.util.regex.Pattern.compile("\\d{8}");

    /** 迁移认识的属性；其余属性只有全部旧块取值一致时才保留。 */
    private static final Set<String> KNOWN_ATTRS = Set.of(
            BlockIdCodec.ATTR_SENSITIVITY, BlockIdCodec.ATTR_STATUS, BlockIdCodec.ATTR_AUTHOR,
            BlockIdCodec.ATTR_TYPE, BlockIdCodec.ATTR_SCOPE, BlockIdCodec.ATTR_SUPERSEDED_BY,
            BlockIdCodec.ATTR_SOURCES, BlockIdCodec.ATTR_REF, BlockIdCodec.ATTR_UPDATED_AT);

    private ChunkMigrationV3() {
    }

    public static final class Options {
        public boolean apply;
        public Set<String> only = Set.of();
        public Path reportDir;
        public PrintStream out = System.out;
    }

    /** 一个旧 ID 的归宿：survivor=留在新块上，swept=被并进新块，orphan=没有可归属的新块。 */
    public record OldIdRef(String id, int line, String disposition, String mappedTo) {
    }

    public record BlockPlan(int startLine, int endLine, String title, String blockId,
                            boolean wholeDoc, int chars, List<String> sweptIds,
                            List<String> conflicts, boolean sensitivityPromoted,
                            boolean statusPromoted) {
    }

    public record NoteResult(String key, String desc, int oldIds, int newBlocks, int swept,
                             int orphan, int fresh, int sensitivePromoted, int statusPromoted,
                             int referencedSwept, int grantedSwept, int maxBlockChars,
                             boolean wholeDoc, String status, String detail) {
    }

    public record Summary(int scanned, int skipped, int changed, int failed, int oldIds, int newBlocks,
                          int swept, int orphan, int fresh, int sensitivePromoted, int statusPromoted,
                          int referencedSwept, int grantedSwept, Path backupDir, boolean blocked,
                          List<String> problems, List<NoteResult> notes, List<OldIdRef> idMapping,
                          Map<String, List<String>> references) {
    }

    // ==================== CLI ====================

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
        Path reportDir = Paths.get(System.getProperty("user.dir"), "target", "kb-v3-migration");
        Path rollbackDir = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--apply" -> options.apply = true;
                case "--dry-run" -> options.apply = false;
                case "--notes" -> notesDir = Paths.get(requireValue(args, ++i, "--notes"));
                case "--only" -> options.only = parseOnly(requireValue(args, ++i, "--only"));
                case "--report" -> reportDir = Paths.get(requireValue(args, ++i, "--report"));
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

        options.reportDir = reportDir;
        Summary summary = run(notesDir, options);
        writeReports(reportDir, summary);
        printReport(summary, options);
        return summary.blocked() ? 1 : (summary.failed() > 0 ? 3 : 0);
    }

    private static void printUsage() {
        System.out.println("用法: java -cp FastPig.jar com.gt.kb.chunk.ChunkMigrationV3"
                + " --notes <notes目录> [--dry-run] [--only key1,key2] [--report <目录>]");
        System.out.println("      java -cp FastPig.jar com.gt.kb.chunk.ChunkMigrationV3"
                + " --notes <notes目录> --apply");
        System.out.println("      java -cp FastPig.jar com.gt.kb.chunk.ChunkMigrationV3"
                + " --notes <notes目录> --rollback <备份目录>");
        System.out.println("默认 dry-run，只出报告不改文件。--apply 会先整棵备份 notes。");
        System.out.println("运行前请关闭 FastPig（桌面端与网页端共用同一份 notes）。");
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
        List<OldIdRef> mapping = new ArrayList<>();

        Path abs = notesDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(abs)) {
            problems.add("笔记目录不存在: " + abs);
            return blockedSummary(problems, results, mapping);
        }
        Path baseDir = abs.getParent();
        NoteFileStorage storage;
        try {
            storage = new NoteFileStorage(baseDir.toString());
        } catch (RuntimeException e) {
            problems.add("无法初始化笔记存储: " + e.getMessage());
            return blockedSummary(problems, results, mapping);
        }
        if (!storage.getNotesDir().toAbsolutePath().normalize().equals(abs)) {
            problems.add("笔记目录必须名为 notes: " + abs);
            return blockedSummary(problems, results, mapping);
        }

        List<NoteDto> notes = new ArrayList<>(storage.scanAllNotes());
        notes.sort(Comparator.comparing(n -> n.key == null ? "" : n.key));

        Set<String> usedIds = new HashSet<>();
        Map<String, List<String>> references = new HashMap<>();
        for (NoteDto note : notes) {
            collectIds(note, usedIds, references);
        }
        Set<String> grantedIds = blockGrants(abs);

        List<NotePlan> plans = new ArrayList<>();
        int scanned = 0;
        int skipped = 0;
        for (NoteDto note : notes) {
            scanned++;
            String key = note.key == null || note.key.isBlank() ? folderName(note) : note.key;
            if (KbDirectory.AGGREGATE_KEY.equals(key)) {
                results.add(skip(note, key, STATUS_SKIP_AGGREGATE, "派生视图不同步，不参与重切"));
                skipped++;
                continue;
            }
            if (note.deleted) {
                results.add(skip(note, key, STATUS_SKIP_DELETED, "已删除笔记"));
                skipped++;
                continue;
            }
            if (note.encrypted) {
                results.add(skip(note, key, STATUS_SKIP_ENCRYPTED, "私密笔记保持 v1 单文件"));
                skipped++;
                continue;
            }
            if (note.folderPath == null || !ShardedNoteStore.isSharded(Path.of(note.folderPath))) {
                results.add(skip(note, key, STATUS_SKIP_NOT_V2, "不是 v2 分片目录，先用 StorageMigrationV2"));
                skipped++;
                continue;
            }
            if (!options.only.isEmpty() && !options.only.contains(key)) {
                results.add(skip(note, key, STATUS_SKIP_FILTER, "不在 --only 列表"));
                skipped++;
                continue;
            }
            NotePlan plan = plan(note, note.bodyMd, usedIds);
            plans.add(plan);
        }

        Path backupDir = null;
        if (options.apply && plans.stream().anyMatch(p -> p.changed && p.problems.isEmpty())) {
            try {
                backupDir = backup(abs);
                out.println("已备份 notes → " + backupDir);
            } catch (IOException e) {
                problems.add("备份失败，迁移中止: " + e.getMessage());
                return blockedSummary(problems, results, mapping);
            }
        }

        int changed = 0;
        int failed = 0;
        int oldIds = 0;
        int newBlocks = 0;
        int swept = 0;
        int orphan = 0;
        int fresh = 0;
        int sensPromoted = 0;
        int statusPromoted = 0;
        int referencedSwept = 0;
        int grantedSwept = 0;

        for (NotePlan plan : plans) {
            mapping.addAll(plan.ids);
            int planSwept = count(plan.ids, DISPOSITION_SWEPT);
            int planOrphan = count(plan.ids, DISPOSITION_ORPHAN);
            int planRefs = 0;
            int planGrants = 0;
            for (OldIdRef ref : plan.ids) {
                if (DISPOSITION_SURVIVOR.equals(ref.disposition())) {
                    continue;
                }
                if (references.containsKey(ref.id())) {
                    planRefs++;
                }
                if (grantedIds.contains(ref.id())) {
                    planGrants++;
                }
            }
            int planSens = 0;
            int planStatus = 0;
            int maxChars = 0;
            int conflicts = 0;
            for (BlockPlan block : plan.blocks) {
                maxChars = Math.max(maxChars, block.chars());
                if (block.sensitivityPromoted()) {
                    planSens++;
                }
                if (block.statusPromoted()) {
                    planStatus++;
                }
                conflicts += block.conflicts().size();
            }

            String status;
            String detail;
            if (!plan.problems.isEmpty()) {
                status = STATUS_FAILED;
                detail = String.join("；", plan.problems);
                failed++;
            } else if (!plan.changed) {
                status = STATUS_UNCHANGED;
                detail = "";
            } else if (!options.apply) {
                status = STATUS_WOULD_CHANGE;
                detail = plan.fresh > 0 ? "将补 " + plan.fresh + " 个新块 ID；未写盘" : "未写盘";
                changed++;
            } else {
                String problem = applyPlan(plan, storage);
                if (problem != null) {
                    status = STATUS_FAILED;
                    detail = problem;
                    failed++;
                } else {
                    status = STATUS_CHANGED;
                    detail = plan.fresh > 0 ? "已重切，补了 " + plan.fresh + " 个新块 ID" : "已重切";
                    changed++;
                }
            }

            NoteResult row = new NoteResult(plan.key, plan.desc, plan.ids.size(), plan.blocks.size(),
                    planSwept, planOrphan, plan.fresh, planSens, planStatus, planRefs, planGrants,
                    maxChars, plan.wholeDoc, status, detail);
            results.add(row);

            if (!STATUS_FAILED.equals(status) && !STATUS_UNCHANGED.equals(status)) {
                oldIds += plan.ids.size();
                newBlocks += plan.blocks.size();
                swept += planSwept;
                orphan += planOrphan;
                fresh += plan.fresh;
                sensPromoted += planSens;
                statusPromoted += planStatus;
                referencedSwept += planRefs;
                grantedSwept += planGrants;
            } else if (STATUS_UNCHANGED.equals(status)) {
                oldIds += plan.ids.size();
                newBlocks += plan.blocks.size();
            }
        }

        return new Summary(scanned, skipped, changed, failed, oldIds, newBlocks, swept, orphan, fresh,
                sensPromoted, statusPromoted, referencedSwept, grantedSwept, backupDir, false,
                problems, results, mapping, references);
    }

    private static NoteResult skip(NoteDto note, String key, String status, String detail) {
        return new NoteResult(key, note.desc, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, false, status, detail);
    }

    private static String folderName(NoteDto note) {
        if (note.folderPath == null) {
            return "";
        }
        Path name = Path.of(note.folderPath).getFileName();
        return name == null ? "" : name.toString();
    }

    private static int count(List<OldIdRef> refs, String disposition) {
        int n = 0;
        for (OldIdRef ref : refs) {
            if (disposition.equals(ref.disposition())) {
                n++;
            }
        }
        return n;
    }

    private static Summary blockedSummary(List<String> problems, List<NoteResult> results,
                                          List<OldIdRef> mapping) {
        return new Summary(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, null, true, problems, results,
                mapping, Map.of());
    }

    // ==================== 单篇规划 ====================

    static final class NotePlan {
        NoteDto note;
        String key;
        String desc;
        String before = "";
        String after = "";
        List<BlockPlan> blocks = new ArrayList<>();
        List<OldIdRef> ids = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        int fresh;
        boolean wholeDoc;
        boolean changed;
    }

    private record Old(int index, BlockIdCodec.IdLine line) {
        String id() {
            return line.id();
        }
    }

    private record Merged(Map<String, String> attrs, List<String> conflicts) {
    }

    /**
     * 纯规划：读一篇文章，给出重切后的正文、每块归属与旧 ID 映射。
     * usedIds 是全局已用块 ID，规划期间会把新生成的 ID 加进去。
     */
    static NotePlan plan(NoteDto note, String body, Set<String> usedIds) {
        NotePlan p = new NotePlan();
        p.note = note;
        p.key = note.key == null ? "" : note.key;
        p.desc = note.desc == null ? "" : note.desc;
        p.before = body == null ? "" : body;
        p.after = p.before;
        if (p.before.isBlank()) {
            return p;
        }

        ChunkProfile profile = ChunkProfile.forNote(note.noteType, note.layer);
        p.wholeDoc = profile.wholeDoc();
        String[] lines = splitLines(p.before);
        boolean[] inCode = DefaultChunker.markCode(lines);

        List<Old> olds = new ArrayList<>();
        String[] masked = lines.clone();
        for (int i = 0; i < lines.length; i++) {
            if (inCode[i]) {
                continue;
            }
            java.util.Optional<BlockIdCodec.IdLine> parsed = BlockIdCodec.parse(lines[i]);
            if (parsed.isPresent()) {
                olds.add(new Old(i, parsed.get()));
                // 只把 ID 文本抹成空行，行数不变，切块结果的行号才能对回原文
                masked[i] = "";
            }
        }
        List<KnowledgeBlock> blocks = CHUNKER.chunk(note.key, note.desc,
                String.join("\n", masked), profile);

        // 旧 ID 归「它之前最近的一个新块」：标题下的 ID、块尾空行区的 ID 都算这一块的。
        // 不能按块的行范围算——ID 行在切块前被抹成了空行，块尾会被当作空白裁掉，
        // 落在尾部空行区的 ID（旧规则下前言、日期块的常见位置）会被错判成无主。
        int[] attach = new int[olds.size()];
        for (int k = 0; k < olds.size(); k++) {
            int line = olds.get(k).index() + 1;
            int target = -1;
            for (int j = 0; j < blocks.size(); j++) {
                if (blocks.get(j).startLine() <= line) {
                    target = j;
                } else {
                    break;
                }
            }
            attach[k] = target;
        }

        List<List<Old>> covered = new ArrayList<>();
        for (int j = 0; j < blocks.size(); j++) {
            covered.add(new ArrayList<>());
        }
        for (int k = 0; k < olds.size(); k++) {
            int j = attach[k];
            if (j >= 0) {
                covered.get(j).add(olds.get(k));
            }
        }

        Set<Integer> drop = new HashSet<>();
        for (Old old : olds) {
            drop.add(old.index());
        }
        Map<Integer, String> insertBefore = new TreeMap<>();

        for (int j = 0; j < blocks.size(); j++) {
            KnowledgeBlock b = blocks.get(j);
            List<Old> all = covered.get(j);
            // 归到这块的旧 ID 里，文件顺序第一个留作幸存者
            Old survivor = all.isEmpty() ? null : all.get(0);
            Merged merged = merge(all);

            String id;
            if (survivor != null) {
                id = survivor.id();
            } else {
                id = BlockIdGenerator.next(usedIds::contains);
                usedIds.add(id);
                p.fresh++;
            }

            int startIdx = Math.max(0, Math.min(b.startLine() - 1, lines.length - 1));
            // 只有真正参与切块的标题才把 ID 插到它下面；级别超上限的标题（如 max=1 时的 ##）
            // 只是正文，ID 插到它后面会变成强制边界，把本块劈成两半。
            int titleLevel = DefaultChunker.headingLevel(lines[startIdx]);
            int insertAt = titleLevel > 0 && titleLevel <= profile.maxHeadingLevel() ? startIdx + 1 : startIdx;
            String idLine = BlockIdCodec.format(new BlockIdCodec.IdLine(id, merged.attrs()));
            if (insertBefore.put(insertAt, idLine) != null) {
                p.problems.add("两个新块要插在同一个位置（行 " + (insertAt + 1) + "）");
            }

            List<String> sweptIds = new ArrayList<>();
            for (Old old : all) {
                boolean isSurvivor = survivor != null && old.index() == survivor.index();
                String disposition = isSurvivor ? DISPOSITION_SURVIVOR : DISPOSITION_SWEPT;
                p.ids.add(new OldIdRef(old.id(), old.index() + 1, disposition, id));
                if (!isSurvivor) {
                    sweptIds.add(old.id());
                }
            }

            int mergedSens = sensitivityRankOf(merged.attrs().get(BlockIdCodec.ATTR_SENSITIVITY));
            int survivorSens = survivor == null ? 0 : sensitivityRankOf(
                    BlockIdCodec.isSecret(survivor.line()) ? BlockIdCodec.SENSITIVITY_SECRET
                            : survivor.line().attrs().get(BlockIdCodec.ATTR_SENSITIVITY));
            int mergedStatus = statusRankOf(merged.attrs().get(BlockIdCodec.ATTR_STATUS));
            int survivorStatus = survivor == null ? 0 : statusRankOf(
                    BlockIdCodec.statusOf(survivor.line()));

            p.blocks.add(new BlockPlan(b.startLine(), b.endLine(), b.title(), id,
                    p.wholeDoc, b.body().length(), List.copyOf(sweptIds),
                    List.copyOf(merged.conflicts()), mergedSens > survivorSens,
                    mergedStatus > survivorStatus));
        }

        // 没有归属任何新块的旧 ID：删掉，但记进报告，引用重映射时要用
        for (int k = 0; k < olds.size(); k++) {
            if (attach[k] < 0) {
                Old old = olds.get(k);
                p.ids.add(new OldIdRef(old.id(), old.index() + 1, DISPOSITION_ORPHAN, ""));
            }
        }
        p.ids.sort(Comparator.comparingInt(OldIdRef::line));

        p.after = BlockIdAssigner.rewriteIdLines(p.before, drop, insertBefore);
        p.changed = !p.after.equals(p.before);
        if (!BlockIdAssigner.preservesText(p.before, p.after)) {
            p.problems.add("重排 ID 行会改动正文，已拒绝此题");
            return p;
        }

        List<KnowledgeBlock> afterBlocks = CHUNKER.chunk(note.key, note.desc, p.after, profile);
        if (afterBlocks.size() != p.blocks.size()) {
            p.problems.add("重切后块数不一致（规划 " + p.blocks.size() + "，读回 " + afterBlocks.size() + "）");
        } else {
            for (int j = 0; j < afterBlocks.size(); j++) {
                String actual = afterBlocks.get(j).id();
                String expected = p.blocks.get(j).blockId();
                if (!expected.equals(actual)) {
                    p.problems.add("第 " + (j + 1) + " 块 ID 对不上（期望 " + expected + "，实际 " + actual + "）");
                    break;
                }
            }
        }
        return p;
    }

    /** 落盘并读回校验；返回 null 表示成功，否则是失败原因。 */
    private static String applyPlan(NotePlan p, NoteFileStorage storage) {
        NoteDto note = p.note;
        note.version = note.version + 1;
        note.updatedAt = System.currentTimeMillis();
        note.bodyMd = p.after;
        try {
            storage.saveToFile(note);
        } catch (RuntimeException e) {
            return "保存失败: " + e.getMessage();
        }
        NoteDto reloaded;
        try {
            reloaded = storage.loadFromFile(Path.of(note.folderPath));
        } catch (RuntimeException e) {
            return "读回失败: " + e.getMessage();
        }
        if (reloaded == null || !p.after.equals(reloaded.bodyMd)) {
            return "读回正文与规划不一致";
        }
        ChunkProfile profile = ChunkProfile.forNote(note.noteType, note.layer);
        List<KnowledgeBlock> blocks = CHUNKER.chunk(note.key, note.desc, reloaded.bodyMd, profile);
        if (blocks.size() != p.blocks.size()) {
            return "读回块数不一致: " + blocks.size() + " != " + p.blocks.size();
        }
        for (int j = 0; j < blocks.size(); j++) {
            if (!blocks.get(j).id().equals(p.blocks.get(j).blockId())) {
                return "读回块 ID 不一致: " + blocks.get(j).id();
            }
        }
        return null;
    }

    // ==================== 属性合并 ====================

    private static Merged merge(List<Old> covered) {
        List<String> conflicts = new ArrayList<>();
        Map<String, String> attrs = new LinkedHashMap<>();
        if (covered.isEmpty()) {
            return new Merged(attrs, conflicts);
        }

        int sensRank = 0;
        String sens = null;
        int statusRank = 0;
        String status = null;
        boolean anyExplicitAi = false;
        boolean allAi = true;
        LinkedHashSet<String> statuses = new LinkedHashSet<>();
        for (Old old : covered) {
            BlockIdCodec.IdLine line = old.line();
            String raw = BlockIdCodec.isSecret(line)
                    ? BlockIdCodec.SENSITIVITY_SECRET : line.attrs().get(BlockIdCodec.ATTR_SENSITIVITY);
            int rank = sensitivityRankOf(raw);
            if (rank > sensRank) {
                sensRank = rank;
                sens = canonicalSensitivity(raw);
            }
            String st = BlockIdCodec.statusOf(line);
            statuses.add(st);
            int rankStatus = statusRankOf(st);
            if (rankStatus > statusRank) {
                statusRank = rankStatus;
                status = st;
            }
            String author = BlockIdCodec.authorOf(line);
            if (BlockIdCodec.AUTHOR_AI.equalsIgnoreCase(author)) {
                anyExplicitAi = true;
            } else {
                // 没写 author 就是人工写的（缺省值不落盘）。合并后只要混进一个非 ai 块，
                // 就不能再算 AI 所有，否则 AI 会顺着归属拿回写权限。
                allAi = false;
            }
        }
        if (statuses.size() > 1) {
            conflicts.add("status: " + String.join(" / ", statuses));
        }

        String type = unanimous(covered, BlockIdCodec::typeOf, BlockIdCodec.ATTR_TYPE, conflicts);
        String scope = unanimous(covered, BlockIdCodec::scopeOf, BlockIdCodec.ATTR_SCOPE, conflicts);
        String by = firstRef(covered, BlockIdCodec::supersededByOf, BlockIdCodec.ATTR_SUPERSEDED_BY, conflicts);
        List<String> sources = union(covered, BlockIdCodec::sourcesOf);
        List<String> refs = union(covered, BlockIdCodec::refsOf);
        String upd = latestUpd(covered);

        if (!type.isEmpty()) {
            attrs.put(BlockIdCodec.ATTR_TYPE, type);
        }
        if (statusRank > 0 && status != null) {
            attrs.put(BlockIdCodec.ATTR_STATUS, status);
        }
        if (allAi) {
            attrs.put(BlockIdCodec.ATTR_AUTHOR, BlockIdCodec.AUTHOR_AI);
        } else if (anyExplicitAi) {
            conflicts.add("author: ai / 人工");
        }
        if (!scope.isEmpty()) {
            attrs.put(BlockIdCodec.ATTR_SCOPE, scope);
        }
        if (!by.isEmpty()) {
            attrs.put(BlockIdCodec.ATTR_SUPERSEDED_BY, by);
        }
        if (!sources.isEmpty()) {
            attrs.put(BlockIdCodec.ATTR_SOURCES, String.join(",", sources));
        }
        if (!refs.isEmpty()) {
            attrs.put(BlockIdCodec.ATTR_REF, String.join(",", refs));
        }
        if (upd != null) {
            attrs.put(BlockIdCodec.ATTR_UPDATED_AT, upd);
        }
        if (sensRank > 0 && sens != null) {
            attrs.put(BlockIdCodec.ATTR_SENSITIVITY, sens);
        }

        TreeSet<String> unknown = new TreeSet<>();
        for (Old old : covered) {
            unknown.addAll(old.line().attrs().keySet());
        }
        unknown.removeAll(KNOWN_ATTRS);
        for (String keyName : unknown) {
            String common = null;
            boolean same = true;
            for (Old old : covered) {
                String value = old.line().attrs().get(keyName);
                if (value == null || (common != null && !common.equals(value))) {
                    same = false;
                    break;
                }
                common = value;
            }
            if (same && common != null) {
                attrs.put(keyName, common);
            } else {
                conflicts.add("属性 " + keyName + ": 值不一致");
            }
        }
        return new Merged(attrs, conflicts);
    }

    private static String unanimous(List<Old> covered, Function<BlockIdCodec.IdLine, String> getter,
                                    String name, List<String> conflicts) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        for (Old old : covered) {
            String value = getter.apply(old.line());
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        if (values.size() > 1) {
            conflicts.add(name + ": " + String.join(" / ", values));
            return "";
        }
        return values.isEmpty() ? "" : values.iterator().next();
    }

    private static String firstRef(List<Old> covered, Function<BlockIdCodec.IdLine, String> getter,
                                   String name, List<String> conflicts) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        for (Old old : covered) {
            String value = getter.apply(old.line());
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        if (values.size() > 1) {
            conflicts.add(name + ": " + String.join(" / ", values));
        }
        return values.isEmpty() ? "" : values.iterator().next();
    }

    private static List<String> union(List<Old> covered, Function<BlockIdCodec.IdLine, List<String>> getter) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        for (Old old : covered) {
            values.addAll(getter.apply(old.line()));
        }
        return new ArrayList<>(values);
    }

    private static String latestUpd(List<Old> covered) {
        String latest = null;
        for (Old old : covered) {
            String value = old.line().attrs().get(BlockIdCodec.ATTR_UPDATED_AT);
            if (value == null || !UPD_VALUE.matcher(value).matches()) {
                continue;
            }
            if (latest == null || value.compareTo(latest) > 0) {
                latest = value;
            }
        }
        return latest;
    }

    private static int sensitivityRankOf(String value) {
        if (value == null) {
            return 0;
        }
        String v = value.strip().toLowerCase(java.util.Locale.ROOT);
        if (BlockIdCodec.SENSITIVITY_SECRET.equals(v)) {
            return 3;
        }
        if (BlockMeta.SENS_HIGH.equals(v)) {
            return 2;
        }
        return BlockMeta.SENS_MEDIUM.equals(v) ? 1 : 0;
    }

    private static String canonicalSensitivity(String value) {
        int rank = sensitivityRankOf(value);
        return rank == 3 ? BlockIdCodec.SENSITIVITY_SECRET
                : rank == 2 ? BlockMeta.SENS_HIGH
                : rank == 1 ? BlockMeta.SENS_MEDIUM : BlockMeta.SENS_NONE;
    }

    private static int statusRankOf(String value) {
        String v = BlockMeta.normalizeStatus(value);
        return switch (v) {
            case BlockMeta.STATUS_ARCHIVED -> 3;
            case BlockMeta.STATUS_DEPRECATED -> 2;
            case BlockMeta.STATUS_VERIFIED -> 1;
            default -> 0;
        };
    }

    // ==================== 引用清单 ====================

    private static void collectIds(NoteDto note, Set<String> usedIds, Map<String, List<String>> references) {
        String body = note.bodyMd;
        if (body == null || body.isEmpty()) {
            return;
        }
        String[] lines = splitLines(body);
        boolean[] inCode = DefaultChunker.markCode(lines);
        String key = note.key == null ? "" : note.key;
        for (int i = 0; i < lines.length; i++) {
            if (inCode[i]) {
                continue;
            }
            java.util.Optional<BlockIdCodec.IdLine> parsed = BlockIdCodec.parse(lines[i]);
            if (parsed.isEmpty()) {
                continue;
            }
            BlockIdCodec.IdLine line = parsed.get();
            usedIds.add(line.id());
            String self = key + ":" + line.id();
            List<String> targets = new ArrayList<>();
            targets.addAll(BlockIdCodec.sourcesOf(line));
            targets.addAll(BlockIdCodec.refsOf(line));
            String by = BlockIdCodec.supersededByOf(line);
            if (!by.isEmpty()) {
                targets.add(by);
            }
            for (String target : targets) {
                references.computeIfAbsent(target, k -> new ArrayList<>()).add(self);
            }
        }
    }

    private static Set<String> blockGrants(Path notesDir) {
        Set<String> out = new HashSet<>();
        try {
            for (AiWriteGrants.Grant grant : new AiWriteGrants(notesDir).list()) {
                if (AiWriteGrants.KIND_BLOCK.equals(grant.kind())) {
                    out.add(grant.target());
                }
            }
        } catch (RuntimeException ignored) {
            // 授权文件读不出来时按「没有块级授权」处理，报告里少一列而已
        }
        return out;
    }

    private static String[] splitLines(String body) {
        return body == null || body.isEmpty() ? new String[0] : body.split("\r\n|\r|\n", -1);
    }

    // ==================== 报告 ====================

    public static void writeReports(Path dir, Summary summary) throws IOException {
        if (dir == null) {
            return;
        }
        Files.createDirectories(dir);
        StringBuilder plan = new StringBuilder(
                "key,desc,status,old_ids,new_blocks,swept,orphan,fresh,sensitive_promoted,"
                        + "status_promoted,referenced_swept,granted_swept,max_block_chars,whole_doc,detail\n");
        for (NoteResult r : summary.notes()) {
            plan.append(csv(r.key())).append(',')
                    .append(csv(r.desc())).append(',')
                    .append(r.status()).append(',')
                    .append(r.oldIds()).append(',')
                    .append(r.newBlocks()).append(',')
                    .append(r.swept()).append(',')
                    .append(r.orphan()).append(',')
                    .append(r.fresh()).append(',')
                    .append(r.sensitivePromoted()).append(',')
                    .append(r.statusPromoted()).append(',')
                    .append(r.referencedSwept()).append(',')
                    .append(r.grantedSwept()).append(',')
                    .append(r.maxBlockChars()).append(',')
                    .append(r.wholeDoc()).append(',')
                    .append(csv(r.detail())).append('\n');
        }
        Files.writeString(dir.resolve("chunk-v3-plan.csv"), plan.toString(), StandardCharsets.UTF_8);

        StringBuilder ids = new StringBuilder("old_id,line,disposition,mapped_to,referenced_by\n");
        for (OldIdRef ref : summary.idMapping()) {
            List<String> refs = summary.references().getOrDefault(ref.id(), List.of());
            ids.append(ref.id()).append(',')
                    .append(ref.line()).append(',')
                    .append(ref.disposition()).append(',')
                    .append(csv(ref.mappedTo())).append(',')
                    .append(csv(String.join(" | ", refs))).append('\n');
        }
        Files.writeString(dir.resolve("chunk-v3-ids.csv"), ids.toString(), StandardCharsets.UTF_8);
    }

    private static String csv(String value) {
        String v = value == null ? "" : value;
        return v.contains(",") || v.contains("\"") || v.contains("\n")
                ? '"' + v.replace("\"", "\"\"") + '"'
                : v;
    }

    private static void printReport(Summary summary, Options options) {
        PrintStream out = options.out;
        out.println((options.apply ? "已落盘" : "dry-run（未改任何笔记）")
                + "  提示：运行前应已关闭 FastPig");
        out.println("笔记 " + summary.scanned() + " 篇（跳过 " + summary.skipped()
                + "），待改/已改 " + summary.changed() + " 篇，失败 " + summary.failed() + " 篇");
        out.println("旧 ID " + summary.oldIds() + " 个 → 新块 " + summary.newBlocks()
                + " 个：吸并 " + summary.swept() + "，孤立 " + summary.orphan()
                + "，新补 " + summary.fresh());
        out.println("敏感标记提升 " + summary.sensitivePromoted() + " 处，状态提升 "
                + summary.statusPromoted() + " 处；被引用的旧 ID " + summary.referencedSwept()
                + " 个，AI 块级授权 " + summary.grantedSwept() + " 个");
        if (summary.backupDir() != null) {
            out.println("备份: " + summary.backupDir());
        }
        if (options.reportDir != null) {
            out.println("报告: " + options.reportDir.toAbsolutePath()
                    + "（chunk-v3-plan.csv / chunk-v3-ids.csv）");
        }
        int longBlocks = 0;
        for (NoteResult r : summary.notes()) {
            if (r.maxBlockChars() > ChunkProfile.forNote(null, null).maxChars()) {
                longBlocks++;
            }
        }
        if (longBlocks > 0) {
            out.println("警告: " + longBlocks + " 篇存在超过 kb.chunk.max.chars 的新块（索引会二次切分，知识块本身仍是一块）");
        }
        for (NoteResult r : summary.notes()) {
            if (STATUS_FAILED.equals(r.status())) {
                out.println("  [失败] " + r.key() + " " + r.detail());
            } else if (r.orphan() > 0) {
                out.println("  [孤立 ID] " + r.key() + " " + r.orphan() + " 个（" + r.detail() + "）");
            } else if (r.referencedSwept() > 0 || r.grantedSwept() > 0) {
                out.println("  [被引用/授权] " + r.key() + " 被引用 " + r.referencedSwept()
                        + "，授权 " + r.grantedSwept() + "（见 chunk-v3-ids.csv）");
            }
        }
        for (String problem : summary.problems()) {
            out.println("问题: " + problem);
        }
    }

    // ==================== 备份 / 回退 ====================

    private static Path backup(Path notesDir) throws IOException {
        Path parent = notesDir.toAbsolutePath().normalize().getParent();
        String stamp = BACKUP_STAMP.format(LocalDateTime.now());
        Path target = parent.resolve("notes_backup_v3_" + stamp);
        int seq = 2;
        while (Files.exists(target)) {
            target = parent.resolve("notes_backup_v3_" + stamp + "-" + seq++);
        }
        copyTree(notesDir, target);
        return target;
    }

    /** 回退：把备份里的每个笔记目录整目录盖回来；备份里没有的目录保持不动。 */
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
                if (!Files.isDirectory(entry) || name.startsWith(".") || name.startsWith("_")) {
                    continue;
                }
                Path current = notesDir.resolve(name);
                removeShardArtifacts(current);
                copyTree(entry, current);
                restored++;
            }
        } catch (IOException e) {
            out.println("回退失败: " + e.getMessage());
            return false;
        }
        out.println("已回退 " + restored + " 个笔记目录（备份目录: " + backupDir + "）");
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
}