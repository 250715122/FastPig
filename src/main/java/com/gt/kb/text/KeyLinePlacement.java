package com.gt.kb.text;

import java.util.ArrayList;
import java.util.List;

/**
 * 首行「key 空格 desc」的语法，以及把它敲错位之后的回收。
 *
 * 首行是快捷命令和描述的唯一载体：它一旦被顶到第 2 行往下（用户在笔记最上面补内容时
 * 很容易这样），解析出来的 key 就成了正文里的第一个词，保存会被 key 校验挡掉。
 * 挡掉本身不可怕，可怕的是界面照样显示「已保存」，用户带着没落盘的字切走，
 * 下一次加载把编辑区整片换成磁盘上的旧正文。
 */
public final class KeyLinePlacement {

    private KeyLinePlacement() {
    }

    /** 首行的快捷命令：去掉首尾空白后，第一段空白之前的部分。没有空白就是整行。 */
    public static String keyOf(String firstLine) {
        String t = firstLine == null ? "" : firstLine.trim();
        if (t.isEmpty()) {
            return "";
        }
        int sp = firstSpace(t);
        return sp < 0 ? t : t.substring(0, sp).trim();
    }

    /** 首行命令之后的描述；命令独占整行时为空。 */
    public static String descOf(String firstLine) {
        String t = firstLine == null ? "" : firstLine.trim();
        int sp = firstSpace(t);
        return sp < 0 ? "" : t.substring(sp + 1).trim();
    }

    /**
     * 找被顶下去的首行。
     *
     * @param window 只在第 1..window 行里找（第 0 行是现在的首行）；0 = 关闭回收
     * @return 命中的行号；第 0 行本来就是这篇笔记的首行、或窗口内找不到时返回 -1
     */
    public static int findMisplacedKeyLine(String text, String key, int window) {
        if (text == null || key == null || key.isEmpty() || window <= 0) {
            return -1;
        }
        String[] lines = text.split("\n", -1);
        if (lines.length == 0 || key.equals(keyOf(lines[0]))) {
            return -1;
        }
        for (int i = 1; i < lines.length && i <= window; i++) {
            if (key.equals(keyOf(lines[i])) && !descOf(lines[i]).isEmpty()) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 把第 idx 行的首行提回第 1 行，它上方敲进去的行顺势变成正文开头。
     * 只做重排，不增删任何一行，也不动行内文本。
     */
    public static String reorder(String text, int idx) {
        String[] lines = text.split("\n", -1);
        if (idx < 0 || idx >= lines.length) {
            return text;
        }
        List<String> reordered = new ArrayList<>(lines.length);
        reordered.add(lines[idx]);
        for (int j = 0; j < idx; j++) {
            reordered.add(lines[j]);
        }
        for (int j = idx + 1; j < lines.length; j++) {
            reordered.add(lines[j]);
        }
        return String.join("\n", reordered);
    }

    /**
     * 重排之后光标该落在哪：跟着自己所在的那行走，列不变。
     * 原第 k 行 → 新第 0 行（k==idx）/ 第 k+1 行（k&lt;idx）/ 第 k 行（k&gt;idx）。
     */
    public static int mapCaret(String text, int idx, int caret) {
        String[] lines = text.split("\n", -1);
        if (idx < 0 || idx >= lines.length || lines.length == 0) {
            return Math.max(0, caret);
        }
        int oldLine = lines.length - 1;
        int col = 0;
        int off = 0;
        for (int k = 0; k < lines.length; k++) {
            if (caret <= off + lines[k].length()) {
                oldLine = k;
                col = caret - off;
                break;
            }
            off += lines[k].length() + 1;
        }
        int newLine = oldLine == idx ? 0 : (oldLine < idx ? oldLine + 1 : oldLine);
        String[] moved = reorder(text, idx).split("\n", -1);
        int target = offsetOfLine(moved, newLine) + col;
        return Math.min(Math.max(0, target), text.length());
    }

    private static int offsetOfLine(String[] lines, int line) {
        int off = 0;
        for (int k = 0; k < line && k < lines.length; k++) {
            off += lines[k].length() + 1;
        }
        return off;
    }

    /** 第一处空白（含制表符、全角空格以外的 ASCII 空白）的位置；没有则 -1。 */
    private static int firstSpace(String trimmed) {
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i))) {
                return i;
            }
        }
        return -1;
    }
}
