package com.gt.kb.search;

import java.util.Optional;

/**
 * 首行「key/前缀」的切分结果：分隔符左边是笔记 key，右边是块标题的拼音/英文前缀。
 *
 * 桌面联想与网页命令面板共用这一套规则，分隔符走 {@code search.block.separator}（留空即关闭本通道）。
 * 这里只切分、不查库：key 是否真的存在由调用方判断，查不到就退回普通的笔记联想，
 * 所以描述里本来就带斜杠的笔记不受影响。
 */
public record BlockPrefixQuery(String noteKey, String prefix) {

    public static Optional<BlockPrefixQuery> parse(String text, String separator) {
        if (text == null || separator == null || separator.isEmpty()) {
            return Optional.empty();
        }
        String q = text.strip();
        if (q.startsWith(":") || q.startsWith("：")) {
            q = q.substring(1);
        }
        int at = q.indexOf(separator);
        if (at <= 0) {
            return Optional.empty();
        }
        String key = q.substring(0, at).strip();
        if (key.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new BlockPrefixQuery(key, q.substring(at + separator.length()).strip()));
    }
}