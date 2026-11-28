package com.gt.kb;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.gt.NoteDto;
import com.gt.kb.chunk.ChunkProfile;
import com.gt.kb.chunk.DefaultChunker;
import com.gt.kb.chunk.IndexBlocks;
import com.gt.kb.govern.SensitiveMask;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.id.BlockSensitivity;
import com.gt.kb.id.BlockStatus;
import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.storage.NoteFileStorage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识快照导出：把「AI 档位此刻能读到的那部分知识库」落成一份不依赖服务的文件包。
 *
 * 三个产物：
 *   snapshot.json               清单：口径、计数、每篇笔记与每个分类各落在哪个文件
 *   blocks.jsonl                一行一个块，字段名与 /api/search 的命中一致，脚本可直接吃
 *   by-topic/领域/主题.md        正文原样，人和模型都能顺着分类读下去
 *
 * 导出口径不自己发明：块集合走 {@link IndexBlocks#of}，正文走 {@link IndexBlocks#bodyForAi}，
 * 也就是检索那一套——加密与已删除笔记整体不出、可见性不是 ai 的不出、标了 sensitivity=secret
 * 的块不出、标了 deprecated/archived 的块不出。快照和在线检索给出不同答案的话，
 * 差异要很久以后才会以「模型引用的是一段早就下线的地址」这种形式暴露出来，没法查。
 *
 * 只读笔记文件，不碰 fastpig.db 也不碰 vector_index：导快照时桌面端或网页端可能在跑，
 * 一个统计工具不该去抢它们的锁。
 *
 * 用法：
 *   SnapshotExporter --base <安装目录>                    dry-run，只打印会导出什么
 *   SnapshotExporter --base <安装目录> --out <目录> --write   落盘（--out 默认 <base>/snapshot）
 */
public final class SnapshotExporter {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Gson PRETTY = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();

    public static final String MANIFEST = "snapshot.json";
    public static final String BLOCKS = "blocks.jsonl";
    public static final String TOPIC_DIR = "by-topic";

    /** blocks.jsonl 的一行。breadcrumb 是面包屑（笔记描述 &gt; 各级标题），与检索展示同口径。 */
    public record ExportBlock(String blockId, String noteKey, String noteDesc, String title,
                              String breadcrumb, String status, String domain, String topic,
                              String type, String layer, String source, int startLine, int endLine,
                              String body) {
    }

    /** 一篇进快照的笔记：body 是 AI 那一档看到的正文，已剔掉敏感块与受限块。 */
    public record ExportNote(String key, String title, String desc, String domain, String topic,
                             String type, String layer, String source, long updatedAt, String body,
                             List<ExportBlock> blocks) {
        public ExportNote {
            blocks = List.copyOf(blocks);
            title = title == null || title.isBlank() ? key : title;
            desc = desc == null || desc.isBlank() ? key : desc;
        }
    }

    /**
     * 计数分开记，dry-run 时才能一眼看出「少了的那些是被什么规则挡掉的」。
     *
     * secretMarks 只数进快照的笔记：笔记本身没开放给 AI 时，它的敏感标记无所谓。
     */
    public record Counts(int scanned, int exportedNotes, int exportedBlocks, int skipDeleted,
                         int skipEncrypted, int skipVisibility, int skipNoBlocks,
                         int dropRestrictedBlocks, int secretMarks, int dropHighBlocks) {
    }

    public record Result(List<ExportNote> notes, Counts counts) {
        public Result {
            notes = List.copyOf(notes);
        }
    }

    /** 口径写在产物里：读快照的人不必回来翻代码，就知道什么没进来、为什么。 */
    public record Rule(String noteVisibility, List<String> excludedBlockStatus, String excludedSensitivity,
                       boolean includeEncryptedNotes, boolean includeDeletedNotes, String blockSource,
                       String bodySource, String noteDoc) {
    }

    public record TopicFile(String domain, String topic, int notes, int blocks, String file) {
    }

    public record NoteEntry(String key, String title, String desc, String domain, String topic,
                            String type, String layer, String source, String file, int blocks, long updatedAt) {
    }

    public record Manifest(String generatedAt, String baseDir, Rule rule, Counts counts,
                           List<TopicFile> topics, List<NoteEntry> notes) {
    }

    private SnapshotExporter() {
    }

    public static void main(String[] args) throws IOException {
        Path base = Paths.get(System.getProperty("user.dir"));
        Path out = null;
        boolean write = false;

        for (int i = 0; i < args.length; i++) {
            // 两种写法都吃：WebMain 用 --base=目录，KbClassifyApply 用 --report 目录，敲错不该就报错
            int eq = args[i].indexOf('=');
            String flag = eq < 0 ? args[i] : args[i].substring(0, eq);
            String val = eq < 0 ? null : args[i].substring(eq + 1);
            switch (flag) {
                case "--base" -> base = Paths.get(val != null ? val : next(args, ++i, flag));
                case "--out" -> out = Paths.get(val != null ? val : next(args, ++i, flag));
                case "--write" -> write = true;
                case "--help", "-h" -> {
                    System.out.println("用法: java -cp FastPig.jar com.gt.kb.SnapshotExporter "
                            + "[--base=安装目录] [--out=导出目录] [--write]");
                    System.out.println("默认 dry-run：只打印会导出什么，不写任何文件。");
                    return;
                }
                default -> {
                    System.err.println("未知参数: " + args[i]);
                    System.exit(2);
                }
            }
        }
        if (!Files.isDirectory(base.resolve("notes"))) {
            System.err.println("笔记目录不存在: " + base.resolve("notes"));
            System.exit(1);
        }
        // 切分阈值读 config.properties，而 AppConfig 按 user.dir 定位，指到安装目录才拿得到那份配置
        System.setProperty("user.dir", base.toAbsolutePath().toString());

        Path target = out == null ? base.resolve("snapshot") : out;
        if (isNoteBase(target)) {
            System.err.println("导出目录看起来是笔记库，拒绝往里写: " + target + "（换个 --out）");
            System.exit(1);
        }

        Result result = select(new NoteFileStorage(base.toAbsolutePath().toString()).scanAllNotes());
        print(result, target, write);
        if (!write) {
            System.out.println("dry-run：未写任何文件。核对口径后加 --write 落盘。");
            return;
        }
        int removed = write(target, base, result);
        System.out.println("已写入: " + target + "（清掉上一版分类文件 " + removed + " 个）");
    }

    private static void print(Result r, Path target, boolean write) {
        Counts c = r.counts();
        System.out.println("扫描笔记: " + c.scanned() + " 篇，进快照: " + c.exportedNotes()
                + " 篇，块: " + c.exportedBlocks() + " 个");
        System.out.println("跳过 - 可见性不是 ai: " + c.skipVisibility()
                + "，加密: " + c.skipEncrypted()
                + "，已删除: " + c.skipDeleted()
                + "，没有可导出的块: " + c.skipNoBlocks());
        System.out.println("剔除 - 已废弃/归档块: " + c.dropRestrictedBlocks()
                + " 个，high 块: " + c.dropHighBlocks()
                + " 个，敏感标记: " + c.secretMarks() + " 处");
        for (ExportNote note : r.notes()) {
            System.out.println("  " + note.key() + "  [" + note.domain() + "/" + note.topic() + "]  "
                    + note.blocks().size() + " 块");
        }
        System.out.println("导出目录: " + target + (write ? "（写盘）" : "（dry-run，不落盘）"));
    }

    /** --out 指到笔记库或安装目录，就等于让导出物躺在 scanAllNotes 的扫描范围里，坚决拒绝。 */
    public static boolean isNoteBase(Path target) {
        return Files.isDirectory(target.resolve("notes")) || Files.isRegularFile(target.resolve("fastpig.db"));
    }

    /** 空格写法的那个值：跟都没跟上就是缺参。 */
    private static String next(String[] args, int index, String flag) {
        if (index >= args.length) {
            System.err.println(flag + " 缺少参数值");
            System.exit(2);
        }
        return args[index];
    }

    /** 从笔记文件算出快照内容，不写盘也不碰索引，便于单测直接喂一批 NoteDto。 */
    public static Result select(List<NoteDto> notes) {
        List<NoteDto> sorted = new ArrayList<>(notes);
        sorted.sort(Comparator.comparing(n -> n == null || n.key == null ? "" : n.key));

        List<ExportNote> out = new ArrayList<>();
        int scanned = 0, skipDeleted = 0, skipEncrypted = 0, skipVisibility = 0, skipNoBlocks = 0,
                dropRestricted = 0, secretMarks = 0, blocks = 0, dropHigh = 0;

        for (NoteDto note : sorted) {
            if (note == null || note.key == null || note.key.isBlank()) {
                continue;
            }
            scanned++;
            if (note.deleted) {
                skipDeleted++;
                continue;
            }
            if (note.encrypted) {
                skipEncrypted++;
                continue;
            }
            if (!NoteDto.VISIBILITY_AI.equals(note.effectiveVisibility())) {
                skipVisibility++;
                continue;
            }
            String body = note.bodyMd == null ? "" : note.bodyMd;

            List<ExportBlock> kept = new ArrayList<>();
            for (KnowledgeBlock doc : IndexBlocks.of(note)) {
                // 笔记名文档代表整篇，它在这份快照里就是那篇 by-topic 正文，不占一行
                if (IndexBlocks.isNoteDoc(doc)) {
                    continue;
                }
                if (BlockStatus.isRestricted(doc.meta().status())) {
                    dropRestricted++;
                    continue;
                }
                // high 仍留在索引里给人档位搜，但快照是给 AI 的，必须在这里再挡一次
                if (BlockMeta.SENS_HIGH.equals(doc.meta().sensitivity())) {
                    dropHigh++;
                    continue;
                }
                kept.add(toExportBlock(note, doc));
            }
            if (kept.isEmpty()) {
                skipNoBlocks++;
                continue;
            }
            secretMarks += BlockSensitivity.secretIdLines(body).size();
            blocks += kept.size();
            out.add(new ExportNote(note.key, note.title, note.desc, note.domain, note.topic,
                    note.noteType, note.layer, sourceOf(note), note.updatedAt, aiBody(note, body), kept));
        }
        return new Result(out, new Counts(scanned, out.size(), blocks, skipDeleted, skipEncrypted,
                skipVisibility, skipNoBlocks, dropRestricted, secretMarks, dropHigh));
    }

    private static ExportBlock toExportBlock(NoteDto note, KnowledgeBlock doc) {
        return new ExportBlock(doc.id(), note.key, IndexBlocks.descOf(note),
                SensitiveMask.forAi(doc.title()), SensitiveMask.forAi(doc.pathText()),
                doc.meta().status(), note.domain, note.topic, note.noteType,
                note.layer, sourceOf(note), doc.startLine(), doc.endLine(),
                SensitiveMask.forAi(doc.body()));
    }

    /** 与 AI 档位命中笔记名文档时同一条路：整篇正文，再按同一套规则逐行剔除、逐规则打码。 */
    private static String aiBody(NoteDto note, String body) {
        List<KnowledgeBlock> knowledge = new DefaultChunker().chunk(note.key, note.desc, body,
                ChunkProfile.forNote(note.noteType, note.layer));
        return SensitiveMask.forAi(IndexBlocks.bodyForAi(body, knowledge));
    }

    private static String sourceOf(NoteDto note) {
        return "notes/" + note.key + "/note.md";
    }

    /** 写三个产物，返回清掉的上一版分类文件数。 */
    public static int write(Path out, Path base, Result result) throws IOException {
        Path topicDir = out.resolve(TOPIC_DIR);
        int removed = deleteTree(topicDir);
        Files.createDirectories(topicDir);

        Map<String, List<ExportNote>> byTopic = new LinkedHashMap<>();
        for (ExportNote note : result.notes()) {
            String dir = sanitize(note.domain());
            String file = sanitize(note.topic()) + ".md";
            byTopic.computeIfAbsent(dir + "/" + file, k -> new ArrayList<>()).add(note);
        }
        List<String> topicFiles = new ArrayList<>(byTopic.keySet());
        topicFiles.sort(Comparator.naturalOrder());

        List<TopicFile> topicEntries = new ArrayList<>();
        for (String relative : topicFiles) {
            List<ExportNote> notes = byTopic.get(relative);
            int noteBlocks = notes.stream().mapToInt(n -> n.blocks().size()).sum();
            Files.createDirectories(out.resolve(TOPIC_DIR).resolve(relative).getParent());
            Files.writeString(out.resolve(TOPIC_DIR).resolve(relative), renderTopic(notes), StandardCharsets.UTF_8);
            topicEntries.add(new TopicFile(sanitize(notes.get(0).domain()), sanitize(notes.get(0).topic()),
                    notes.size(), noteBlocks, TOPIC_DIR + "/" + relative));
        }

        StringBuilder jsonl = new StringBuilder();
        for (ExportNote note : result.notes()) {
            for (ExportBlock block : note.blocks()) {
                jsonl.append(GSON.toJson(block)).append('\n');
            }
        }
        Files.writeString(out.resolve(BLOCKS), jsonl.toString(), StandardCharsets.UTF_8);

        List<NoteEntry> noteEntries = new ArrayList<>();
        for (ExportNote note : result.notes()) {
            String relative = sanitize(note.domain()) + "/" + sanitize(note.topic()) + ".md";
            noteEntries.add(new NoteEntry(note.key(), note.title(), note.desc(), note.domain(), note.topic(),
                    note.type(), note.layer(), note.source(), TOPIC_DIR + "/" + relative,
                    note.blocks().size(), note.updatedAt()));
        }
        Manifest manifest = new Manifest(Instant.now().toString(), base.toAbsolutePath().toString(),
                new Rule(NoteDto.VISIBILITY_AI,
                        List.of(BlockMeta.STATUS_DEPRECATED, BlockMeta.STATUS_ARCHIVED),
                        BlockIdCodec.SENSITIVITY_SECRET + "," + BlockMeta.SENS_HIGH, false, false,
                        "IndexBlocks.of(note)", "IndexBlocks.bodyForAi(body, chunker.chunk(note)) + SensitiveMask",
                        "以 " + IndexBlocks.NOTE_SUFFIX + " 结尾的文档代表整篇，落在 by-topic 正文里"),
                result.counts(), topicEntries, noteEntries);
        Files.writeString(out.resolve(MANIFEST), PRETTY.toJson(manifest) + "\n", StandardCharsets.UTF_8);
        return removed;
    }

    private static String renderTopic(List<ExportNote> notes) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(notes.get(0).domain()).append(" / ").append(notes.get(0).topic()).append("\n\n");
        sb.append("<!-- FastPig SnapshotExporter 生成，请勿手改：下次导出会整个重写这个目录 -->\n\n");
        for (ExportNote note : notes) {
            sb.append("<!-- note=").append(note.key())
                    .append(" | source=").append(note.source())
                    .append(" | desc=").append(note.desc())
                    .append(" | updatedAt=").append(Instant.ofEpochMilli(note.updatedAt()))
                    .append(" -->\n\n");
            sb.append(note.body().strip()).append("\n\n---\n\n");
        }
        return sb.toString();
    }

    /** 分类名来自可手工编辑的 front matter，先去掉路径分隔与控制字符，别让一篇笔记把文件写到目录外。 */
    static String sanitize(String value) {
        String v = value == null ? "" : value.strip();
        StringBuilder sb = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char ch = v.charAt(i);
            if (ch == '/' || ch == '\\' || ch == ':' || ch == '*' || ch == '?' || ch == '"'
                    || ch == '<' || ch == '>' || ch == '|' || ch < 0x20) {
                sb.append('_');
            } else {
                sb.append(ch);
            }
        }
        String name = sb.toString().replace(".", "_").trim();
        if (name.length() > 80) {
            name = name.substring(0, 80);
        }
        return name.isEmpty() ? "未分类" : name;
    }

    /** 只删快照自己写的目录：分类或主题改了名，旧文件得跟着消失，否则下线的知识还在被读到。 */
    private static int deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return 0;
        }
        List<Path> paths = new ArrayList<>();
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(paths::add);
        }
        int deleted = 0;
        for (Path p : paths) {
            if (Files.isRegularFile(p)) {
                deleted++;
            }
            Files.deleteIfExists(p);
        }
        return deleted;
    }
}
