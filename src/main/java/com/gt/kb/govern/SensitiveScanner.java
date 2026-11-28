package com.gt.kb.govern;

import com.gt.kb.chunk.ChunkProfile;
import com.gt.kb.chunk.DefaultChunker;
import com.gt.kb.govern.SensitiveRules.Rule;
import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.KnowledgeBlock;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;

/**
 * 按知识块扫描敏感内容，产出「哪一块该标什么级」。
 *
 * 扫描只读原文、只报结论，不落盘：要不要把标记写进 ID 行由调用方决定
 * （保存路径自动补、设置页全量扫描先出报告再确认）。报告里的样例一律先打码，
 * 免得「为了看清哪些是口令」反而把口令抄进报告和日志。
 */
public final class SensitiveScanner {

    /** sample 已打码；start/end 是相对块正文的字符偏移，供 GUI 定位。 */
    public record Hit(String rule, String level, String sample, int start, int end) {
    }

    /**
     * 一块的扫描结论。scanned 是规则算出来的级，marked 是原文 ID 行上已有的级，
     * effective 取两者更强的那个——自动扫描不许把人工标高的级降下来。
     */
    public record Finding(String blockId, String title, int startLine, int endLine,
                          String scanned, String marked, String effective, List<Hit> hits) {

        public boolean changed() {
            return !scanned.equals(marked) && BlockMeta.sensitivityRank(effective) > BlockMeta.sensitivityRank(marked);
        }
    }

    private SensitiveScanner() {
    }

    public static List<Finding> scan(String noteKey, String desc, String body,
                                     ChunkProfile profile, List<Rule> rules) {
        List<Finding> out = new ArrayList<>();
        if (body == null || body.isBlank() || rules == null || rules.isEmpty()) {
            return out;
        }
        for (KnowledgeBlock block : new DefaultChunker().chunk(noteKey, desc, body, profile)) {
            List<Hit> hits = hitsOf(block.body(), rules);
            String scanned = BlockMeta.SENS_NONE;
            for (Hit h : hits) {
                if (BlockMeta.sensitivityRank(h.level()) > BlockMeta.sensitivityRank(scanned)) {
                    scanned = h.level();
                }
            }
            String marked = block.meta().sensitivity();
            String effective = BlockMeta.sensitivityRank(scanned) >= BlockMeta.sensitivityRank(marked)
                    ? scanned : marked;
            if (!hits.isEmpty() || !BlockMeta.SENS_NONE.equals(marked)) {
                out.add(new Finding(block.id(), block.title(), block.startLine(), block.endLine(),
                        scanned, marked, effective, hits));
            }
        }
        return out;
    }

    private static List<Hit> hitsOf(String text, List<Rule> rules) {
        List<Hit> hits = new ArrayList<>();
        for (Rule rule : rules) {
            Matcher m = rule.regex().matcher(text);
            while (m.find()) {
                String sample = SensitiveMask.mask(m.group(), List.of(rule));
                hits.add(new Hit(rule.name(), rule.level(), sample, m.start(), m.end()));
            }
        }
        return hits;
    }
}