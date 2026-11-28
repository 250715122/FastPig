package com.gt.kb.id;

import com.gt.kb.model.BlockMeta;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 块 ID 注释行的读写。
 *
 * 文件里写 {@code <!-- ku:7f3ka2mb -->}，模型里用 {@code ku_7f3ka2mb}，
 * 两种形态的转换只在这里发生。
 */
public final class BlockIdCodec {

    /** 小写 base32 字母表（RFC4648，去掉易混的 0/1/8/9）。 */
    public static final String ALPHABET = "abcdefghijklmnopqrstuvwxyz234567";
    public static final int ID_LENGTH = 8;
    public static final String MODEL_PREFIX = "ku_";
    public static final String FILE_PREFIX = "ku:";

    /** 块级敏感标记的属性名与「不进检索」取值，写在 ID 行上：{@code ku:7f3ka2mb sensitivity=secret}。 */
    public static final String ATTR_SENSITIVITY = "sensitivity";
    public static final String SENSITIVITY_SECRET = "secret";
    /** 分级取值：high 默认不给 AI，medium 打码后给 AI，人都照常可见。 */
    public static final String SENSITIVITY_HIGH = "high";
    public static final String SENSITIVITY_MEDIUM = "medium";

    /** 块状态属性，与敏感标记同一行书写：{@code ku:7f3ka2mb status=deprecated}。draft 是缺省值，不写属性。 */
    public static final String ATTR_STATUS = "status";

    /** 块作者属性：{@code ku:7f3ka2mb author=ai}。人写的块是缺省值，不写属性。 */
    public static final String ATTR_AUTHOR = "author";
    public static final String AUTHOR_AI = "ai";

    /** 块类型；空表示继承所属笔记的 noteType，与 {@code BlockMeta.type} 同一约定。 */
    public static final String ATTR_TYPE = "type";
    /** 适用范围，自由文本，供人看。 */
    public static final String ATTR_SCOPE = "scope";
    /** 取代者：{@code by=ku:7f3ka2mb}，指向替代本块的新块。 */
    public static final String ATTR_SUPERSEDED_BY = "by";
    /** 来源：{@code src=ku:aaaa2222,ku:bbbb3333}，逗号分隔，可多值。 */
    public static final String ATTR_SOURCES = "src";
    /** 回链：原始块指向它提炼出的新块，{@code ref=ku:cccc4444}，逗号分隔可多值。 */
    public static final String ATTR_REF = "ref";
    /** 块内容最近一次变更日期，{@code upd=20261127}；由保存路径自动维护。 */
    public static final String ATTR_UPDATED_AT = "upd";

    private static final DateTimeFormatter UPD_FORMAT = DateTimeFormatter.BASIC_ISO_DATE;
    private static final ZoneId UPD_ZONE = ZoneId.systemDefault();

    private static final Pattern ID_LINE = Pattern.compile(
            "^<!--\\s*ku:([a-z2-7]{8})((?:\\s+\\w+=(?:\"[^\"]*\"|\\S+))*)\\s*-->\\s*$");
    private static final Pattern ATTR = Pattern.compile("(\\w+)=(\"[^\"]*\"|\\S+)");
    private static final Pattern DASH_RUN = Pattern.compile("-{2,}");

    /** 一行 ID 注释：id 为模型形态（ku_ 前缀），attrs 保持书写顺序。 */
    public record IdLine(String id, Map<String, String> attrs) {
        public IdLine {
            attrs = attrs == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(attrs));
        }

