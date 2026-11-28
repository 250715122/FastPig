package com.gt.kb.shard;

import com.gt.kb.chunk.ChunkProfile;
import com.gt.kb.chunk.DefaultChunker;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.model.KnowledgeBlock;

import java.nio.charset.StandardCharsets;
import java.time.Year;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 分片规划：把整篇正文按知识块边界装进分片，并给出每个块落在哪个分片、行号多少。
 *
 * 纯函数，不碰磁盘，便于单测。两条核心约束：
 * <ul>
 *   <li>分片文本按顺序直接拼接就是整篇正文，不加任何分隔符——分片边界落在行边界上，
 *       每行自带的换行符（LF、CRLF 或孤立 CR）留在前一片末尾，所以拼回来逐字一致。</li>
 *   <li>单个块本身超过上限时允许按行拆到多片（日志整篇一个块时这是唯一可行的分片方式），
 *       否则坚果云会拒收超过约 80KB 的文件。</li>
 * </ul>
 *
 * 名字分配：size 策略用 4 位数字、间隔 10，中间不够插时整组重排为 10 的步长；
 * year 策略用 {@code yyyy} 与 {@code yyyy-n}。
 */
public final class ShardPlanner {

    public static final int NAME_STEP = 10;

    private static final Pattern YEAR_HEADING = Pattern.compile("^#{1,6}\\s+.*?((?:19|20)\\d{2})");
    private static final Pattern YEAR_AT_START = Pattern.compile(
            "^\\s*(?:[-*+>]\\s*)?\\[?((?:19|20)\\d{2})(?=[-/.年\\s])");
    private static final Pattern SHARD_SIZE_NAME = Pattern.compile("^\\d{4}$");
    private static final Pattern SHARD_YEAR_NAME = Pattern.compile("^(\\d{4})(?:-(\\d+))?$");

    private ShardPlanner() {
    }

    public record Placement(String blockId, String shard, int shardStart, int shardEnd,
                            int bodyStart, int bodyEnd, String hash) {
    }

    public record PlannedShard(String name, String text, int bodyStart, int bodyEnd) {
    }

    public record Plan(List<PlannedShard> shards, List<Placement> blocks, String preamble,
                       Map<String, String> blockShard, String body, boolean renumbered) {
    }

    /** 一段连续行，属于同一个知识块或前导散文。 */
    private record Unit(String blockId, List<Piece> pieces) {
        int bytes() {
            int n = 0;
            for (Piece p : pieces) {
                n += p.bytes;
            }
            return n;
        }
    }

    /** 一行（或超长行被切开后的一段），text 已包含行尾换行符（若原文有）。 */
    private record Piece(String text, int line, int bytes) {
    }

    private static final class Bucket {
        String name;
        final List<Unit> units = new ArrayList<>();

        Bucket(String name) {
            this.name = name;
        }

        int bytes() {
            int n = 0;
            for (Unit u : units) {
                n += u.bytes();
            }
            return n;
        }
    }

    private static final class ShardOut {
        String name;
        final StringBuilder text = new StringBuilder();
        int bodyStart;
        int bodyEnd;

        void append(Piece p) {
            if (text.length() == 0) {
                bodyStart = p.line + 1;
            }
            text.append(p.text);
            bodyEnd = p.line + 1;
        }

        int bytes() {
            return text.toString().getBytes(StandardCharsets.UTF_8).length;
        }
    }

    public static Plan plan(String noteKey, String noteDesc, String noteType, String layer,
                            String body, ShardPolicy policy, List<String> previousOrder,
                            Map<String, String> previousBlockShard, int maxBytes, int maxBlocks) {
        String text = body == null ? "" : body;
        int cap = Math.max(1024, maxBytes);
        int capBlocks = Math.max(1, maxBlocks);
        List<String> chunks = ShardFiles.lineChunks(text);
        String[] lines = new String[chunks.size()];
        for (int i = 0; i < lines.length; i++) {
            lines[i] = ShardFiles.stripEol(chunks.get(i));
        }
        List<KnowledgeBlock> blocks = text.isBlank() ? List.of()
                : new DefaultChunker().chunk(noteKey, noteDesc, text,
                        ChunkProfile.forNote(noteType, layer));
        List<Unit> units = units(chunks, blocks, cap);
        List<String> prior = filterNames(previousOrder, policy);

        if (units.isEmpty()) {
            String name = prior.isEmpty()
                    ? (policy == ShardPolicy.YEAR ? String.valueOf(Year.now().getValue()) : "0010")
                    : prior.get(0);
            return new Plan(List.of(new PlannedShard(name, "", 1, 0)), List.of(),
                    name, Map.of(), text, false);
        }

        List<ShardOut> shards = policy == ShardPolicy.YEAR
                ? planYear(lines, units, cap)
                : planSize(units, cap, capBlocks, prior,
                        previousBlockShard == null ? Map.of() : previousBlockShard);

        boolean renumber = shards.stream().anyMatch(s -> s.name == null);
        if (renumber) {
            for (int i = 0; i < shards.size(); i++) {
                shards.get(i).name = formatSizeName((i + 1) * NAME_STEP);
            }
        }

        List<PlannedShard> out = new ArrayList<>(shards.size());
        for (ShardOut s : shards) {
            out.add(new PlannedShard(s.name, s.text.toString(), s.bodyStart, s.bodyEnd));
        }
        List<Placement> placements = placements(blocks, out);
        Map<String, String> blockShard = new LinkedHashMap<>();
        for (Placement p : placements) {
            blockShard.put(p.blockId(), p.shard());
        }
        String preamble = out.isEmpty() ? "" : shardAt(out, 1);
        return new Plan(out, placements, preamble, blockShard, text, renumber);
    }

