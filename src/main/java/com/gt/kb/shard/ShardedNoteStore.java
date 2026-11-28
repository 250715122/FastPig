package com.gt.kb.shard;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.repo.BlockLocation;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v2 分片目录的读写：{@code notes/<key>/_meta.yaml} + 若干 {@code 0010.md} 分片 + {@code assets/}。
 *
 * 正文的唯一真相仍是磁盘上的分片文件：按 {@code _meta.yaml} 的 {@code shards} 顺序直接拼接
 * 就是整篇正文，不加分隔符，因此 {@code load -> save} 逐字稳定，块行号也不会漂移。
 *
 * 保存顺序固定为「变化的分片 → .manifest.json → _meta.yaml → 删旧分片」：
 * 元数据最后落盘，读取方以元数据里的分片清单为准，中途崩溃最多留下一批没人引用的旧分片。
 * 私密笔记不走这里，仍保持 v1 单文件（密文无法按知识块切分）。
 */
public class ShardedNoteStore {

    private static final Logger logger = LogManager.getLogger(ShardedNoteStore.class);
    public static final String NOTE_FILE_NAME = "note.md";
    private static final String ASSETS_DIR_NAME = "assets";
    private static final Pattern ASSET_REF_PATTERN = Pattern.compile("!\\[.*?\\]\\(assets/([^)]+)\\)");
    private static final Pattern SHARD_NAME_PATTERN = Pattern.compile("^\\d{4}(?:-\\d+)?$");
    /** 同步冲突产生的旁路文件，既不在分片清单里，也不能按孤儿分片删掉。 */
    private static final Pattern CONFLICT_FILE_PATTERN = Pattern.compile(".+\\.conflict-.+\\.md$");

    private final Path notesDir;
    private final Map<Path, Object> locks = new ConcurrentHashMap<>();

    public ShardedNoteStore(Path notesDir) {
        this.notesDir = notesDir;
    }

    public static boolean isSharded(Path folder) {
        return folder != null && Files.isRegularFile(folder.resolve(NoteMeta.FILE_NAME));
    }

    public Path getNotesDir() {
        return notesDir;
    }

