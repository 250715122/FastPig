package com.gt.eval;

import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.AppConfig;
import com.gt.kb.chunk.IndexBlocks;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.search.SearchFilter;
import com.gt.kb.search.SearchProfile;
import com.gt.kb.text.IndexTextBuilder;
import com.gt.storage.NoteFileStorage;
import com.gt.vector.EmbeddingService;
import com.gt.vector.LuceneVectorSearchService;
import com.gt.vector.LuceneVectorSearchService.IndexedBlock;
import com.gt.vector.LuceneVectorSearchService.VectorSearchResult;
import com.gt.vector.VectorSearchFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 检索评测运行器。不是 JUnit 测试，mvn test 不会触发它，必须显式运行：
 *
 * <pre>
 * mvn -B test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
 * java -cp "target/classes;target/test-classes;$(cat target/cp.txt)" \
 *      -Dstdout.encoding=UTF-8 com.gt.eval.EvalRunner --label v0 --change 基线
 * </pre>
 *
 * 全程在真实笔记的副本上跑：把 notes 和 models 复制进工作目录，再把 user.dir 指过去，
 * 索引、配置、模型都落在工作目录里，绝不读写仓库根的 notes / vector_index / config.properties。
 *
 * 默认数据集是安装目录 {@code FastPig/notes}（应用实际在用、并同步到云端的那份），
 * 不是仓库根的开发快照 {@code notes}；用 {@code --notes} 可显式覆盖。
 * 每次运行都会把「数据集路径 + 篇数 + 最新修改日」写进明细和记录，跨数据集的数字不可直接对比。
 *
 * 常用模式：
 * <pre>
 * --list-blocks                         只读打印「笔记 / 块ID / 块标题 / 索引段小标题」，用于把 expect 迁移成 block
 * --profile ai --open-ai-visibility     在工作副本里把 human 改成 ai，测 AI 档位与 Answerable@10
 * --no-summary                          不把本次结果写进跨版本汇总表（AI 档位默认就不写）
 * </pre>
 */
public final class EvalRunner {

    private static final int BATCH_FLUSH_SIZE = 50;

    /** 只匹配 front matter 里的整行 visibility，避免把正文里的同名字符串也改掉。 */
    private static final Pattern HUMAN_VISIBILITY =
            Pattern.compile("(?m)^visibility:\\s*(?:\"human\"|'human'|human)\\s*$");

    private EvalRunner() {
    }