    // ==================== size 策略 ====================

    private static List<ShardOut> planSize(List<Unit> units, int maxBytes, int maxBlocks,
                                           List<String> prior, Map<String, String> previousBlockShard) {
        List<Bucket> buckets = new ArrayList<>();
        Map<String, Integer> priorIndex = new LinkedHashMap<>();
        for (String name : prior) {
            priorIndex.put(name, buckets.size());
            buckets.add(new Bucket(name));
        }
        if (buckets.isEmpty()) {
            buckets.add(new Bucket(null));
        }

        int cursor = 0;
        for (Unit unit : units) {
            int target = cursor;
            if (unit.blockId != null) {
                String priorShard = previousBlockShard.get(unit.blockId);
                Integer idx = priorShard == null ? null : priorIndex.get(priorShard);
                if (idx != null && idx >= cursor) {
                    target = idx;
                    cursor = idx;
                }
            }
            Bucket bucket = buckets.get(target);
            if (!bucket.units.isEmpty()
                    && (bucket.bytes() + unit.bytes() > maxBytes || bucket.units.size() >= maxBlocks)) {
                Bucket fresh = new Bucket(null);
                buckets.add(target + 1, fresh);
                target++;
                cursor = target;
                bucket = fresh;
            }
            bucket.units.add(unit);
        }

        assignBucketNames(buckets);
        // 名字间隙被插满时 between 返回 null；这里必须整组重排，
        // 否则 null 名的桶会在下面被跳过，正文直接丢一段。
        boolean unnamed = buckets.stream().anyMatch(b -> b.name == null && !b.units.isEmpty());
        if (unnamed) {
            int seq = 1;
            for (Bucket b : buckets) {
                if (!b.units.isEmpty()) {
                    b.name = formatSizeName(seq++ * NAME_STEP);
                }
            }
        }
        List<ShardOut> shards = new ArrayList<>();
        for (int i = 0; i < buckets.size(); i++) {
            Bucket bucket = buckets.get(i);
            if (bucket.units.isEmpty() || bucket.name == null) {
                continue;
            }
            String upper = nextBucketName(buckets, i);
            shards.addAll(renderUnits(bucket, upper, maxBytes, maxBlocks));
        }
        return shards;
    }

    private static List<ShardOut> renderUnits(Bucket bucket, String upperBound, int maxBytes, int maxBlocks) {
        List<ShardOut> out = new ArrayList<>();
        ShardOut current = null;
        int blocksInShard = 0;
        for (Unit unit : bucket.units) {
            if (current != null && blocksInShard >= maxBlocks) {
                current = null;
            }
            for (Piece piece : unit.pieces) {
                while (true) {
                    if (current == null) {
                        current = newShard(out, bucket.name, upperBound);
                        blocksInShard = 0;
                    }
                    if (current.text.length() == 0 || current.bytes() + piece.bytes <= maxBytes) {
                        current.append(piece);
                        break;
                    }
                    current = null;
                }
            }
            if (current != null) {
                blocksInShard++;
            }
        }
        return out;
    }

    private static ShardOut newShard(List<ShardOut> out, String bucketName, String upperBound) {
        ShardOut shard = new ShardOut();
        if (out.isEmpty()) {
            shard.name = bucketName;
        } else {
            String last = out.get(out.size() - 1).name;
            shard.name = NameAllocator.between(last, upperBound);
        }
        out.add(shard);
        return shard;
    }