        public static IdLine of(String id) {
            return new IdLine(id, Map.of());
        }
    }

    private BlockIdCodec() {
    }

    public static Optional<IdLine> parse(String line) {
        if (line == null) {
            return Optional.empty();
        }
        Matcher m = ID_LINE.matcher(line);
        if (!m.matches()) {
            return Optional.empty();
        }
        Map<String, String> attrs = new LinkedHashMap<>();
        Matcher a = ATTR.matcher(m.group(2));
        while (a.find()) {
            attrs.put(a.group(1), unquote(a.group(2)));
        }
        return Optional.of(new IdLine(MODEL_PREFIX + m.group(1), attrs));
    }

    public static String format(IdLine line) {
        StringBuilder sb = new StringBuilder("<!-- ").append(FILE_PREFIX).append(suffixOf(line.id()));
        for (Map.Entry<String, String> e : line.attrs().entrySet()) {
            sb.append(' ').append(e.getKey()).append('=').append(quote(e.getValue()));
        }
        return sb.append(" -->").toString();
    }

    public static String format(String id) {
        return format(IdLine.of(id));
    }

    /** 这一行是否标了「敏感」：内容不进检索索引，因此也不进 AI 可见范围。 */
    public static boolean isSecret(IdLine line) {
        return line != null && SENSITIVITY_SECRET.equalsIgnoreCase(line.attrs().get(ATTR_SENSITIVITY));
    }

    /**
     * 设置或清除 secret 标记，其余属性原样保留。
     *
     * 清除时只摘 secret：同一个属性还承载 high/medium 分级，一并摘掉等于顺手撤了分级标记。
     */
    public static IdLine withSecret(IdLine line, boolean secret) {
        Map<String, String> attrs = new LinkedHashMap<>(line.attrs());
        if (secret) {
            attrs.put(ATTR_SENSITIVITY, SENSITIVITY_SECRET);
        } else if (SENSITIVITY_SECRET.equalsIgnoreCase(attrs.get(ATTR_SENSITIVITY))) {
            attrs.remove(ATTR_SENSITIVITY);
        }
        return new IdLine(line.id(), attrs);
    }

    /** ID 行上的分级敏感标记；secret 与没写都归 none（secret 走的是另一条更强的排除规则）。 */
    public static String sensitivityOf(IdLine line) {
        return line == null ? BlockMeta.SENS_NONE : BlockMeta.normalizeSensitivity(line.attrs().get(ATTR_SENSITIVITY));
    }

    /** 设置分级敏感标记；none 是缺省值，摘掉属性而不是写一份冗余。secret 更强，不被分级覆盖或摘除。 */
    public static IdLine withSensitivity(IdLine line, String level) {
        String normalized = BlockMeta.normalizeSensitivity(level);
        Map<String, String> attrs = new LinkedHashMap<>(line.attrs());
        if (isSecret(line)) {
            return line;
        }
        if (BlockMeta.SENS_NONE.equals(normalized)) {
            attrs.remove(ATTR_SENSITIVITY);
        } else {
            attrs.put(ATTR_SENSITIVITY, normalized);
        }
        return new IdLine(line.id(), attrs);
    }

    /** ID 行上的块状态；没写、写空或写错都算 draft（见 {@link BlockMeta#normalizeStatus}）。 */
    public static String statusOf(IdLine line) {
        return line == null
                ? BlockMeta.STATUS_DRAFT
                : BlockMeta.normalizeStatus(line.attrs().get(ATTR_STATUS));
    }

    /** 设置块状态，其余属性原样保留；draft 是缺省值，摘掉属性而不是写一份冗余。 */
    public static IdLine withStatus(IdLine line, String status) {
        String normalized = BlockMeta.normalizeStatus(status);
        Map<String, String> attrs = new LinkedHashMap<>(line.attrs());
        if (BlockMeta.STATUS_DRAFT.equals(normalized)) {
            attrs.remove(ATTR_STATUS);
        } else {
            attrs.put(ATTR_STATUS, normalized);
        }
        return new IdLine(line.id(), attrs);
    }

    /** ID 行上的作者；没写就是人写的（缺省值不落盘，与 status=draft 同一约定）。 */
    public static String authorOf(IdLine line) {
        return line == null ? "" : line.attrs().getOrDefault(ATTR_AUTHOR, "");
    }

    /** 设置作者，其余属性原样保留；空值表示摘掉属性。 */
    public static IdLine withAuthor(IdLine line, String author) {
        Map<String, String> attrs = new LinkedHashMap<>(line.attrs());
        if (author == null || author.isBlank()) {
            attrs.remove(ATTR_AUTHOR);
        } else {
            attrs.put(ATTR_AUTHOR, author.strip());
        }
        return new IdLine(line.id(), attrs);
    }

    /** 块类型；没写表示继承笔记的 noteType。 */
    public static String typeOf(IdLine line) {
        return line == null ? "" : line.attrs().getOrDefault(ATTR_TYPE, "").strip();
    }

    /** 设置块类型，其余属性原样保留；空值摘掉属性。 */
    public static IdLine withType(IdLine line, String type) {
        return withAttr(line, ATTR_TYPE, type);
    }

    /** 适用范围；没写就是空串（不限）。 */
    public static String scopeOf(IdLine line) {
        return line == null ? "" : line.attrs().getOrDefault(ATTR_SCOPE, "").strip();
    }

    public static IdLine withScope(IdLine line, String scope) {
        return withAttr(line, ATTR_SCOPE, scope);
    }

    /** 取代者块 ID；写法统一成模型形态，认不出的原样返回（留给悬空引用报表去报）。 */
    public static String supersededByOf(IdLine line) {
        return line == null ? "" : normalizeRef(line.attrs().get(ATTR_SUPERSEDED_BY));
    }

    /** 设置取代者；空值摘掉属性。 */
    public static IdLine withSupersededBy(IdLine line, String blockId) {
        return withAttr(line, ATTR_SUPERSEDED_BY, normalizeRef(blockId));
    }

    /** 来源块 ID 列表；逗号分隔，可写多个。每个都尽量归成模型形态。 */
    public static List<String> sourcesOf(IdLine line) {
        return refList(line == null ? null : line.attrs().get(ATTR_SOURCES));
    }

    /** 设置来源列表，其余属性原样保留；空列表摘掉属性。 */
    public static IdLine withSources(IdLine line, List<String> blockIds) {
        return withAttr(line, ATTR_SOURCES, joinRefs(blockIds));
    }

    /** 回链块 ID 列表；与 src 同一写法，逗号分隔，每个都尽量归成模型形态。 */
    public static List<String> refsOf(IdLine line) {
        return refList(line == null ? null : line.attrs().get(ATTR_REF));
    }

    /** 设置回链列表，其余属性原样保留；空列表摘掉属性。 */
    public static IdLine withRefs(IdLine line, List<String> blockIds) {
        return withAttr(line, ATTR_REF, joinRefs(blockIds));
    }

    private static List<String> refList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            String ref = normalizeRef(part);
            if (!ref.isEmpty() && !out.contains(ref)) {
                out.add(ref);
            }
        }
        return List.copyOf(out);
    }

    private static String joinRefs(List<String> blockIds) {
        List<String> refs = new ArrayList<>();
        if (blockIds != null) {
            for (String id : blockIds) {
                String ref = normalizeRef(id);
                if (!ref.isEmpty() && !refs.contains(ref)) {
                    refs.add(ref);
                }
            }
        }
        return refs.isEmpty() ? null : String.join(",", refs);
    }

    /** 内容最近变更时间（epoch 毫秒）；没写或写坏都是 null。 */
    public static Long updatedAtOf(IdLine line) {
        return parseUpd(line == null ? null : line.attrs().get(ATTR_UPDATED_AT));
    }

    /** 写 {@code upd=yyyyMMdd}；传 null 摘掉属性。 */
    public static IdLine withUpdatedAt(IdLine line, Long epochMillis) {
        if (epochMillis == null) {
            return withAttr(line, ATTR_UPDATED_AT, null);
        }
        String stamp = LocalDate.ofInstant(java.time.Instant.ofEpochMilli(epochMillis), UPD_ZONE)
                .format(UPD_FORMAT);
        return withAttr(line, ATTR_UPDATED_AT, stamp);
    }

    /** 把各种写法尽量归成 {@code ku_xxx}；认不出就原样返回（去空白），不抛异常。 */
    public static String normalizeRef(String id) {
        if (id == null) {
            return "";
        }
        String v = id.strip();
        if (v.isEmpty()) {
            return "";
        }
        try {
            return normalize(v);
        } catch (IllegalArgumentException e) {
            return v;
        }
    }

    private static IdLine withAttr(IdLine line, String name, String value) {
        Map<String, String> attrs = new LinkedHashMap<>(line.attrs());
        if (value == null || value.isBlank()) {
            attrs.remove(name);
        } else {
            attrs.put(name, value.strip());
        }
        return new IdLine(line.id(), attrs);
    }

    private static Long parseUpd(String value) {
        if (value == null || value.length() != 8) {
            return null;
        }
        try {
            LocalDate date = LocalDate.parse(value, UPD_FORMAT);
            return date.atStartOfDay(UPD_ZONE).toInstant().toEpochMilli();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** 模型形态 ID 是否合法：ku_ + 8 位 base32。用户手改过的 ID 靠这个判定去留。 */
    public static boolean isValidId(String id) {
        if (id == null || id.length() != MODEL_PREFIX.length() + ID_LENGTH || !id.startsWith(MODEL_PREFIX)) {
            return false;
        }
        return isSuffix(id.substring(MODEL_PREFIX.length()));
    }

    /**
     * 各种写法归成模型形态：{@code ku:xxx}、{@code ku_xxx}、裸 8 位后缀都认，
     * 二次切分段的 {@code #pN} 原样带着（归回所属知识块是块仓库的事）。
     * MCP 与 REST 共用这一份，免得两条入口对同一个 ID 给出不同答案。
     */
    public static String normalize(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("缺少块 ID");
        }
        String v = id.strip();
        int sep = v.indexOf('#');
        String head = sep < 0 ? v : v.substring(0, sep);
        String tail = sep < 0 ? "" : v.substring(sep);
        if (head.startsWith(FILE_PREFIX)) {
            head = MODEL_PREFIX + head.substring(FILE_PREFIX.length());
        } else if (!head.startsWith(MODEL_PREFIX) && head.length() == ID_LENGTH) {
            head = MODEL_PREFIX + head;
        }
        if (!isValidId(head)) {
            throw new IllegalArgumentException("块 ID 不合法: " + id);
        }
        return head + tail;
    }

    private static String suffixOf(String id) {
        if (!isValidId(id)) {
            throw new IllegalArgumentException("非法块 ID: " + id);
        }
        return id.substring(MODEL_PREFIX.length());
    }

    private static boolean isSuffix(String suffix) {
        for (int i = 0; i < suffix.length(); i++) {
            if (ALPHABET.indexOf(suffix.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    private static String unquote(String value) {
        return value.length() >= 2 && value.charAt(0) == '"'
                ? value.substring(1, value.length() - 1)
                : value;
    }

    /** 属性值里的引号会截断引号串、连续减号会提前闭合注释，两者都会毁掉整行 ID，故剔除。 */
    private static String quote(String value) {
        String v = value == null ? "" : DASH_RUN.matcher(value.replace("\"", "")).replaceAll("-");
        boolean needQuote = v.isEmpty() || v.chars().anyMatch(Character::isWhitespace);
        return needQuote ? '"' + v + '"' : v;
    }
}