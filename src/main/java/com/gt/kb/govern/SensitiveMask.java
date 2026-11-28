package com.gt.kb.govern;

import com.gt.kb.govern.SensitiveRules.Rule;

import java.util.List;
import java.util.regex.Matcher;

/**
 * 打码：把命中规则的片段换成规则自带的 mask 模板，其余正文逐字保留。
 *
 * 只在 AI 出口用。人档位不打码——笔记的主人本来就能看到全文，打码只会让他搜不到自己的东西。
 * 打码后的文本不回写文件，也不进索引，所以不存在「越改越花」的累积问题。
 */
public final class SensitiveMask {

    private SensitiveMask() {
    }

    /**
     * AI 出口的统一打码入口：规则取进程级那一份，配置可整体关掉。
     *
     * 按规则打码而不是按块上的 medium 标记打码，是为了连「还没标记」的内容一起盖住——
     * 标记要等一次保存才落盘，而检索随时可能发生，两者之间不能留一个明文窗口。
     */
    public static String forAi(String text) {
        if (!com.gt.AppConfig.getInstance().getBoolean(com.gt.config.ConfigKeys.KB_AI_MASK_MEDIUM)) {
            return text;
        }
        return mask(text, SensitiveRules.ambient());
    }

    public static String mask(String text, List<Rule> rules) {
        if (text == null || text.isEmpty() || rules == null || rules.isEmpty()) {
            return text;
        }
        String out = text;
        for (Rule rule : rules) {
            out = apply(out, rule);
        }
        return out;
    }

    private static String apply(String text, Rule rule) {
        Matcher m = rule.regex().matcher(text);
        StringBuilder sb = new StringBuilder();
        try {
            while (m.find()) {
                m.appendReplacement(sb, rule.mask());
            }
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            // mask 来自人手写的 yaml，$ 引用写错时不能把整段正文吞掉，退回一个纯字面量
            return replaceLiteral(text, rule);
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String replaceLiteral(String text, Rule rule) {
        Matcher m = rule.regex().matcher(text);
        StringBuilder sb = new StringBuilder();
        String safe = Matcher.quoteReplacement("***");
        while (m.find()) {
            m.appendReplacement(sb, safe);
        }
        m.appendTail(sb);
        return sb.toString();
    }
}