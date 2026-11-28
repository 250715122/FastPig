package com.gt.kb.text;

import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.model.KnowledgeBlock;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 用新标题与正文替换一个知识块在原文里的整段，保留标题级别与 ID 行。
 *
 * 行号口径与 {@link KnowledgeBlock} 一致（正文内 1 基，含标题行）。跨度里必须恰好一条 ID 行：
 * 日志整篇一个块（{@code ChunkProfile.wholeDoc}）时，跨度会把正文里所有 ID 行都圈进来，
 * 整段替换等于把别的块 ID 一起抹掉，所以这种块拒绝直接改写。
 *
 * 不做权限与落盘：AI 直接改写、块历史回滚都走这里，权限和保存各自在外面判定。
 */
public final class BlockSpanEditor {

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+.*$");

    private BlockSpanEditor() {
    }

    /**
     * @throws IllegalStateException 行号对不上、跨度里不是恰好一条 ID 行
     */
    public static String replace(String text, KnowledgeBlock block, String title, String body) {
        String[] lines = text.split("\r\n|\r|\n", -1);
        int from = block.startLine() - 1;
        int to = block.endLine() - 1;
        if (from < 0 || to >= lines.length || to < from) {
            throw new IllegalStateException("块行号与当前正文对不上，请重新取块后再改");
        }
        int idAt = -1;
        int idCount = 0;
        for (int i = from; i <= to; i++) {
            if (BlockIdCodec.parse(lines[i]).isPresent()) {
                idCount++;
                idAt = i;
            }
        }
        if (idCount != 1) {
            throw new IllegalStateException("这一块由多个短块合并而成（跨度里有 " + idCount
                    + " 条 ID 行），直接改写会动到别的块身份：请先在桌面端把它拆开");
        }
        List<String> out = new ArrayList<>(Arrays.asList(lines).subList(0, from));
        List<String> head = new ArrayList<>(Arrays.asList(lines).subList(from, idAt));
        if (title != null && !title.isBlank()) {
            String clean = title.replaceAll("^#+\\s*", "").replaceAll("\\s+", " ").strip();
            for (int i = head.size() - 1; i >= 0; i--) {
                Matcher m = HEADING.matcher(head.get(i));
                if (m.matches()) {
                    head.set(i, m.group(1) + " " + clean);
                    break;
                }
            }
        }
        out.addAll(head);
        out.add(lines[idAt]);
        out.add("");
        out.addAll(Arrays.asList(body.split("\r\n|\r|\n", -1)));
        out.addAll(Arrays.asList(lines).subList(to + 1, lines.length));
        return String.join("\n", out);
    }
}