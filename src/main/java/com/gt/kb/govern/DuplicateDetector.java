package com.gt.kb.govern;

import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.BlockVector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 近重复 / 疑似冲突检查：只比对块目录里的知识块，向量复用索引里已存的那一份，不重新 embedding。
 *
 * 判定分两档：
 * <ul>
 *   <li>相似度 ≥ 近重复阈值：两块内容几乎是同一份知识，应合并或指明取代关系（by=）。</li>
 *   <li>相似度在冲突区间且标题也相近：同一主题下很可能是两处互相矛盾的写法，需要人工确认。</li>
 * </ul>
 *
 * 同篇相邻块不参与比较——同一篇里前后紧挨的两段天然共享上下文，报出来全是噪音；
 * 已 mark 为 deprecated/archived 的块也不参与——它们已经退出知识主体；
 * 已用 {@code by=} 互相指认取代关系的块同样跳过——那正是治理后的期望形态。
 *
 * 本类只产出报告，不改任何笔记。
 */
public final class DuplicateDetector {

    public static final String KIND_NEAR = "near";
    public static final String KIND_CONFLICT = "conflict";

    /** 一块参与比较的输入：目录元数据 + 已算好的向量。 */
    public record Item(String blockId, String noteKey, String title, String status,
                       String supersededBy, int startLine, float[] vector) {
    }

    public record Pair(String kind, Item a, Item b, double similarity, double titleSimilarity) {
    }

    public record Result(List<Pair> nearDuplicates, List<Pair> possibleConflicts,
                         int compared, boolean truncated) {
    }

    private DuplicateDetector() {
    }

    /** 忽略清单按无序对匹配：两个 ID 谁在前都一样。 */
    public static String pairKey(String a, String b) {
        return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
    }

    /**
     * 两两比对。块数超过 {@code maxBlocks} 时只取前一批并置 truncated，宁可漏报也不把界面卡死。
     *
     * @param vectors     索引里的向量快照，用于把 {@code ku_xxx#p2} 段向量归并回所属知识块
     * @param ignored     已人工确认“不是问题”的块对，{@link #pairKey} 形式
     */
    public static Result detect(List<com.gt.kb.repo.BlockCatalog.BlockRow> rows,
                                List<BlockVector> vectors, Set<String> ignored,
                                double nearThreshold, double conflictThreshold,
                                double titleThreshold, int maxBlocks) {
        List<Item> items = itemsOf(rows, vectors, Math.max(1, maxBlocks));
        boolean truncated = usableCount(rows) > maxBlocks && items.size() >= maxBlocks;

        float[][] unit = new float[items.size()][];
        for (int i = 0; i < items.size(); i++) {
            unit[i] = normalize(items.get(i).vector());
        }

        // 同篇相邻判定按目录顺序：items 已按 noteKey, startLine 排好
        Map<String, Integer> orderInNote = new HashMap<>();
        Map<String, Integer> seenInNote = new HashMap<>();
        for (Item item : items) {
            int seq = seenInNote.merge(item.noteKey(), 1, Integer::sum);
            orderInNote.put(item.blockId(), seq);
        }

        List<Pair> near = new ArrayList<>();
        List<Pair> conflict = new ArrayList<>();
        int compared = 0;
        for (int i = 0; i < items.size(); i++) {
            Item a = items.get(i);
            if (unit[i] == null) {
                continue;
            }
            for (int j = i + 1; j < items.size(); j++) {
                Item b = items.get(j);
                if (unit[j] == null || a.blockId().equals(b.blockId())) {
                    continue;
                }
                if (isAdjacent(a, b, orderInNote) || supersedes(a, b)
                        || ignored.contains(pairKey(a.blockId(), b.blockId()))) {
                    continue;
                }
                compared++;
                double sim = dot(unit[i], unit[j]);
                if (sim >= nearThreshold) {
                    near.add(new Pair(KIND_NEAR, a, b, sim, titleSimilarity(a.title(), b.title())));
                } else if (sim >= conflictThreshold) {
                    double titleSim = titleSimilarity(a.title(), b.title());
                    if (titleSim >= titleThreshold) {
                        conflict.add(new Pair(KIND_CONFLICT, a, b, sim, titleSim));
                    }
                }
            }
        }
        near.sort((x, y) -> Double.compare(y.similarity(), x.similarity()));
        conflict.sort((x, y) -> Double.compare(y.similarity(), x.similarity()));
        return new Result(List.copyOf(near), List.copyOf(conflict), compared, truncated);
    }

