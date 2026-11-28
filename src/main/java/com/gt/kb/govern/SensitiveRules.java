package com.gt.kb.govern;

import com.gt.kb.Taxonomy;
import com.gt.kb.model.BlockMeta;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 敏感内容识别规则：{@code notes/_kb/sensitive.yaml}，随笔记云同步。
 *
 * 与 {@code taxonomy.yaml}、{@code ai-grants.yaml} 同一套做法：只解析本项目用到的 YAML 子集，
 * 不引依赖；按 mtime+size 失效重读，手改文件或对端同步下来的规则都能即时生效。
 *
 * 失败方向与授权文件相反：授权文件坏了退回「无授权」（只读），规则文件坏了退回**内置规则**，
 * 而不是退回「无规则」——扫描器静默失效等于把明文口令直接送去 AI 出口。
 */
public final class SensitiveRules {

    private static final Logger logger = LogManager.getLogger(SensitiveRules.class);

    public static final String FILE_NAME = "sensitive.yaml";

    /**
     * 一条规则。mask 是替换模板，按 {@link java.util.regex.Matcher#appendReplacement} 解释，
     * 因此 {@code $1} 引用正则分组——打码要留住「这是内网地址」这个上下文，只抹掉具体主机。
     */
    public record Rule(String name, Pattern regex, String level, String mask) {

        public Rule {
            level = BlockMeta.normalizeSensitivity(level);
            mask = mask == null || mask.isEmpty() ? "***" : mask;
        }
    }

    private final Path file;
    private long stamp = -1;
    private long size = -1;
    private List<Rule> cached = defaults();

    /**
     * 进程级规则源。AI 出口分散在检索、按 ID 取块、快照导出好几处，逐处注入很容易漏掉一处，
     * 漏掉的那处就是明文口令的出口；所以由持有笔记目录的存储层登记一次，各出口共用。
     * 登记前的缺省值与 {@code NoteFileStorage.getInstance()} 同口径，且文件缺失时仍退回内置规则。
     */
    private static volatile SensitiveRules ambient =
            new SensitiveRules(java.nio.file.Paths.get(System.getProperty("user.dir"), "notes"));

    public static void bind(Path notesDir) {
        ambient = new SensitiveRules(notesDir);
    }

    public static List<Rule> ambient() {
        return ambient.list();
    }

    public SensitiveRules(Path notesDir) {
        this.file = notesDir.resolve(Taxonomy.KB_DIR).resolve(FILE_NAME);
    }

    public Path file() {
        return file;
    }

    public synchronized List<Rule> list() {
        return current();
    }

