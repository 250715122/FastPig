package com.gt.kb.search;

import com.gt.AppConfig;
import com.gt.config.ConfigKeys;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 查询侧缩写归一：把「pg」这类口语缩写展开成全称再送进三个通道。
 *
 * 笔记里写的是全称（而且常见大小写混杂，如 postgresSQL），用户输入的是缩写，
 * 精确与 BM25 都按字面匹配，语义通道也未必拉得回来。改笔记去迁就查询不现实，
 * 所以在查询入口追加全称，原词一个不动——用户仍能看到自己输入的是什么。
 *
 * 只追加、不替换：替换会改变查询语义，追加只是多给通道一个更明确的信号。
 * 缩写必须作为独立的 ASCII 词出现，避免把 pgbouncer 里的 pg 也展开。
 */
public final class QueryAliases {

    private static String cachedSpec;
    private static Map<String, List<String>> cached;

    private QueryAliases() {
    }

    /** 按配置 search.query.aliases 展开；未配置或没有命中缩写时原样返回。 */
    public static String expand(String query) {
        return expand(query, AppConfig.getInstance().getString(ConfigKeys.SEARCH_QUERY_ALIASES));
    }

    /** 纯函数入口，供单测与调参直接指定映射，不依赖进程配置。 */
    public static String expand(String query, String spec) {
        if (query == null || query.isBlank()) {
            return query;
        }
        Map<String, List<String>> aliases = parse(spec);
        if (aliases.isEmpty()) {
            return query;
        }
        StringBuilder suffix = new StringBuilder();
        // 用集合去重而不是在 suffix 里找子串：postgres 是 postgresql 的前缀，子串判定会把它吃掉
        Set<String> appended = new HashSet<>();
        for (Map.Entry<String, List<String>> e : aliases.entrySet()) {
            if (!containsToken(query, e.getKey())) {
                continue;
            }
            for (String target : e.getValue()) {
                if (!containsToken(query, target) && appended.add(target.toLowerCase(Locale.ROOT))) {
                    suffix.append(' ').append(target);
                }
            }
        }
        return suffix.length() == 0 ? query : query + suffix;
    }

    /** abbr=全称，逗号分隔；同一缩写可写多次补充不同拼法。坏条目忽略，不能让一个手误关掉整条通道。 */
    static Map<String, List<String>> parse(String spec) {
        if (spec == null || spec.isBlank()) {
            return Map.of();
        }
        if (spec.equals(cachedSpec) && cached != null) {
            return cached;
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String entry : spec.split(",")) {
            int eq = entry.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String abbr = entry.substring(0, eq).strip();
            String target = entry.substring(eq + 1).strip();
            if (abbr.isEmpty() || target.isEmpty()) {
                continue;
            }
            List<String> targets = out.computeIfAbsent(abbr, k -> new ArrayList<>());
            if (!targets.contains(target)) {
                targets.add(target);
            }
        }
        Map<String, List<String>> frozen = new LinkedHashMap<>();
        out.forEach((k, v) -> frozen.put(k, List.copyOf(v)));
        cachedSpec = spec;
        cached = frozen;
        return frozen;
    }

    /** 独立 ASCII 词判定：两侧都不能是 ASCII 字母/数字/下划线，中文紧邻仍算独立词。 */
    private static boolean containsToken(String text, String token) {
        Pattern p = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(token) + "(?![A-Za-z0-9_])",
                Pattern.CASE_INSENSITIVE);
        Matcher m = p.matcher(text);
        return m.find();
    }
}