    /**
     * 目录行 + 向量 → 待比较条目。
     *
     * 目录里是知识块，索引里可能只有它的二次切分段：整块没超长时文档就是块本身；
     * 超长时只有 {@code ku_xxx#pN}。后者取各段的平均向量，避免用其中一段代表整块。
     */
    static List<Item> itemsOf(List<com.gt.kb.repo.BlockCatalog.BlockRow> rows,
                              List<BlockVector> vectors, int maxBlocks) {
        Map<String, float[]> direct = new LinkedHashMap<>();
        Map<String, List<float[]>> segments = new LinkedHashMap<>();
        Set<String> known = new HashSet<>();
        for (com.gt.kb.repo.BlockCatalog.BlockRow row : rows) {
            known.add(row.blockId());
        }
        for (BlockVector v : vectors) {
            String id = v.docId();
            if (id.isEmpty() || v.vector() == null) {
                continue;
            }
            int sep = id.indexOf('#');
            if (sep < 0) {
                direct.put(id, v.vector());
            } else {
                String parent = id.substring(0, sep);
                if (known.contains(parent)) {
                    segments.computeIfAbsent(parent, k -> new ArrayList<>()).add(v.vector());
                }
            }
        }

        List<Item> out = new ArrayList<>();
        for (com.gt.kb.repo.BlockCatalog.BlockRow row : rows) {
            if (BlockMeta.STATUS_DEPRECATED.equals(row.status())
                    || BlockMeta.STATUS_ARCHIVED.equals(row.status())) {
                continue;
            }
            float[] vector = direct.get(row.blockId());
            if (vector == null) {
                vector = centroid(segments.get(row.blockId()));
            }
            if (vector == null) {
                continue;
            }
            out.add(new Item(row.blockId(), row.noteKey(), row.title(), row.status(),
                    row.supersededBy(), row.startLine(), vector));
            if (out.size() >= maxBlocks) {
                break;
            }
        }
        return out;
    }

    private static int usableCount(List<com.gt.kb.repo.BlockCatalog.BlockRow> rows) {
        int n = 0;
        for (com.gt.kb.repo.BlockCatalog.BlockRow row : rows) {
            if (!BlockMeta.STATUS_DEPRECATED.equals(row.status())
                    && !BlockMeta.STATUS_ARCHIVED.equals(row.status())) {
                n++;
            }
        }
        return n;
    }

    private static float[] centroid(List<float[]> parts) {
        if (parts == null || parts.isEmpty()) {
            return null;
        }
        if (parts.size() == 1) {
            return parts.get(0);
        }
        float[] sum = new float[parts.get(0).length];
        int used = 0;
        for (float[] part : parts) {
            if (part.length != sum.length) {
                continue;
            }
            for (int i = 0; i < sum.length; i++) {
                sum[i] += part[i];
            }
            used++;
        }
        return used == 0 ? null : sum;
    }

    private static boolean isAdjacent(Item a, Item b, Map<String, Integer> orderInNote) {
        if (!a.noteKey().equals(b.noteKey())) {
            return false;
        }
        Integer oa = orderInNote.get(a.blockId());
        Integer ob = orderInNote.get(b.blockId());
        return oa != null && ob != null && Math.abs(oa - ob) == 1;
    }

    /** 两块已用 by= 互相指认取代关系：这是治理后的期望形态，不该再报重复。 */
    private static boolean supersedes(Item a, Item b) {
        return a.blockId().equals(b.supersededBy()) || b.blockId().equals(a.supersededBy());
    }

    static float[] normalize(float[] vector) {
        if (vector == null || vector.length == 0) {
            return null;
        }
        double sum = 0;
        for (float v : vector) {
            sum += (double) v * v;
        }
        if (sum <= 0) {
            return null;
        }
        double norm = Math.sqrt(sum);
        float[] out = new float[vector.length];
        for (int i = 0; i < vector.length; i++) {
            out[i] = (float) (vector[i] / norm);
        }
        return out;
    }

    private static double dot(float[] a, float[] b) {
        if (a.length != b.length) {
            return 0;
        }
        double sum = 0;
        for (int i = 0; i < a.length; i++) {
            sum += (double) a[i] * b[i];
        }
        return sum;
    }

    /**
     * 标题相似度：去掉空白与标点后按字符二元组做 Jaccard。
     * 中英文都按字符切，不依赖分词，标题这么短的文本足够区分「同一主题」与「顺带相关」。
     */
    static double titleSimilarity(String a, String b) {
        String x = normalizeTitle(a);
        String y = normalizeTitle(b);
        if (x.isEmpty() || y.isEmpty()) {
            return 0;
        }
        if (x.equals(y)) {
            return 1;
        }
        Set<String> bigrams = bigrams(x);
        Set<String> other = bigrams(y);
        if (bigrams.isEmpty() || other.isEmpty()) {
            return 0;
        }
        Set<String> inter = new HashSet<>(bigrams);
        inter.retainAll(other);
        Set<String> union = new HashSet<>(bigrams);
        union.addAll(other);
        return (double) inter.size() / union.size();
    }

    private static String normalizeTitle(String title) {
        if (title == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < title.length(); i++) {
            char c = title.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    private static Set<String> bigrams(String text) {
        Set<String> out = new HashSet<>();
        if (text.length() < 2) {
            out.add(text);
            return out;
        }
        for (int i = 0; i + 1 < text.length(); i++) {
            out.add(text.substring(i, i + 2));
        }
        return out;
    }
}