    /** 内置规则：文件不存在或坏掉时用这一份，保证扫描不会因为配置问题停摆。 */
    public static List<Rule> defaults() {
        List<Rule> out = new ArrayList<>();
        // 边界用「前面不是数字或点」而不是 \b：mysql -h10.0.0.1 里 h 是词字符，\b 不成立，
        // 整条内网地址就漏过去了。生产笔记里这种紧跟在参数后面的写法很多。
        out.add(new Rule("内网IP-192/172",
                Pattern.compile("(?<![\\d.])(192\\.168|172\\.(?:1[6-9]|2\\d|3[01]))\\.\\d{1,3}\\.\\d{1,3}(?![\\d.])"),
                BlockMeta.SENS_MEDIUM, "$1.*.*"));
        out.add(new Rule("内网IP-10",
                Pattern.compile("(?<![\\d.])(10)\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}(?![\\d.])"),
                BlockMeta.SENS_MEDIUM, "$1.*.*.*"));
        // 同理，POSTGRES_PASSWORD=xxx 里 PASSWORD 前面是下划线，\b 也不成立；
        // 键后面还可能带一个引号（TOML/JSON 风格的 "password" = "xxx"）。
        // 值必须含字母或数字：笔记里「New password: - 新密码」这种中英对照注解、
        // 「账号密码：-------」这种占位横线、以及「投资密码: 一句格言」都不是凭据，
        // 把它们判成 high 会整块挡掉干净知识，代价比漏打一个占位符大得多。
        out.add(new Rule("密码赋值",
                Pattern.compile("(?i)(?<![a-z0-9])(password|passwd|pwd|secret|token|ak|sk)[\"']?\\s*[:=]\\s*"
                        + "(?=\\S*[A-Za-z0-9])(\\S+)"),
                BlockMeta.SENS_HIGH, "$1=***"));
        out.add(new Rule("手机号",
                Pattern.compile("\\b(1[3-9]\\d)\\d{4}(\\d{4})\\b"),
                BlockMeta.SENS_HIGH, "$1****$2"));
        // 中文标签与 URL 内嵌凭据是这批笔记里实际出现的两种写法，英文关键字规则盖不住
        out.add(new Rule("密码赋值-中文",
                Pattern.compile("(密码|口令|密钥|私钥)\\s*[:：=]\\s*(?=\\S*[A-Za-z0-9])(\\S+)"),
                BlockMeta.SENS_HIGH, "$1=***"));
        // 「密码 xxx」「密码是xxx」：没有冒号也没有等号，是配置类笔记里最常见的一种写法。
        // 分隔符只许横向空白，不许跨行：跨行时「生成密钥」「修改密码」「# 默认密码」这类叙述句
        // 会把下一行的命令名（ssh-keygen、command:）当成口令，整块干净知识被误判 high 挡出 AI 档。
        // 值至少 4 字符且含字母或数字，挡掉「----」这种分隔线与 3 字母的散文词。
        out.add(new Rule("密码赋值-中文无冒号",
                Pattern.compile("(密码|口令|密钥|私钥)(?:[ \\t　]*是[ \\t　]*|[ \\t　]+)"
                        + "(?=[^\\s\\p{IsHan}]*[A-Za-z0-9])([^\\s\\p{IsHan}]{4,})"),
                BlockMeta.SENS_HIGH, "$1=***"));
        // 跨行只认「标签独占一行、下一行就是凭据本身」这一种：值够长且字母数字混排，
        // 才可能是真口令（API key、随机口令）。命令名与占位符要么没数字要么不够长，进不来。
        // 空白单独成组，打码后原样保留换行与缩进，不改动正文的行结构。
        out.add(new Rule("口令独占行",
                Pattern.compile("(密码|口令|密钥|私钥)([ \\t　]*\\R[ \\t　]*)"
                        + "(?=[A-Za-z0-9_-]{8,})(?=[A-Za-z0-9_-]*[0-9])(?=[A-Za-z0-9_-]*[A-Za-z])"
                        + "([A-Za-z0-9_-]{8,})"),
                BlockMeta.SENS_HIGH, "$1$2***"));
        out.add(new Rule("命令行口令",
                Pattern.compile("(?i)(--(?:password|passwd|pwd|secret|token)|identified\\s+by)\\s*=?\\s*"
                        + "(?=\\S*[A-Za-z0-9])(\\S+)"),
                BlockMeta.SENS_HIGH, "$1 ***"));
        // mysql 客户端的 -p 紧贴口令（-pAbc123）是长选项规则盖不住的一种写法，实测会从 AI 出口明文漏出。
        // 但 -p 在别处是端口：docker -p3306:3306、redis-cli -p 6379、mysql -P3306 都不是凭据，
        // 所以只认 mysql 客户端族 + 紧贴（有空格时 mysql 会把后一个词当库名，不能判）+ 大写 P 除外。
        // 纯数字值要求 6 位以上：端口号都在 5 位以内，123456 这类数字口令才留得住。
        out.add(new Rule("mysql客户端口令",
                Pattern.compile("((?i:\\b(?:mysql|mysqldump|mariadb|mysqladmin)\\b)[^\\n]*?(?<![\\w-])-p)"
                        + "(?=[^\\s-])(?=\\S*[A-Za-z0-9])(?!\\d+:\\d+)(?!\\d{1,5}\\b)(\\S+)"),
                BlockMeta.SENS_HIGH, "$1***"));
        out.add(new Rule("URL内嵌凭据",
                Pattern.compile("\\b([a-z][a-z0-9+.-]*://[^\\s/:@]+:)(?=[^\\s@]*[A-Za-z0-9])([^\\s@]+)(@)"),
                BlockMeta.SENS_HIGH, "$1***$3"));
        return List.copyOf(out);
    }