    private static void assignBucketNames(List<Bucket> buckets) {
        // 先保留原有名字，再给新增桶在相邻名字之间插空
        for (int i = 0; i < buckets.size(); i++) {
            Bucket b = buckets.get(i);
            if (b.units.isEmpty() || b.name != null) {
                continue;
            }
            String prev = null;
            for (int j = i - 1; j >= 0; j--) {
                if (buckets.get(j).name != null) {
                    prev = buckets.get(j).name;
                    break;
                }
            }
            String next = null;
            for (int j = i + 1; j < buckets.size(); j++) {
                if (buckets.get(j).name != null) {
                    next = buckets.get(j).name;
                    break;
                }
            }
            b.name = prev == null ? "0010" : NameAllocator.between(prev, next);
        }
    }

    private static String nextBucketName(List<Bucket> buckets, int index) {
        for (int j = index + 1; j < buckets.size(); j++) {
            if (buckets.get(j).name != null) {
                return buckets.get(j).name;
            }
        }
        return null;
    }

    // ==================== year 策略 ====================

    private record Segment(int year, int from, int to) {
    }

    private static List<ShardOut> planYear(String[] lines, List<Unit> units, int maxBytes) {
        boolean[] inCode = DefaultChunker.markCode(lines);
        List<Segment> segments = yearSegments(lines, inCode);
        if (segments.isEmpty()) {
            List<Bucket> buckets = new ArrayList<>();
            Bucket only = new Bucket("0010");
            only.units.addAll(units);
            buckets.add(only);
            return renderUnits(only, null, maxBytes, Integer.MAX_VALUE);
        }
        // 第一个年份标题之前的内容（标题、块 ID 行等）并入第一段，
        // 否则按年份切出来的分片拼回去会丢掉开头，load 与 save 不再逐字一致。
        if (segments.get(0).from > 0) {
            Segment first = segments.get(0);
            segments.set(0, new Segment(first.year, 0, first.to));
        }

        Map<Integer, Integer> usedPerYear = new LinkedHashMap<>();
        List<ShardOut> out = new ArrayList<>();
        for (Segment seg : segments) {
            ShardOut current = null;
            for (Unit unit : units) {
                for (Piece p : unit.pieces) {
                    if (p.line < seg.from || p.line > seg.to) {
                        continue;
                    }
                    while (true) {
                        if (current == null) {
                            int index = usedPerYear.getOrDefault(seg.year, 0);
                            usedPerYear.put(seg.year, index + 1);
                            current = new ShardOut();
                            current.name = yearName(seg.year, index);
                            out.add(current);
                        }
                        if (current.text.length() == 0 || current.bytes() + p.bytes <= maxBytes) {
                            current.append(p);
                            break;
                        }
                        current = null;
                    }
                }
            }
        }
        return out;
    }

    private static String yearName(int year, int index) {
        return index == 0 ? String.valueOf(year) : year + "-" + (index + 1);
    }

    private static List<Segment> yearSegments(String[] lines, boolean[] inCode) {
        List<Segment> segments = new ArrayList<>();
        Integer current = null;
        int start = 0;
        for (int i = 0; i < lines.length; i++) {
            Integer year = inCode[i] ? null : yearAtLine(lines[i]);
            if (year == null) {
                continue;
            }
            if (current == null) {
                current = year;
            } else if (current.intValue() != year.intValue()) {
                segments.add(new Segment(current, start, i - 1));
                start = i;
                current = year;
            }
        }
        if (current != null) {
            segments.add(new Segment(current, start, lines.length - 1));
        }
        return segments;
    }

    static Integer yearAtLine(String line) {
        if (line == null || line.isBlank()) {
            return null;
        }
        String s = line.strip();
        Matcher h = YEAR_HEADING.matcher(s);
        if (h.find()) {
            return Integer.parseInt(h.group(1));
        }
        Matcher m = YEAR_AT_START.matcher(s);
        if (m.find()) {
            return Integer.parseInt(m.group(1));
        }
        return null;
    }

    // ==================== 行 / 块 → 单元 ====================

    private static List<Unit> units(List<String> chunks, List<KnowledgeBlock> blocks, int maxBytes) {
        int count = chunks.size();
        List<Unit> units = new ArrayList<>();
        int cursor = 0;
        for (KnowledgeBlock block : blocks) {
            int from = Math.max(cursor, block.startLine() - 1);
            int to = Math.min(count - 1, block.endLine() - 1);
            if (from > cursor) {
                addUnit(units, null, chunks, cursor, from - 1, maxBytes);
            }
            addUnit(units, BlockIdCodec.isValidId(block.id()) ? block.id() : null,
                    chunks, from, to, maxBytes);
            cursor = Math.max(cursor, to + 1);
        }
        if (cursor < count) {
            addUnit(units, null, chunks, cursor, count - 1, maxBytes);
        }
        return units;
    }

