package com.gt;

import com.gt.kb.id.BlockIdCodec;

import javax.swing.JTextArea;
import javax.swing.text.Segment;
import javax.swing.text.Utilities;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.geom.Rectangle2D;

/**
 * 编辑区里块 ID 注释行的浅灰/隐藏绘制。
 *
 * Highlighter 画在文字下面、改不了字色，所以在 JTextArea 画完正文之后，把可见区的
 * ID 行铺回背景再用灰字重画；隐藏模式只铺背景不画字（行仍占位，与网页端一致）。
 * 只扫可见区附近；自动换行折出来的行跳过，避免重画错位。
 */
final class BlockIdLinePainter {

    private BlockIdLinePainter() {
    }

    static void paint(JTextArea area, Graphics g, boolean hideText) {
        Rectangle clip = g.getClipBounds();
        if (clip == null || clip.isEmpty()) {
            clip = area.getVisibleRect();
        }
        if (clip == null || clip.isEmpty()) {
            return;
        }
        javax.swing.text.Document doc = area.getDocument();
        javax.swing.text.Element root = doc.getDefaultRootElement();
        int lineCount = root.getElementCount();
        if (lineCount <= 0) {
            return;
        }

        int topOffset = area.viewToModel2D(new Point(clip.x, Math.max(clip.y, 0)));
        int bottomOffset = area.viewToModel2D(new Point(clip.x, Math.max(clip.y + clip.height - 1, 0)));
        if (topOffset < 0 && bottomOffset < 0) {
            return;
        }
        int first = root.getElementIndex(Math.max(0, topOffset));
        int last = root.getElementIndex(Math.max(0, Math.min(bottomOffset, doc.getLength())));
        first = Math.max(0, first - 1);
        last = Math.min(lineCount - 1, last + 1);

        Color bg = area.getBackground();
        Color fg = area.getForeground();
        Color tint = blend(fg, bg, 0.06f);
        Color muted = blend(fg, bg, 0.42f);
        Font font = area.getFont();
        FontMetrics fm = area.getFontMetrics(font);
        int selStart = area.getSelectionStart();
        int selEnd = area.getSelectionEnd();

        Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.setFont(font);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            for (int i = first; i <= last; i++) {
                javax.swing.text.Element el = root.getElement(i);
                int start = el.getStartOffset();
                int end = el.getEndOffset();
                if (end <= start) {
                    continue;
                }
                String raw = doc.getText(start, end - start);
                int textLen = raw.length();
                while (textLen > 0) {
                    char tail = raw.charAt(textLen - 1);
                    if (tail != '\n' && tail != '\r') {
                        break;
                    }
                    textLen--;
                }
                if (textLen < 8) {
                    continue;
                }
                String text = raw.substring(0, textLen);
                if (!text.startsWith("<!--") || BlockIdCodec.parse(text).isEmpty()) {
                    continue;
                }
                int textEnd = start + textLen;
                if (selStart != selEnd && selStart < textEnd && selEnd > start) {
                    continue;
                }
                Rectangle2D r = area.modelToView2D(start);
                if (r == null) {
                    continue;
                }
                Rectangle2D rEnd = area.modelToView2D(textEnd);
                if (rEnd != null && Math.abs(rEnd.getY() - r.getY()) > 1) {
                    continue;
                }
                Segment seg = new Segment(text.toCharArray(), 0, text.length());
                float width = Utilities.getTabbedTextWidth(seg, fm, (float) r.getX(), null, start);
                int x = (int) Math.floor(r.getX());
                int y = (int) Math.floor(r.getY());
                int w = Math.max(1, (int) Math.ceil(width));
                int h = Math.max(1, (int) Math.ceil(r.getHeight()));
                g2.setColor(hideText ? bg : tint);
                g2.fillRect(x, y, w, h);
                if (hideText) {
                    continue;
                }
                g2.setColor(muted);
                Utilities.drawTabbedText(seg, (float) r.getX(), (float) (y + fm.getAscent()), g2, null, start);
            }
        } catch (Exception ignored) {
        } finally {
            g2.dispose();
        }
        // 光标在 super 里已经画过，被上面的覆盖层盖住时补画一次
        if (area.getCaret() != null && area.getCaret().isVisible()) {
            area.getCaret().paint(g);
        }
    }

    private static Color blend(Color fg, Color bg, float fgRatio) {
        float bgRatio = 1f - fgRatio;
        return new Color(
                Math.round(fg.getRed() * fgRatio + bg.getRed() * bgRatio),
                Math.round(fg.getGreen() * fgRatio + bg.getGreen() * bgRatio),
                Math.round(fg.getBlue() * fgRatio + bg.getBlue() * bgRatio));
    }
}