    private List<Rule> current() {
        long mtime;
        long bytes;
        try {
            if (!Files.isRegularFile(file)) {
                stamp = -1;
                size = -1;
                cached = defaults();
                return cached;
            }
            mtime = Files.getLastModifiedTime(file).toMillis();
            bytes = Files.size(file);
        } catch (IOException e) {
            logger.warn("[KB] 敏感规则文件读不到，改用内置规则: {} - {}", file, e.getMessage());
            cached = defaults();
            return cached;
        }
        if (mtime == stamp && bytes == size) {
            return cached;
        }
        try {
            List<Rule> parsed = parse(Files.readString(file, StandardCharsets.UTF_8));
            cached = parsed.isEmpty() ? defaults() : parsed;
        } catch (RuntimeException | IOException e) {
            logger.warn("[KB] 敏感规则文件不可用，改用内置规则: {} - {}", file, e.getMessage());
            cached = defaults();
        }
        stamp = mtime;
        size = bytes;
        return cached;
    }

    /**
     * 解析 patterns 列表与 customers 名词表。单条正则写错只跳过那一条并记日志，
     * 不让整份规则失效——一个手误不该把其余防护一起关掉。
     */
    static List<Rule> parse(String text) {
        List<Rule> out = new ArrayList<>();
        String name = null;
        String regex = null;
        String level = BlockMeta.SENS_MEDIUM;
        String mask = null;
        boolean inCustomers = false;
        for (String raw : text.split("\\R")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("patterns:")) {
                flush(out, name, regex, level, mask);
                name = null;
                regex = null;
                level = BlockMeta.SENS_MEDIUM;
                mask = null;
                inCustomers = false;
            } else if (line.startsWith("customers:")) {
                flush(out, name, regex, level, mask);
                name = null;
                regex = null;
                inCustomers = true;
                String inline = value(line.substring("customers:".length()));
                if (inline.startsWith("[") && inline.endsWith("]")) {
                    for (String item : inline.substring(1, inline.length() - 1).split(",")) {
                        addCustomer(out, value(item));
                    }
                } else if (!inline.isEmpty()) {
                    addCustomer(out, inline);
                }
            } else if (line.startsWith("- name:")) {
                flush(out, name, regex, level, mask);
                name = value(line.substring("- name:".length()));
                regex = null;
                level = BlockMeta.SENS_MEDIUM;
                mask = null;
            } else if (line.startsWith("- ") && inCustomers) {
                addCustomer(out, value(line.substring(2)));
            } else if (line.startsWith("regex:")) {
                regex = value(line.substring("regex:".length()));
            } else if (line.startsWith("level:")) {
                level = value(line.substring("level:".length()));
            } else if (line.startsWith("mask:")) {
                mask = value(line.substring("mask:".length()));
            }
        }
        flush(out, name, regex, level, mask);
        return List.copyOf(out);
    }

    /** 客户名按字面量匹配（不是正则），级别 medium：抹掉名字但保留「这里有个客户」的上下文。 */
    private static void addCustomer(List<Rule> out, String word) {
        if (word == null || word.isBlank()) {
            return;
        }
        out.add(new Rule("客户名-" + word, Pattern.compile(Pattern.quote(word)),
                BlockMeta.SENS_MEDIUM, "[客户]"));
    }

    private static void flush(List<Rule> out, String name, String regex, String level, String mask) {
        if (regex == null || regex.isBlank()) {
            return;
        }
        try {
            out.add(new Rule(name == null || name.isBlank() ? regex : name,
                    Pattern.compile(regex), level, mask));
        } catch (PatternSyntaxException e) {
            logger.warn("[KB] 敏感规则正则非法，跳过这一条: {} - {}", name, e.getMessage());
        }
    }

    private static String value(String raw) {
        String v = raw.strip();
        if (v.length() >= 2 && (v.charAt(0) == '\'' || v.charAt(0) == '"')
                && v.charAt(v.length() - 1) == v.charAt(0)) {
            return v.substring(1, v.length() - 1);
        }
        return v;
    }
}