    /** 读整篇：元数据 + 按清单拼接分片。分片缺失直接失败，不返回半篇正文。 */
    public NoteDto load(Path folder) throws IOException {
        NoteMeta meta = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME));
        if (meta.format > StorageFormat.SUPPORTED_MAX) {
            throw new IOException("笔记格式 " + meta.format + " 高于本机支持的上限 "
                    + StorageFormat.SUPPORTED_MAX + "，请升级客户端: " + folder);
        }
        StringBuilder body = new StringBuilder();
        synchronized (lockFor(folder)) {
            for (String name : meta.shards) {
                Path shard = folder.resolve(shardFileName(name));
                if (!Files.isRegularFile(shard)) {
                    throw new IOException("分片缺失: " + shard);
                }
                body.append(Files.readString(shard, StandardCharsets.UTF_8));
            }
        }
        NoteDto note = meta.toDto();
        note.bodyMd = body.toString();
        note.folderPath = folder.toString();
        return note;
    }

    public String loadBody(Path folder) throws IOException {
        return load(folder).bodyMd;
    }

    /**
     * 保存整篇。分片内容没有变化的直接跳过写盘（对比 .manifest.json 里的哈希），
     * 日常改一块通常只重写一个分片。
     */
    public void save(NoteDto note, Path folder) {
        if (note == null || note.key == null || note.key.isEmpty()) {
            throw new IllegalArgumentException("笔记 key 不能为空");
        }
        if (note.encrypted) {
            throw new IllegalArgumentException("私密笔记必须保持 v1 单文件格式: " + note.key);
        }
        synchronized (lockFor(folder)) {
            try {
                Files.createDirectories(folder);
                doSave(note, folder);
            } catch (IOException e) {
                throw new RuntimeException("保存分片笔记失败: " + note.key + ", " + e.getMessage(), e);
            }
        }
    }

    private void doSave(NoteDto note, Path folder) throws IOException {
        Path metaFile = folder.resolve(NoteMeta.FILE_NAME);
        NoteMeta old = Files.isRegularFile(metaFile) ? NoteMeta.read(metaFile) : null;
        if (old != null && old.format > StorageFormat.SUPPORTED_MAX) {
            throw new IOException("笔记格式 " + old.format + " 高于本机支持的上限，拒绝覆盖: " + folder);
        }
        ShardManifest oldManifest = ShardManifest.read(folder);
        ShardPolicy policy = note.shardPolicy == null || note.shardPolicy.isBlank()
                ? ShardPolicy.forNote(note.noteType, note.layer)
                : ShardPolicy.of(note.shardPolicy);
        int capKb = policy == ShardPolicy.YEAR
                ? AppConfig.getInstance().getInt(ConfigKeys.KB_SHARD_LOG_MAX_KB)
                : AppConfig.getInstance().getInt(ConfigKeys.KB_SHARD_MAX_KB);
        int maxBlocks = AppConfig.getInstance().getInt(ConfigKeys.KB_SHARD_MAX_BLOCKS);
        List<String> order = old == null ? List.of() : old.shards;
        Map<String, String> previousBlockShard = oldManifest == null ? Map.of() : oldManifest.blockShards();

        ShardPlanner.Plan plan = ShardPlanner.plan(note.key, note.desc, note.noteType, note.layer,
                note.bodyMd == null ? "" : note.bodyMd, policy, order, previousBlockShard,
                Math.max(8, capKb) * 1024, maxBlocks);

        ShardManifest manifest = new ShardManifest();
        manifest.metaVersion = note.version;
        Set<String> written = new LinkedHashSet<>();
        for (ShardPlanner.PlannedShard shard : plan.shards()) {
            validateShardName(shard.name());
            written.add(shard.name());
            String hash = ShardFiles.sha256(shard.text());
            Path file = folder.resolve(shardFileName(shard.name()));
            ShardManifest.ShardInfo previous = oldManifest == null ? null : oldManifest.shards.get(shard.name());
            boolean unchanged = previous != null && hash.equals(previous.hash) && Files.isRegularFile(file);
            if (!unchanged) {
                ShardFiles.atomicWrite(file, shard.text());
            }
            ShardManifest.ShardInfo info = new ShardManifest.ShardInfo();
            info.hash = hash;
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

        NoteMeta meta = NoteMeta.from(note);
        meta.shardPolicy = policy;
        meta.shards = new ArrayList<>(written);
        meta.preamble = plan.preamble();
        meta.deletedBlocks = mergeTombstones(old, oldManifest, plan);
        // 元数据最后写：读方以它列出的清单为准
        meta.write(metaFile);

        // 旧分片与 v1 单文件在新元数据落盘之后才删，崩溃时最多留下无人引用的副本。
        // 按目录扫而不是只删旧清单里的名字：上次崩溃/中断留下的清单外分片也一并清掉。
        pruneUnlistedShards(folder, written);
        deleteQuietly(folder.resolve(NOTE_FILE_NAME));

        cleanupUnusedAssets(folder, note.bodyMd);
        logger.info("[ShardedNoteStore] 已保存分片笔记: {} 分片={} 块={}", note.key,
                written.size(), manifest.blocks.size());
    }

    /**
     * 墓碑：上次目录里有、这次没有的块记为删除；重新出现的块把旧墓碑摘掉。
     * 只用于跨设备块级合并，不影响本地读取。
     */
    private List<String> mergeTombstones(NoteMeta old, ShardManifest manifest, ShardPlanner.Plan plan) {
        long now = System.currentTimeMillis();
        long cutoff = now - AppConfig.getInstance().getInt(ConfigKeys.KB_TOMBSTONE_DAYS) * 86_400_000L;
        Map<String, Long> tombstones = new LinkedHashMap<>();
        if (old != null) {
            for (String entry : old.deletedBlocks) {
                int at = entry.lastIndexOf('@');
                if (at <= 0) {
                    continue;
                }
                try {
                    long ts = Long.parseLong(entry.substring(at + 1));
                    if (ts >= cutoff) {
                        tombstones.put(entry.substring(0, at), ts);
                    }
                } catch (NumberFormatException ignored) {
                    // 手工改坏的墓碑条目直接丢弃
                }
            }
        }
        Set<String> alive = plan.blockShard().keySet();
        if (manifest != null) {
            for (String oldId : manifest.blocks.keySet()) {
                if (!alive.contains(oldId)) {
                    tombstones.putIfAbsent(oldId, now);
                }
            }
        }
        tombstones.keySet().removeAll(alive);
        List<String> out = new ArrayList<>(tombstones.size());
        for (Map.Entry<String, Long> e : tombstones.entrySet()) {
            out.add(e.getKey() + "@" + e.getValue());
        }
        return out;
    }

    /**
     * 按块 ID 定位。优先用本机 manifest；manifest 丢失时按分片文件的实际行数反推，
     * 而不是重新规划——重新规划的落片结果可能和磁盘上的不一致。
     *
     * 行号沿用 {@link BlockLocation} 的口径（相对整篇正文），file 指向所在分片。
     */
    public Optional<BlockLocation> locate(Path folder, String blockId) {
        String id = knowledgeId(blockId);
        if (id.isEmpty() || !isSharded(folder)) {
            return Optional.empty();
        }
        synchronized (lockFor(folder)) {
            try {
                NoteMeta meta = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME));
                if (meta.format > StorageFormat.SUPPORTED_MAX) {
                    return Optional.empty();
                }
                ShardManifest manifest = ShardManifest.read(folder);
                if (manifest != null) {
                    ShardManifest.BlockInfo info = manifest.blocks.get(id);
                    if (info != null && info.shard != null && !info.shard.isEmpty()) {
                        return Optional.of(new BlockLocation(meta.key,
                                folder.resolve(shardFileName(info.shard)), id,
                                info.bodyStart, info.bodyEnd));
                    }
                }
                String body = loadBody(folder);
                KnowledgeBlock block = new com.gt.kb.chunk.DefaultChunker()
                        .chunk(meta.key, meta.desc, body,
                                com.gt.kb.chunk.ChunkProfile.forNote(meta.noteType, meta.layer))
                        .stream().filter(b -> b.id().equals(id)).findFirst().orElse(null);
                if (block == null) {
                    return Optional.empty();
                }
                String shard = shardAtBodyLine(folder, meta, block.startLine());
                if (shard == null) {
                    return Optional.empty();
                }
                return Optional.of(new BlockLocation(meta.key, folder.resolve(shardFileName(shard)), id,
                        block.startLine(), block.endLine()));
            } catch (IOException e) {
                logger.warn("[ShardedNoteStore] 定位块失败: {} - {}", id, e.getMessage());
                return Optional.empty();
            }
        }
    }

    /** 找出正文第 bodyLine 行实际落在哪个分片：读每个分片的行数累加，不依赖 manifest。 */
    private String shardAtBodyLine(Path folder, NoteMeta meta, int bodyLine) throws IOException {
        int line = 1;
        for (String name : meta.shards) {
            Path file = folder.resolve(shardFileName(name));
            if (!Files.isRegularFile(file)) {
                continue;
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            int lines = countBodyLines(text);
            if (bodyLine < line + lines) {
                return name;
            }
            line += lines;
        }
        return meta.shards.isEmpty() ? null : meta.shards.get(meta.shards.size() - 1);
    }

    /** 一段分片文本覆盖的正文行数：行尾符（LF、CRLF 或孤立 CR）算在前一行，最后一行没有行尾符也算一行。 */
    static int countBodyLines(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int breaks = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                breaks++;
            } else if (c == '\r') {
                breaks++;
                if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
            }
        }
        char last = text.charAt(text.length() - 1);
        return last == '\n' || last == '\r' ? breaks : breaks + 1;
    }

    /** 整篇正文写回并重排分片；元数据其余字段保持不动（与 v1 saveNoteText 口径一致）。 */
    public void saveBody(Path folder, String text) {
        synchronized (lockFor(folder)) {
            NoteDto note;
            try {
                note = load(folder);
            } catch (IOException e) {
                throw new RuntimeException("读取分片笔记失败: " + folder + ", " + e.getMessage(), e);
            }
            note.bodyMd = text == null ? "" : text;
            save(note, folder);
        }
    }

    /** 编辑器视图：all=整篇；年份=只拼该年的分片。 */
    public String loadView(Path folder, String view) throws IOException {
        if (view == null || view.isBlank() || "all".equalsIgnoreCase(view)) {
            return loadBody(folder);
        }
        NoteMeta meta = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME));
        if (meta.format > StorageFormat.SUPPORTED_MAX) {
            throw new IOException("笔记格式高于本机支持的上限: " + folder);
        }
        StringBuilder body = new StringBuilder();
        for (String name : meta.shards) {
            if (name.equals(view) || name.startsWith(view + "-")) {
                Path shard = folder.resolve(shardFileName(name));
                if (!Files.isRegularFile(shard)) {
                    throw new IOException("分片缺失: " + shard);
                }
                body.append(Files.readString(shard, StandardCharsets.UTF_8));
            }
        }
        return body.toString();
    }

    /** 各分片原文，按 meta.shards 顺序。编辑器预览按分片分段用；分片缺失返回 null，调用方回退。 */
    public List<String> shardTexts(Path folder) throws IOException {
        NoteMeta meta = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME));
        if (meta.format > StorageFormat.SUPPORTED_MAX) {
            return null;
        }
        List<String> out = new ArrayList<>(meta.shards.size());
        for (String name : meta.shards) {
            Path shard = folder.resolve(shardFileName(name));
            if (!Files.isRegularFile(shard)) {
                return null;
            }
            out.add(Files.readString(shard, StandardCharsets.UTF_8));
        }
        return out;
    }

    /**
     * 预览分片窗口：编辑区文本与磁盘分片逐字一致时，返回覆盖光标的 [start, end) 字符区间。
     *
     * 编辑区文本 = 首行「key desc」+ 正文，正文起点取第一个换行之后；对不上就返回 null，
     * 由调用方回退到 H1 分节。只认逐字一致，不做近似行号换算——编辑中还没落盘时
     * 行数已经变了，按旧边界截会截出半块。
     */
    public static int[] previewRange(String fullMd, int caretPos, List<String> shards) {
        if (fullMd == null || shards == null || shards.isEmpty()) {
            return null;
        }
        int firstNl = fullMd.indexOf('\n');
        int bodyOffset = firstNl + 1;
        if (firstNl < 0 || caretPos < bodyOffset) {
            return null;
        }
        String body = fullMd.substring(bodyOffset);
        StringBuilder concat = new StringBuilder();
        for (String s : shards) {
            concat.append(s == null ? "" : s);
        }
        int shift = 0;
        if (!body.contentEquals(concat)) {
            // 正文首行是空行时，首行「key desc」会把分片开头那个换行吃掉
            if (concat.length() == body.length() + 1 && concat.charAt(0) == '\n'
                    && body.contentEquals(concat.substring(1))) {
                shift = 1;
            } else {
                return null;
            }
        }
        int caret = caretPos - bodyOffset + shift;
        int pos = 0;
        for (int i = 0; i < shards.size(); i++) {
            int len = shards.get(i) == null ? 0 : shards.get(i).length();
            int end = pos + len;
            if (caret < end || i == shards.size() - 1) {
                int start = Math.max(bodyOffset, bodyOffset + pos - shift);
                int stop = Math.min(fullMd.length(), bodyOffset + end - shift);
                return start < stop ? new int[]{start, stop} : null;
            }
            pos = end;
        }
        return null;
    }

    /**
     * 视图编辑保存：把视图文本按分片边界拼回整篇再走整篇保存。
     * 视图必须与分片边界对齐（loadView 的返回值），不做跨年片段替换。
     */
    public void saveView(Path folder, String view, String text) {
        if (view == null || view.isBlank() || "all".equalsIgnoreCase(view)) {
            saveBody(folder, text);
            return;
        }
        synchronized (lockFor(folder)) {
            try {
                NoteMeta meta = NoteMeta.read(folder.resolve(NoteMeta.FILE_NAME));
                StringBuilder prefix = new StringBuilder();
                StringBuilder suffix = new StringBuilder();
                boolean inView = false;
                boolean seenView = false;
                for (String name : meta.shards) {
                    boolean hit = name.equals(view) || name.startsWith(view + "-");
                    if (hit && !inView) {
                        inView = true;
                        seenView = true;
                    } else if (!hit && inView) {
                        inView = false;
                    }
                    if (inView) {
                        continue;
                    }
                    Path shard = folder.resolve(shardFileName(name));
                    if (!Files.isRegularFile(shard)) {
                        throw new IOException("分片缺失: " + shard);
                    }
                    String part = Files.readString(shard, StandardCharsets.UTF_8);
                    if (!seenView) {
                        prefix.append(part);
                    } else {
                        suffix.append(part);
                    }
                }
                if (!seenView) {
                    throw new IllegalArgumentException("视图不存在: " + view);
                }
                saveBody(folder, prefix + (text == null ? "" : text) + suffix);
            } catch (IOException e) {
                throw new RuntimeException("保存分片视图失败: " + folder + ", " + e.getMessage(), e);
            }
        }
    }

    // ==================== 内部 ====================

    /** 删掉目录里清单外的数字命名分片；冲突副本与 note.md 不在此处理。 */
    private void pruneUnlistedShards(Path folder, Set<String> written) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder, "*.md")) {
            for (Path file : stream) {
                String name = file.getFileName().toString();
                String base = name.substring(0, name.length() - 3);
                if (written.contains(base) || isConflictFile(name)) {
                    continue;
                }
                if (SHARD_NAME_PATTERN.matcher(base).matches()) {
                    deleteQuietly(file);
                }
            }
        } catch (IOException e) {
            logger.warn("[ShardedNoteStore] 清理清单外分片失败: {} - {}", folder, e.getMessage());
        }
    }

    private void cleanupUnusedAssets(Path folder, String body) {
        Path assetsDir = folder.resolve(ASSETS_DIR_NAME);
        if (!Files.isDirectory(assetsDir)) {
            return;
        }
        Set<String> referenced = new HashSet<>();
        if (body != null && !body.isEmpty()) {
            Matcher matcher = ASSET_REF_PATTERN.matcher(body);
            while (matcher.find()) {
                referenced.add(matcher.group(1));
            }
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(assetsDir)) {
            for (Path file : stream) {
                if (Files.isRegularFile(file) && !referenced.contains(file.getFileName().toString())) {
                    Files.delete(file);
                    logger.info("[ShardedNoteStore] 已清理未引用图片: {}", file.getFileName());
                }
            }
        } catch (IOException e) {
            logger.error("[ShardedNoteStore] 清理未引用图片失败: {}", e.getMessage());
        }
    }

    private Object lockFor(Path folder) {
        return locks.computeIfAbsent(folder.toAbsolutePath().normalize(), k -> new Object());
    }

    private static String shardFileName(String name) {
        return name + ".md";
    }

    private static void validateShardName(String name) {
        if (name == null || !SHARD_NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalStateException("非法分片名: " + name);
        }
    }

    private static String knowledgeId(String blockId) {
        if (blockId == null) {
            return "";
        }
        int sep = blockId.indexOf('#');
        return (sep < 0 ? blockId : blockId.substring(0, sep)).strip();
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            logger.warn("[ShardedNoteStore] 删除旧文件失败: {} - {}", file, e.getMessage());
        }
    }

    /** 同步用：这个文件名是分片清单之外的冲突副本。 */
    public static boolean isConflictFile(String fileName) {
        return CONFLICT_FILE_PATTERN.matcher(fileName).matches();
    }
}