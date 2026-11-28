package com.gt.kb.text;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class KeyLinePlacementTest {

    private static final String KEY = "dsjzt";
    private static final String KEY_LINE = "dsjzt 大数据中台项目";
    private static final String TYPED = "-- AAA\n11111\n22222\n33333";

    @Test
    public void 首行完好时不回收() {
        String text = KEY_LINE + "\n" + TYPED + "\n\n<!-- ku:mfmuwai2 -->\n-- 解决实时传输数据问题\n";
        assertEquals(-1, KeyLinePlacement.findMisplacedKeyLine(text, KEY, 5));
    }

    @Test
    public void 敲到首行上方时找回并回收() {
        String text = TYPED + "\n" + KEY_LINE + "\n\n<!-- ku:mfmuwai2 -->\n-- 解决实时传输数据问题\n";
        assertEquals(4, KeyLinePlacement.findMisplacedKeyLine(text, KEY, 5));

        String repaired = KeyLinePlacement.reorder(text, 4);
        assertEquals(text.length(), repaired.length());
        assertTrue(repaired.startsWith(KEY_LINE + "\n" + TYPED + "\n"), repaired);
        // 正文一行都不能少
        assertEquals(countLines(text), countLines(repaired));
        assertEquals(-1, KeyLinePlacement.findMisplacedKeyLine(repaired, KEY, 5));
    }

    @Test
    public void 窗口外和别的key都不回收() {
        String text = "-- A\n-- B\n-- C\n-- D\n-- E\n" + KEY_LINE + "\n正文\n";
        assertEquals(5, KeyLinePlacement.findMisplacedKeyLine(text, KEY, 5));
        assertEquals(-1, KeyLinePlacement.findMisplacedKeyLine(text, KEY, 4));
        assertEquals(-1, KeyLinePlacement.findMisplacedKeyLine(text, "other", 5));
        assertEquals(-1, KeyLinePlacement.findMisplacedKeyLine(text, KEY, 0));
    }

    @Test
    public void 光标跟着自己那行走() {
        String text = TYPED + "\n" + KEY_LINE + "\n正文\n";
        // 光标在回收段第一行开头
        assertEquals(KEY_LINE.length() + 1, KeyLinePlacement.mapCaret(text, 4, 0));
        // 光标在回收段第三行中间
        assertEquals(KEY_LINE.length() + 1 + "-- AAA\n11111\n".length() + 2,
                KeyLinePlacement.mapCaret(text, 4, "-- AAA\n11111\n22".length()));
        // 光标在首行下方未动的正文里，位置不变
        int below = text.indexOf("正文");
        assertEquals(below + 1, KeyLinePlacement.mapCaret(text, 4, below + 1));
    }

    @Test
    public void 全角空格和制表符也算命令与描述的分隔() {
        assertEquals("dsjzt", KeyLinePlacement.keyOf("dsjzt　大数据中台项目"));
        assertEquals("大数据中台项目", KeyLinePlacement.descOf("dsjzt　大数据中台项目"));
        assertEquals("dsjzt", KeyLinePlacement.keyOf("  dsjzt\t大数据中台项目 "));
        assertEquals("", KeyLinePlacement.descOf("dsjzt"));
        assertEquals("--", KeyLinePlacement.keyOf("-- AAA"));
    }

    private static int countLines(String text) {
        return text.split("\n", -1).length;
    }
}
