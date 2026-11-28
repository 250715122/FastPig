package com.gt.eval;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 评测指标。每条查询只有一个正确答案（expect 内多项是「或」关系），
 * 所以 Recall@k 等于「前 k 条里命中的查询占比」，MRR 取首个命中排名的倒数。
 */
public final class EvalMetrics {

    /**
     * 一条检索结果，按排名顺序传入。
     * blockId 是所属知识块 ID（索引段可能是 ku_xxx#p2），h1Title 是所属知识块标题，
     * sectionTitle 是索引段自身的小标题（超长块二次切分才有区别）。
     */
    public record Hit(String noteKey, String blockId, String h1Title, String sectionTitle) {
    }

    /** rank 从 1 开始，0 表示 topK 内未命中。 */
    public record Outcome(String id, String kind, int rank) {
    }

    /** AI 档位：期望块的完整正文是否出现在返回的前 k 条里。 */
    public record Answer(String id, String kind, boolean answerable) {
    }

    public record Summary(int total, int hitAt5, int hitAt10, double recallAt5, double recallAt10, double mrr) {
    }

    public record AnswerSummary(int total, int answerable, double rate) {
    }

    public static final String ALL = "全部";

    private EvalMetrics() {
    }

    /**
     * rank 从 1 开始，0 表示 topK 内未命中。
     *
     * 主口径：block 期望按块身份判定（块内小节不再影响）；旧的 title 期望只跟知识块标题比，
     * 与历史各版本可比。allowSection=true 只对旧 title 期望生效，额外认块内小节标题，
     * 用来暴露「正文其实找对了、只是标题显示成父块」的情况。两个口径必须同时报，
     * 只报宽口径会把口径变更冒充成检索提升。
     */
    public static int firstHitRank(List<Hit> ranked, List<EvalQueries.Expect> expects, boolean allowSection) {
        for (int i = 0; i < ranked.size(); i++) {
            Hit hit = ranked.get(i);
            for (EvalQueries.Expect e : expects) {
                if (matches(hit, e, allowSection)) {
                    return i + 1;
                }
            }
        }
        return 0;
    }

    /** 块期望按块身份匹配，索引段归并回父块；note 写了就同时校验归属。 */
    private static boolean matches(Hit hit, EvalQueries.Expect e, boolean allowSection) {
        if (e.hasBlock()) {
            if (!e.note().isEmpty() && !e.note().equals(hit.noteKey())) {
                return false;
            }
            return e.block().equals(parentBlockId(hit.blockId()));
        }
        if (hit.noteKey() == null || !hit.noteKey().equals(e.note())) {
            return false;
        }
        return e.noteLevel() || e.title().equals(hit.h1Title())
                || (allowSection && e.title().equals(hit.sectionTitle()));
    }

    public static String parentBlockId(String blockId) {
        if (blockId == null) {
            return "";
        }
        int sep = blockId.indexOf('#');
        return sep < 0 ? blockId : blockId.substring(0, sep);
    }

    /**
     * Answerable 判定：expect 内是「或」关系，任一期望块的完整正文出现在前 k 条返回正文里即可答。
     *
     * 比的是正文包含关系而不是 blockId——AI 档位命中笔记名文档时会返回剔除受限段后的整篇，
     * 那一份同样能让模型回答，只认 blockId 会把这种情况误判成不可答。
     * 打码后文本与原文不同，自然判为不可答：模型拿不到完整事实。
     */
    public static boolean containsAny(List<String> contents, List<String> expectedBodies) {
        for (String expected : expectedBodies) {
            if (expected == null || expected.isEmpty()) {
                continue;
            }
            String needle = normalize(expected);
            for (String content : contents) {
                if (content != null && normalize(content).contains(needle)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String normalize(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    public static AnswerSummary summarizeAnswers(List<Answer> answers) {
        int total = answers.size();
        if (total == 0) {
            return new AnswerSummary(0, 0, 0);
        }
        int ok = (int) answers.stream().filter(Answer::answerable).count();
        return new AnswerSummary(total, ok, (double) ok / total);
    }

    /** 第一组是全部，其余按 kind 首次出现的顺序排列。 */
    public static Map<String, AnswerSummary> groupAnswersByKind(List<Answer> answers) {
        Map<String, List<Answer>> groups = new LinkedHashMap<>();
        groups.put(ALL, answers);
        for (Answer a : answers) {
            groups.computeIfAbsent(a.kind(), k -> new ArrayList<>()).add(a);
        }
        Map<String, AnswerSummary> result = new LinkedHashMap<>();
        groups.forEach((kind, list) -> result.put(kind, summarizeAnswers(list)));
        return result;
    }

    public static Summary summarize(List<Outcome> outcomes) {
        int total = outcomes.size();
        if (total == 0) {
            return new Summary(0, 0, 0, 0, 0, 0);
        }
        int hit5 = 0;
        int hit10 = 0;
        double reciprocalSum = 0;
        for (Outcome o : outcomes) {
            if (o.rank() > 0) {
                reciprocalSum += 1.0 / o.rank();
                if (o.rank() <= 5) {
                    hit5++;
                }
                if (o.rank() <= 10) {
                    hit10++;
                }
            }
        }
        return new Summary(total, hit5, hit10, (double) hit5 / total, (double) hit10 / total, reciprocalSum / total);
    }

    /** 第一组是全部，其余按 kind 首次出现的顺序排列，便于跨版本对比同一张表。 */
    public static Map<String, Summary> groupByKind(List<Outcome> outcomes) {
        Map<String, List<Outcome>> groups = new LinkedHashMap<>();
        groups.put(ALL, outcomes);
        for (Outcome o : outcomes) {
            groups.computeIfAbsent(o.kind(), k -> new ArrayList<>()).add(o);
        }
        Map<String, Summary> result = new LinkedHashMap<>();
        groups.forEach((kind, list) -> result.put(kind, summarize(list)));
        return result;
    }
}