    public static void main(String[] args) throws Exception {
        Path repo = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        Options o = Options.parse(args, repo);
        o.dataset = describeDataset(repo, o.notes);
        System.out.println("数据集: " + o.dataset);

        if (o.listBlocks) {
            listBlocks(o.notes);
            return;
        }

        prepareWorkDir(o, repo);
        // 必须在 AppConfig / EmbeddingService / VectorSearchFactory 初始化之前改，
        // 它们都用 user.dir 定位 config.properties、models、vector_index
        System.setProperty("user.dir", o.work.toString());

        List<EvalQueries.Query> queries = EvalQueries.load(o.queries);
        boolean hasAi = queries.stream().anyMatch(q -> profileOf(q, o) == SearchProfile.AI);
        boolean hasHuman = queries.stream().anyMatch(q -> profileOf(q, o) == SearchProfile.HUMAN);
        System.out.println("评测集: " + queries.size() + " 条，" + profileSummary(hasHuman, hasAi)
                + "  " + o.queries);

        if (o.openAiVisibility) {
            // 生产没有 visibility: ai 的笔记（个人/随笔也不允许开放），直接跑 AI 档位会全空。
            // 只在工作副本里把 human 改成 ai，源 notes 一个字节都不动；effectiveVisibility
            // 仍会把个人域与随笔降级，和 v10/v12 的 AI 档位口径一致。
            int changed = openAiVisibility(o.work.resolve("notes"));
            System.out.println("已把工作副本中 " + changed + " 篇 human 笔记改为 visibility: ai"
                    + "（源 notes 未改；个人/随笔仍按规则降级为 human）");
        }

        NoteFileStorage storage = new NoteFileStorage(o.work.toString());
        List<NoteDto> notes = storage.scanAllNotes();
        Map<String, Set<String>> titles = titlesByNote(notes);
        Map<String, String> blockOwners = blockOwners(notes);
        validateExpects(queries, titles, blockOwners);

        int aiVisible = countAiVisible(notes);
        if (hasAi) {
            System.out.println("AI 可见笔记: " + aiVisible + " 篇");
            if (aiVisible == 0) {
                System.out.println("警告: 没有 AI 可见笔记，AI 档位会全部返回空；加 --open-ai-visibility 或检查 visibility");
            }
        }

        EvalBlockRepository blockRepo = new EvalBlockRepository(notes);

        EmbeddingService.getInstance().initialize();
        if (!EmbeddingService.getInstance().isAvailable()) {
            throw new IllegalStateException("Embedding 服务不可用: " + EmbeddingService.getInstance().getErrorMessage());
        }
        LuceneVectorSearchService svc = VectorSearchFactory.getLuceneService();
        if (svc == null || !svc.isAvailable()) {
            throw new IllegalStateException("Lucene 检索服务不可用（工作目录 config.properties 需含 vector.provider=lucene）");
        }
        // AI 档位回源取整块正文；人档位用不到，注入也不影响
        svc.setBlockRepository(blockRepo);

        // 改了可见性就必须重建，否则复用旧索引会继续按 human 过滤
        boolean rebuild = o.rebuild || o.openAiVisibility
                || svc.getIndexedCount() == 0 || svc.isSchemaOutdated();
        if (rebuild) {
            buildIndex(svc, notes);
        } else {
            System.out.println("复用已有索引: " + svc.getIndexedCount() + " 条（--rebuild 可强制重建）");
        }

        List<EvalMetrics.Outcome> outcomes = new ArrayList<>();
        List<EvalMetrics.Outcome> looseOutcomes = new ArrayList<>();
        List<EvalMetrics.Answer> answers = new ArrayList<>();
        List<String> detail = new ArrayList<>();
        int looseDiffs = 0;
        int answerSkipped = 0;
        long searchNanos = 0;
        for (EvalQueries.Query q : queries) {
            SearchProfile profile = profileOf(q, o);
            long t0 = System.nanoTime();
            List<VectorSearchResult> results =
                    svc.search(q.text(), o.topK, profile, SearchFilter.forProfile(profile));
            searchNanos += System.nanoTime() - t0;

            List<EvalMetrics.Hit> hits = new ArrayList<>();
            List<String> contents = new ArrayList<>();
            for (VectorSearchResult r : results) {
                hits.add(new EvalMetrics.Hit(r.noteKey, r.blockId, r.h1Title, r.sectionTitle));
                contents.add(r.content == null ? "" : r.content);
            }
            int rank = EvalMetrics.firstHitRank(hits, q.expect(), false);
            int looseRank = EvalMetrics.firstHitRank(hits, q.expect(), true);
            if (looseRank != rank) {
                looseDiffs++;
            }
            outcomes.add(new EvalMetrics.Outcome(q.id(), q.kind(), rank));
            looseOutcomes.add(new EvalMetrics.Outcome(q.id(), q.kind(), looseRank));

            Boolean answerable = null;
            if (profile == SearchProfile.AI) {
                if (hasExpectedBlock(q)) {
                    answerable = EvalMetrics.containsAny(contents, expectedBodies(q, blockRepo));
                    answers.add(new EvalMetrics.Answer(q.id(), q.kind(), answerable));
                } else {
                    // 笔记级期望没有「期望块」：整篇正文本来就不在单条结果里，
                    // 按整篇比对只会把「没给全文」记成不可答，和指标定义不是一回事
                    answerSkipped++;
                }
            }
            detail.add(detailOf(q, profile, rank, looseRank, answerable, results));
        }

        Map<String, EvalMetrics.Summary> groups = EvalMetrics.groupByKind(outcomes);
        EvalMetrics.Summary looseAll = EvalMetrics.summarize(looseOutcomes);
        Map<String, EvalMetrics.AnswerSummary> answerGroups = EvalMetrics.groupAnswersByKind(answers);
        boolean skipSummary = o.noSummary || hasAi;
        printSummary(o, groups, looseAll, answerGroups, looseDiffs, hasHuman, hasAi, answerSkipped);
        writeDetail(o, queries.size(), groups, looseAll, answerGroups, detail, searchNanos,
                svc.getIndexedCount(), rebuild, hasHuman, hasAi, looseDiffs, answerSkipped);
        appendRecord(o, groups, looseAll, answerGroups, hasHuman, hasAi, skipSummary, answerSkipped);

        svc.close();
        EmbeddingService.getInstance().close();
    }

    // ==================== 工作目录 ====================

    /**
     * 默认数据集取安装目录 {@code FastPig/notes}——那才是应用实际读写、并同步到云端的一份；
     * 仓库根 {@code notes} 只是开发快照，可能落后数月。没有安装目录时才退回根 notes。
     */
    static Path resolveNotesDir(Path repo) {
        Path installed = repo.resolve("FastPig").resolve("notes");
        return Files.isDirectory(installed) ? installed : repo.resolve("notes");
    }