    private static void addUnit(List<Unit> units, String blockId, List<String> chunks,
                                int from, int to, int maxBytes) {
        if (from < 0 || to < from) {
            return;
        }
        List<Piece> pieces = pieces(chunks, from, to, maxBytes);
        if (pieces.isEmpty()) {
            return;
        }
        boolean anyText = pieces.stream().anyMatch(p -> !p.text.isEmpty());
        if (anyText) {
            units.add(new Unit(blockId, pieces));
        }
    }

    /**
     * 把行切成 piece：普通行整段带走自己的行尾符；超长行按字节切开，
     * 切点之间没有行尾符，行尾符只留在最后一段末尾，拼回去仍是同一行。
     */
    private static List<Piece> pieces(List<String> chunks, int from, int to, int maxBytes) {
        List<Piece> out = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            String chunk = chunks.get(i);
            int bytes = ShardFiles.utf8Length(chunk);
            if (bytes <= maxBytes) {
                out.add(new Piece(chunk, i, bytes));
                continue;
            }
            String eol = ShardFiles.eolOf(chunk);
            List<String> slices = splitByBytes(ShardFiles.stripEol(chunk), maxBytes);
            for (int s = 0; s < slices.size(); s++) {
                String part = slices.get(s) + (s == slices.size() - 1 ? eol : "");
                out.add(new Piece(part, i, ShardFiles.utf8Length(part)));
            }
        }
        return out;
    }

    private static List<String> splitByBytes(String text, int maxBytes) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int size = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            int len = Character.charCount(cp);
            int b = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
            if (size + b > maxBytes && cur.length() > 0) {
                out.add(cur.toString());
                cur.setLength(0);
                size = 0;
            }
            cur.appendCodePoint(cp);
            size += b;
            i += len;
        }
        if (cur.length() > 0) {
            out.add(cur.toString());
        }
        return out.isEmpty() ? List.of("") : out;
    }

    // ==================== 名字 ====================

    static final class NameAllocator {

        private NameAllocator() {
        }

        /**
         * 返回严格落在 a 与 b 之间的 size 分片名；b 为 null 表示 a 是最后一个。
         * 数字名没有空位时返回 null，由调用方整组重排。
         *
         * 年份分片名（{@code yyyy} / {@code yyyy-n}）不走这里，由 {@link #yearName} 直接分配。
         */
        static String between(String a, String b) {
            if (a == null) {
                return b == null ? "0010" : null;
            }
            if (!SHARD_SIZE_NAME.matcher(a).matches()) {
                return null;
            }
            int ai = Integer.parseInt(a);
            if (b == null) {
                return formatSizeName(ai + NAME_STEP);
            }
            if (!SHARD_SIZE_NAME.matcher(b).matches()) {
                return null;
            }
            int bi = Integer.parseInt(b);
            if (bi - ai < 2) {
                return null;
            }
            return formatSizeName(ai + (bi - ai) / 2);
        }
    }

    private static String formatSizeName(int value) {
        return String.format("%04d", value);
    }

    private static List<String> filterNames(List<String> raw, ShardPolicy policy) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        Pattern p = policy == ShardPolicy.YEAR ? SHARD_YEAR_NAME : SHARD_SIZE_NAME;
        for (String name : raw) {
            if (name != null && p.matcher(name).matches() && !out.contains(name)) {
                out.add(name);
            }
        }
        return out;
    }

    // ==================== 块落片与行号 ====================

    private static List<Placement> placements(List<KnowledgeBlock> blocks, List<PlannedShard> shards) {
        List<Placement> out = new ArrayList<>();
        if (shards.isEmpty()) {
            return out;
        }
        for (KnowledgeBlock block : blocks) {
            if (!BlockIdCodec.isValidId(block.id())) {
                continue;
            }
            int line = block.startLine();
            PlannedShard target = shards.get(0);
            for (PlannedShard s : shards) {
                if (s.bodyStart() <= line) {
                    target = s;
                }
                if (s.bodyStart() <= line && s.bodyEnd() >= line) {
                    target = s;
                    break;
                }
            }
            int localStart = Math.max(1, line - target.bodyStart() + 1);
            int endLine = Math.min(block.endLine(), target.bodyEnd());
            int localEnd = Math.max(localStart, endLine - target.bodyStart() + 1);
            out.add(new Placement(block.id(), target.name(), localStart, localEnd,
                    block.startLine(), block.endLine(), block.contentHash()));
        }
        return out;
    }

    private static String shardAt(List<PlannedShard> shards, int bodyLine) {
        for (PlannedShard s : shards) {
            if (s.bodyEnd() >= bodyLine && s.bodyStart() <= bodyLine) {
                return s.name();
            }
        }
        return shards.get(0).name();
    }

    /** 供测试与迁移报告用：块 ID → 分片名，按 ID 排序。 */
    public static Map<String, String> blockShards(Plan plan) {
        return new TreeMap<>(plan.blockShard());
    }
}