    /**
     * 数据集身份戳：相对路径 + 篇数 + 最新修改日。
     * 写进明细和记录，避免再出现「拿旧快照的数字当基线、跨数据集对比」而无人察觉。
     */
    static String describeDataset(Path repo, Path dir) throws IOException {
        int count = 0;
        long newest = 0;
        // v1 每篇是 note.md，v2 分片每篇是 _meta.yaml；只认这两个，保证一篇只计一次
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path d : s.filter(Files::isDirectory).toList()) {
                Path v2 = d.resolve("_meta.yaml");
                Path v1 = d.resolve("note.md");
                Path marker = Files.isRegularFile(v2) ? v2 : Files.isRegularFile(v1) ? v1 : null;
                if (marker != null) {
                    count++;
                    newest = Math.max(newest, Files.getLastModifiedTime(marker).toMillis());
                }
            }
        }
        String day = newest == 0 ? "未知"
                : LocalDate.ofInstant(Instant.ofEpochMilli(newest), ZoneId.systemDefault()).toString();
        // 数据集可能在别的盘（临时目录里的副本），relativize 跨根会抛异常，这时只能报绝对路径
        Path from = repo.toAbsolutePath().normalize();
        Path to = dir.toAbsolutePath().normalize();
        String rel = (Objects.equals(from.getRoot(), to.getRoot()) ? from.relativize(to) : to)
                .toString().replace('\\', '/');
        return rel + " " + count + " 篇，最新 " + day;
    }

    private static void prepareWorkDir(Options o, Path repo) throws IOException {
        if (o.work.equals(repo)) {
            throw new IllegalArgumentException("工作目录不能是仓库根目录，否则会覆盖真实 notes");
        }
        if (o.work.resolve("notes").equals(o.notes)) {
            throw new IllegalArgumentException("工作目录里的 notes 不能就是源 notes");
        }
        Files.createDirectories(o.work);

        copyTree(o.notes, o.work.resolve("notes"));
        copyModelIfNeeded(repo.resolve("models"), o.work.resolve("models"));

        // 只写 provider 与显式覆盖项，其余全部走 ConfigKeys 默认值，这样默认值调整能反映到评测里
        StringBuilder config = new StringBuilder("vector.provider=lucene\n");
        o.overrides.forEach((k, v) -> config.append(k).append('=').append(v).append('\n'));
        Files.writeString(o.work.resolve("config.properties"), config.toString(), StandardCharsets.UTF_8);
        System.out.println("工作目录: " + o.work);
        if (!o.overrides.isEmpty()) {
            System.out.println("配置覆盖: " + o.overrides);
        }
    }

    private static void copyTree(Path src, Path dst) throws IOException {
        if (!Files.isDirectory(src)) {
            throw new IOException("源目录不存在: " + src);
        }
        List<Path> paths;
        try (Stream<Path> s = Files.walk(src)) {
            paths = s.sorted(Comparator.naturalOrder()).toList();
        }
        for (Path p : paths) {
            Path target = dst.resolve(src.relativize(p).toString());
            if (Files.isDirectory(p)) {
                Files.createDirectories(target);
            } else {
                Files.createDirectories(target.getParent());
                Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static void copyModelIfNeeded(Path src, Path dst) throws IOException {
        if (!Files.isDirectory(src)) {
            throw new IOException("模型目录不存在: " + src + "（先在应用里下载模型）");
        }
        List<Path> files;
        try (Stream<Path> s = Files.list(src)) {
            files = s.filter(Files::isRegularFile).toList();
        }
        for (Path f : files) {
            Path target = dst.resolve(f.getFileName().toString());
            if (Files.exists(target) && Files.size(target) == Files.size(f)) {
                continue;
            }
            Files.createDirectories(dst);
            Files.copy(f, target, StandardCopyOption.REPLACE_EXISTING);
            System.out.println("复制模型: " + f.getFileName());
        }
    }

    /**
     * 把工作副本里 human 的 visibility 改成 ai，只动 front matter 的那一行。
     * 返回改动的文件数；重复运行是幂等的（已经是 ai 的行不再匹配）。
     */
    static int openAiVisibility(Path notesDir) throws IOException {
        int changed = 0;
        try (Stream<Path> s = Files.walk(notesDir)) {
            for (Path p : s.filter(x -> x.getFileName().toString().equals("note.md")).toList()) {
                String content = Files.readString(p, StandardCharsets.UTF_8);
                int offset = NoteFileStorage.bodyOffset(content);
                String front = content.substring(0, offset);
                Matcher m = HUMAN_VISIBILITY.matcher(front);
                if (!m.find()) {
                    continue;
                }
                String replaced = front.substring(0, m.start()) + "visibility: \"ai\"" + front.substring(m.end());
                Files.writeString(p, replaced + content.substring(offset), StandardCharsets.UTF_8);
                changed++;
            }
        }
        return changed;
    }

    static int countAiVisible(List<NoteDto> notes) {
        int count = 0;
        for (NoteDto n : notes) {
            if (!n.deleted && NoteDto.VISIBILITY_AI.equals(n.effectiveVisibility())) {
                count++;
            }
        }
        return count;
    }

    // ==================== 块清单 ====================

    private static void listBlocks(Path notesDir) throws IOException {
        Path base;
        Path temp = null;
        if (notesDir.getFileName() != null && "notes".equals(notesDir.getFileName().toString())) {
            base = notesDir.getParent();
        } else {
            temp = Files.createTempDirectory("fastpig-eval-blocks-");
            copyTree(notesDir, temp.resolve("notes"));
            base = temp;
        }
        try {
            List<NoteDto> notes = new NoteFileStorage(base.toString()).scanAllNotes();
            List<String> lines = new ArrayList<>();
            int noteCount = 0;
            for (NoteDto n : notes) {
                List<KnowledgeBlock> docs = IndexBlocks.of(n);
                if (docs.isEmpty()) {
                    continue;
                }
                noteCount++;
                for (KnowledgeBlock b : docs) {
                    if (IndexBlocks.isNoteDoc(b)) {
                        continue;
                    }
                    lines.add(n.key + "\t" + EvalMetrics.parentBlockId(b.id()) + "\t"
                            + IndexBlocks.blockTitleOf(b) + "\t" + b.title());
                }
            }
            lines.sort(Comparator.naturalOrder());
            System.out.println("# 笔记\t块ID\t所属块标题\t索引段小标题");
            lines.forEach(System.out::println);
            System.out.println("# 共 " + lines.size() + " 条索引段，" + noteCount + " 篇笔记可索引");
        } finally {
            if (temp != null) {
                deleteTree(temp);
            }
        }
    }

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    // ==================== 索引 ====================

    private static Map<String, Set<String>> titlesByNote(List<NoteDto> notes) {
        Map<String, Set<String>> map = new HashMap<>();
        for (NoteDto n : notes) {
            List<KnowledgeBlock> blocks = IndexBlocks.of(n);
            if (blocks.isEmpty()) {
                continue;
            }
            Set<String> set = map.computeIfAbsent(n.key, k -> new HashSet<>());
            for (KnowledgeBlock b : blocks) {
                // 校验口径必须和命中判定一致：知识块标题与其下小节标题都算合法 expect
                set.add(IndexBlocks.blockTitleOf(b));
                set.add(b.title());
            }
        }
        return map;
    }

    /** 可命中的块 ID → 所属笔记，用于 block 期望的存在性与归属校验。 */
    private static Map<String, String> blockOwners(List<NoteDto> notes) {
        Map<String, String> owners = new LinkedHashMap<>();
        for (NoteDto n : notes) {
            for (KnowledgeBlock b : IndexBlocks.of(n)) {
                if (IndexBlocks.isNoteDoc(b)) {
                    continue;
                }
                owners.putIfAbsent(EvalMetrics.parentBlockId(b.id()), n.key);
            }
        }
        return owners;
    }

    /** expect 写错笔记名、标题或块 ID 会静默变成「未命中」，把基线数据污染掉，所以先硬校验。 */
    private static void validateExpects(List<EvalQueries.Query> queries, Map<String, Set<String>> titles,
                                        Map<String, String> blockOwners) {
        List<String> problems = new ArrayList<>();
        for (EvalQueries.Query q : queries) {
            for (EvalQueries.Expect e : q.expect()) {
                if (e.hasBlock()) {
                    String owner = blockOwners.get(e.block());
                    if (owner == null) {
                        problems.add(q.id() + ": 块 ID 不存在或未进索引 " + e.block());
                    } else if (!e.note().isEmpty() && !owner.equals(e.note())) {
                        problems.add(q.id() + ": 块 " + e.block() + " 属于 " + owner + "，不是 " + e.note());
                    }
                    continue;
                }
                Set<String> set = titles.get(e.note());
                if (set == null) {
                    problems.add(q.id() + ": 笔记不存在或未进索引 " + e.note());
                } else if (!e.noteLevel() && !set.contains(e.title())) {
                    problems.add(q.id() + ": " + e.note() + " 下没有标题 " + e.title());
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException("评测集 expect 校验失败:\n  " + String.join("\n  ", problems));
        }
        System.out.println("expect 校验通过，可索引笔记 " + titles.size() + " 篇，可命中块 "
                + blockOwners.size() + " 个");
    }

    /** 与 VectorSearchManager.rebuildAllIndex 同一套切分与写入路径，只是同步执行、无 Swing 依赖。 */
    private static void buildIndex(LuceneVectorSearchService svc, List<NoteDto> notes) {
        long t0 = System.currentTimeMillis();
        svc.clearAll();
        List<IndexedBlock> batch = new ArrayList<>();
        int done = 0;
        int skipped = 0;
        for (NoteDto n : notes) {
            List<KnowledgeBlock> blocks = IndexBlocks.of(n);
            if (blocks.isEmpty()) {
                skipped++;
                continue;
            }
            for (KnowledgeBlock b : blocks) {
                float[] vector = EmbeddingService.getInstance().embed(IndexTextBuilder.build(b));
                if (vector != null) {
                    batch.add(new IndexedBlock(n, b, vector));
                }
                if (batch.size() >= BATCH_FLUSH_SIZE) {
                    svc.batchWriteWithVectors(null, batch);
                    batch = new ArrayList<>();
                }
            }
            done++;
            if (done % 20 == 0) {
                System.out.println("  建索引 " + done + "/" + notes.size());
            }
        }
        if (!batch.isEmpty()) {
            svc.batchWriteWithVectors(null, batch);
        }
        svc.markSchemaCurrent();
        System.out.println("索引重建完成: " + svc.getIndexedCount() + " 条，跳过私密/已删除 " + skipped
                + " 篇，耗时 " + (System.currentTimeMillis() - t0) / 1000 + "s");
    }

    // ==================== 期望正文 ====================

    /**
     * Answerable 的期望正文：expect 内是「或」关系，每项都取一份可比对的完整正文。
     * 块期望取所属知识块正文；note 期望取整篇；旧 title 期望在块标题上找到对应块。
     */
    private static List<String> expectedBodies(EvalQueries.Query q, EvalBlockRepository repo) {
        List<String> bodies = new ArrayList<>();
        for (EvalQueries.Expect e : q.expect()) {
            if (e.hasBlock()) {
                repo.getBlock(e.block()).ifPresent(b -> bodies.add(b.body()));
            } else if (e.noteLevel()) {
                String text = repo.loadNoteText(e.note());
                if (!text.isEmpty()) {
                    bodies.add(text);
                }
            } else {
                for (KnowledgeBlock b : repo.listBlocks(e.note())) {
                    if (e.title().equals(b.title())) {
                        bodies.add(b.body());
                    }
                }
            }
        }
        return bodies;
    }

    // ==================== 输出 ====================

    private static boolean hasExpectedBlock(EvalQueries.Query q) {
        return q.expect().stream().anyMatch(e -> e.hasBlock() || !e.noteLevel());
    }

    private static SearchProfile profileOf(EvalQueries.Query q, Options o) {
        return profileOf(o.profile != null ? o.profile : q.profile());
    }

    private static SearchProfile profileOf(String name) {
        return "ai".equalsIgnoreCase(name) ? SearchProfile.AI : SearchProfile.HUMAN;
    }

    private static String profileSummary(boolean hasHuman, boolean hasAi) {
        if (hasHuman && hasAi) {
            return "档位按查询（human + ai）";
        }
        return hasAi ? "档位 ai" : "档位 human";
    }

    private static void printSummary(Options o, Map<String, EvalMetrics.Summary> groups,
                                     EvalMetrics.Summary looseAll,
                                     Map<String, EvalMetrics.AnswerSummary> answerGroups,
                                     int looseDiffs, boolean hasHuman, boolean hasAi, int answerSkipped) {
        System.out.println();
        System.out.println("== " + o.label + "  topK=" + o.topK + "  " + profileSummary(hasHuman, hasAi) + " ==");
        System.out.printf("%-12s %5s %8s %8s %8s%n", "分组", "条数", "R@5", "R@10", "MRR");
        groups.forEach((kind, s) -> System.out.printf("%-12s %5d %8.3f %8.3f %8.3f%n",
                kind, s.total(), s.recallAt5(), s.recallAt10(), s.mrr()));
        System.out.println("主口径：block 期望按块身份判定，旧 title 期望只认知识块标题，与历史各版本可比。");
        if (looseDiffs > 0) {
            System.out.printf("含小节口径（仅旧 title 期望生效）: R@5=%.3f R@10=%.3f MRR=%.3f（%d 条口径不同）%n",
                    looseAll.recallAt5(), looseAll.recallAt10(), looseAll.mrr(), looseDiffs);
        } else {
            System.out.println("本次两种口径无差异（全部为块 ID 期望，或小节未改变名次）。");
        }
        if (hasAi && !answerGroups.isEmpty()) {
            System.out.printf("%nAnswerable@%d（AI 返回正文是否完整包含期望块）:%n", o.topK);
            System.out.printf("%-12s %5s %8s%n", "分组", "条数", "可答率");
            answerGroups.forEach((kind, s) -> System.out.printf("%-12s %5d %8.3f%n",
                    kind, s.total(), s.rate()));
            if (answerSkipped > 0) {
                System.out.printf("（另有 %d 条笔记级期望不计入：没有期望块，整篇正文不在单条结果里）%n", answerSkipped);
            }
        }
        System.out.println();
    }

    private static String detailOf(EvalQueries.Query q, SearchProfile profile, int rank, int looseRank,
                                   Boolean answerable, List<VectorSearchResult> results) {
        StringBuilder sb = new StringBuilder();
        sb.append("### ").append(q.id()).append("  [").append(q.kind()).append("]  profile=")
                .append(profile.name().toLowerCase()).append("  ")
                .append(rank > 0 ? "命中于第 " + rank + " 位" : "未命中");
        if (looseRank != rank) {
            sb.append("（含小节口径：").append(looseRank > 0 ? "第 " + looseRank + " 位" : "仍未命中").append("）");
        }
        if (answerable != null) {
            sb.append("  ").append(answerable ? "可答" : "不可答");
        } else if (profile == SearchProfile.AI) {
            sb.append("  可答判定不适用（笔记级期望）");
        }
        sb.append('\n');
        sb.append("- 查询: ").append(q.text()).append('\n');
        sb.append("- 期望: ");
        List<String> parts = new ArrayList<>();
        for (EvalQueries.Expect e : q.expect()) {
            if (e.hasBlock()) {
                parts.add("block " + e.block() + (e.note().isEmpty() ? "" : "（" + e.note() + "）"));
            } else {
                parts.add(e.noteLevel() ? e.note() : e.note() + " / " + e.title());
            }
        }
        sb.append(String.join(" 或 ", parts)).append('\n');
        sb.append("- 实际（全部 ").append(results.size()).append(" 条）:\n");
        for (int i = 0; i < results.size(); i++) {
            VectorSearchResult r = results.get(i);
            String title = r.h1Title == null || r.h1Title.isEmpty() ? "(无标题)" : r.h1Title;
            if (!r.sectionTitle.isEmpty() && !r.sectionTitle.equals(r.h1Title)) {
                title += " > " + r.sectionTitle;
            }
            String block = r.blockId == null || r.blockId.isEmpty() ? "-" : r.blockId;
            sb.append("  ").append(i + 1).append(". ").append(r.noteKey).append(" / ").append(title)
                    .append("  [").append(block).append(String.format(" %.4f %s]", r.score, r.channels)).append('\n');
        }
        if (results.isEmpty()) {
            sb.append("  (无结果)\n");
        }
        return sb.toString();
    }

    private static void writeDetail(Options o, int queryCount, Map<String, EvalMetrics.Summary> groups,
                                    EvalMetrics.Summary looseAll,
                                    Map<String, EvalMetrics.AnswerSummary> answerGroups,
                                    List<String> detail, long searchNanos, int indexedCount, boolean rebuilt,
                                    boolean hasHuman, boolean hasAi, int looseDiffs, int answerSkipped)
            throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("# 评测明细 ").append(o.label).append("  ").append(LocalDate.now()).append("\n\n");
        sb.append("- 改动: ").append(o.change).append('\n');
        sb.append("- 档位: ").append(profileSummary(hasHuman, hasAi)).append('\n');
        if (!o.overrides.isEmpty()) {
            sb.append("- 配置覆盖: ").append(o.overrides).append('\n');
        }
        sb.append("- 数据集: ").append(o.dataset).append('\n');
        sb.append("- 查询数: ").append(queryCount).append("，topK=").append(o.topK).append('\n');
        sb.append("- 索引条数: ").append(indexedCount).append(rebuilt ? "（本次重建）" : "（复用）").append('\n');
        sb.append("- 检索总耗时: ").append(searchNanos / 1_000_000).append("ms，平均 ")
                .append(String.format("%.1f", searchNanos / 1_000_000.0 / Math.max(1, queryCount))).append("ms/条\n");
        sb.append("- 生效配置: ");
        List<ConfigKeys> keys = new ArrayList<>(List.of(ConfigKeys.SEARCH_HUMAN_TOPK,
                ConfigKeys.SEARCH_HUMAN_PER_NOTE, ConfigKeys.SEARCH_HUMAN_CANDIDATES,
                ConfigKeys.SEARCH_QUERY_ALIASES, ConfigKeys.SEARCH_RRF_K,
                ConfigKeys.SEARCH_RRF_WEIGHT_EXACT, ConfigKeys.SEARCH_RRF_WEIGHT_BM25,
                ConfigKeys.SEARCH_RRF_WEIGHT_VECTOR, ConfigKeys.SEARCH_EXACT_BOOST,
                ConfigKeys.SEARCH_TITLE_BOOST, ConfigKeys.INDEX_ANALYZER,
                ConfigKeys.INDEX_CONTENT_MAX_CHARS, ConfigKeys.MODEL_MAX_TOKENS));
        if (hasAi) {
            keys.add(ConfigKeys.SEARCH_AI_TOPK);
            keys.add(ConfigKeys.SEARCH_AI_PER_NOTE);
            keys.add(ConfigKeys.SEARCH_AI_CANDIDATES);
        }
        List<String> cfg = new ArrayList<>();
        for (ConfigKeys k : keys) {
            cfg.add(k.key + "=" + AppConfig.getInstance().getString(k.key));
        }
        sb.append(String.join(", ", cfg)).append("\n\n");
        sb.append("| 分组 | 条数 | R@5 | R@10 | MRR |\n|---|---|---|---|---|\n");
        groups.forEach((kind, s) -> sb.append(String.format("| %s | %d | %.3f | %.3f | %.3f |\n",
                kind, s.total(), s.recallAt5(), s.recallAt10(), s.mrr())));
        sb.append(String.format("%n主口径：block 期望按块身份判定，旧 title 期望只认知识块标题。%n"));
        if (looseDiffs > 0) {
            sb.append(String.format("含小节口径（仅旧 title 期望生效）: R@5=%.3f R@10=%.3f MRR=%.3f，%d 条名次不同。%n",
                    looseAll.recallAt5(), looseAll.recallAt10(), looseAll.mrr(), looseDiffs));
        }
        if (hasAi && !answerGroups.isEmpty()) {
            sb.append(String.format("%nAnswerable@%d（返回正文是否完整包含期望块）:%n%n", o.topK));
            sb.append("| 分组 | 条数 | 可答数 | 可答率 |\n|---|---|---|---|\n");
            answerGroups.forEach((kind, s) -> sb.append(String.format("| %s | %d | %d | %.3f |\n",
                    kind, s.total(), s.answerable(), s.rate())));
            if (answerSkipped > 0) {
                sb.append(String.format("%n另有 %d 条笔记级期望不计入：没有期望块，整篇正文不在单条结果里。%n", answerSkipped));
            }
        }
        sb.append('\n');
        for (String d : detail) {
            sb.append(d).append('\n');
        }
        Files.createDirectories(o.detail.getParent());
        Files.writeString(o.detail, sb.toString(), StandardCharsets.UTF_8);
        System.out.println("明细: " + o.detail);
    }

    private static void appendRecord(Options o, Map<String, EvalMetrics.Summary> groups,
                                     EvalMetrics.Summary looseAll,
                                     Map<String, EvalMetrics.AnswerSummary> answerGroups,
                                     boolean hasHuman, boolean hasAi, boolean skipSummary, int answerSkipped)
            throws IOException {
        EvalMetrics.Summary all = groups.get(EvalMetrics.ALL);
        String date = LocalDate.now().toString();

        List<String> lines = Files.exists(o.record)
                ? new ArrayList<>(Files.readAllLines(o.record, StandardCharsets.UTF_8))
                : new ArrayList<>(List.of("# 检索评测记录", "",
                        "每次改切分参数、分词器、模型、融合权重后跑一次 EvalRunner，指标无提升不合入。", "",
                        "| 版本 | 日期 | 改动 | R@5 | R@10 | MRR | 备注 |",
                        "|---|---|---|---|---|---|---|"));

        if (!skipSummary) {
            String row = String.format("| %s | %s | %s | %.3f | %.3f | %.3f | %d 条，topK=%d；%s；含小节口径 %.3f/%.3f/%.3f |",
                    o.label, date, o.change, all.recallAt5(), all.recallAt10(), all.mrr(), all.total(), o.topK,
                    o.dataset, looseAll.recallAt5(), looseAll.recallAt10(), looseAll.mrr());

            int header = -1;
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).startsWith("| 版本 |")) {
                    header = i;
                    break;
                }
            }
            if (header < 0) {
                lines.addAll(List.of("", "| 版本 | 日期 | 改动 | R@5 | R@10 | MRR | 备注 |",
                        "|---|---|---|---|---|---|---|"));
                header = lines.size() - 2;
            }
            int insert = header + 1;
            while (insert < lines.size() && lines.get(insert).startsWith("|")) {
                insert++;
            }
            lines.add(insert, row);
        }

        StringBuilder section = new StringBuilder();
        section.append("\n## ").append(o.label).append("（").append(date).append("）\n\n");
        section.append("改动：").append(o.change).append("\n\n");
        section.append("档位：").append(profileSummary(hasHuman, hasAi));
        if (hasAi) {
            section.append("（AI 档位不并入跨版本汇总表，仅看下方分组与可答率）");
        }
        section.append("\n\n数据集：").append(o.dataset).append("\n\n");
        section.append("| 分组 | 条数 | R@5 | R@10 | MRR |\n|---|---|---|---|---|\n");
        groups.forEach((kind, s) -> section.append(String.format("| %s | %d | %.3f | %.3f | %.3f |\n",
                kind, s.total(), s.recallAt5(), s.recallAt10(), s.mrr())));
        section.append(String.format("%n主口径：block 期望按块身份判定，旧 title 期望只认知识块标题。含小节口径（全部）R@5=%.3f R@10=%.3f MRR=%.3f。%n",
                looseAll.recallAt5(), looseAll.recallAt10(), looseAll.mrr()));
        if (hasAi && !answerGroups.isEmpty()) {
            section.append(String.format("%nAnswerable@%d：%n%n", o.topK));
            section.append("| 分组 | 条数 | 可答数 | 可答率 |\n|---|---|---|---|\n");
            answerGroups.forEach((kind, s) -> section.append(String.format("| %s | %d | %d | %.3f |\n",
                    kind, s.total(), s.answerable(), s.rate())));
            if (answerSkipped > 0) {
                section.append(String.format("%n另有 %d 条笔记级期望不计入：没有期望块，整篇正文不在单条结果里。%n", answerSkipped));
            }
        }
        String detailLink = o.record.getParent().relativize(o.detail).toString().replace('\\', '/');
        section.append("\n明细见 `").append(detailLink).append("`。\n");
        lines.add(section.toString());

        Files.createDirectories(o.record.getParent());
        Files.writeString(o.record, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
        System.out.println("记录: " + o.record);
    }

    // ==================== 参数 ====================

    private static final class Options {
        Path notes;
        Path work;
        Path queries;
        Path record;
        Path detail;
        String label = "v0";
        String change = "基线";
        String dataset = "";
        /** null 表示按 queries.yaml 里每条查询的 profile 走。 */
        String profile;
        int topK = 10;
        boolean rebuild = false;
        boolean openAiVisibility = false;
        boolean listBlocks = false;
        boolean noSummary = false;
        /** 写进工作目录 config.properties 的覆盖项，用于分词器选型与融合权重调参。 */
        final Map<String, String> overrides = new LinkedHashMap<>();

        static Options parse(String[] args, Path repo) {
            Options o = new Options();
            Map<String, String> kv = new LinkedHashMap<>();
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                if (!a.startsWith("--")) {
                    throw new IllegalArgumentException("未知参数: " + a);
                }
                String key = a.substring(2);
                if (key.equals("rebuild")) {
                    o.rebuild = true;
                } else if (key.equals("open-ai-visibility")) {
                    o.openAiVisibility = true;
                } else if (key.equals("list-blocks")) {
                    o.listBlocks = true;
                } else if (key.equals("no-summary")) {
                    o.noSummary = true;
                } else if (i + 1 < args.length) {
                    String value = args[++i];
                    if (key.equals("config")) {
                        int eq = value.indexOf('=');
                        if (eq <= 0) {
                            throw new IllegalArgumentException("--config 需要 key=value: " + value);
                        }
                        o.overrides.put(value.substring(0, eq), value.substring(eq + 1));
                    } else {
                        kv.put(key, value);
                    }
                } else {
                    throw new IllegalArgumentException("参数缺少取值: " + a);
                }
            }
            o.profile = kv.get("profile");
            if (o.profile != null && !"ai".equalsIgnoreCase(o.profile) && !"human".equalsIgnoreCase(o.profile)) {
                throw new IllegalArgumentException("--profile 只能是 human 或 ai: " + o.profile);
            }
            if (o.openAiVisibility && !"ai".equalsIgnoreCase(o.profile == null ? "" : o.profile)) {
                throw new IllegalArgumentException("--open-ai-visibility 只改工作副本，需同时指定 --profile ai");
            }
            o.notes = Paths.get(kv.getOrDefault("notes", resolveNotesDir(repo).toString())).toAbsolutePath();
            String workDefault = "ai".equalsIgnoreCase(o.profile == null ? "" : o.profile)
                    ? "target/eval/work-ai" : "target/eval/work";
            o.work = Paths.get(kv.getOrDefault("work", repo.resolve(workDefault).toString())).toAbsolutePath();
            o.queries = Paths.get(kv.getOrDefault("queries",
                    repo.resolve("docs/实施计划/eval/queries.yaml").toString())).toAbsolutePath();
            o.record = Paths.get(kv.getOrDefault("record",
                    repo.resolve("docs/实施计划/评测记录.md").toString())).toAbsolutePath();
            o.label = kv.getOrDefault("label", o.label);
            o.change = kv.getOrDefault("change", o.change);
            o.topK = Integer.parseInt(kv.getOrDefault("topk", String.valueOf(o.topK)));
            o.detail = Paths.get(kv.getOrDefault("detail",
                    repo.resolve("target/eval/" + o.label + "-detail.md").toString())).toAbsolutePath();
            if (o.topK < 10) {
                throw new IllegalArgumentException("--topk 至少 10，否则 R@10 无意义");
            }
            return o;
        }
    }
}