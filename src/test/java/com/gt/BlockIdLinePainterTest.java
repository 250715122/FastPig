package com.gt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;

import javax.swing.JTextArea;
import javax.swing.SwingUtilities;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 块 ID 行灰显的像素级验证：ID 行变浅灰，普通正文和长得像注释的非 ID 行保持黑色，
 * 选中 ID 行时不覆盖系统选区（保留正常字色）。
 */
@ExtendWith(BlockIdLinePainterTest.EdtExtension.class)
public class BlockIdLinePainterTest {

    static final class EdtExtension implements InvocationInterceptor {
        @Override
        public void interceptTestMethod(Invocation<Void> invocation,
                                        ReflectiveInvocationContext<Method> invocationContext,
                                        ExtensionContext extensionContext) throws Throwable {
            AtomicReference<Throwable> failure = new AtomicReference<>();
            SwingUtilities.invokeAndWait(() -> {
                try {
                    invocation.proceed();
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
            if (failure.get() != null) {
                throw failure.get();
            }
        }
    }

    @Test
    public void idLinesAreMutedWhileOrdinaryLinesStayDark() throws Exception {
        String text = "mysql 索引索引索引\n"
                + "<!-- ku:abcd2345 status=verified scope=\"生产\" -->\n"
                + "<!-- 普通注释，同样是一整行 -->\n"
                + "正文内容正文内容正文内容\n";
        JTextArea area = area(text);
        BufferedImage img = paint(area);

        int idLum = darkestInLine(area, img, text.indexOf("<!-- ku:"));
        int commentLum = darkestInLine(area, img, text.indexOf("<!-- 普通"));
        int bodyLum = darkestInLine(area, img, text.indexOf("正文"));

        assertTrue(idLum >= 100,
                "块 ID 行应为浅灰（最暗像素应明显亮于正文），实测 " + idLum);
        assertTrue(commentLum < 80,
                "普通 HTML 注释不是块 ID，不该灰显，实测 " + commentLum);
        assertTrue(bodyLum < 80,
                "正文应保持正常字色，实测 " + bodyLum);
    }

    @Test
    public void hiddenModeCoversIdLineText() throws Exception {
        String text = "mysql 索引索引索引\n"
                + "<!-- ku:abcd2345 status=verified -->\n"
                + "正文内容正文内容正文内容\n";
        JTextArea area = area(text);
        BufferedImage img = paint(area, true);

        int idLum = darkestInLine(area, img, text.indexOf("<!-- ku:"));
        int bodyLum = darkestInLine(area, img, text.indexOf("正文"));
        assertTrue(idLum >= 240, "隐藏模式下列应铺回背景色，实测 " + idLum);
        assertTrue(bodyLum < 80, "正文不受隐藏模式影响，实测 " + bodyLum);
    }

    @Test
    public void selectedIdLineKeepsNormalTextForSelection() throws Exception {
        String text = "mysql 索引索引索引\n"
                + "<!-- ku:abcd2345 -->\n"
                + "正文内容正文内容正文内容\n";
        JTextArea area = area(text);
        int start = text.indexOf("<!-- ku:");
        int end = text.indexOf("\n", start);
        area.select(start, end);
        BufferedImage img = paint(area);

        int idLum = darkestInLine(area, img, start);
        assertTrue(idLum < 80,
                "选中块 ID 行时应保留正常字色，让系统选区照常显示，实测 " + idLum);
    }

    private static JTextArea area(String text) {
        JTextArea area = new JTextArea(text);
        area.setLineWrap(true);
        area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 14));
        area.setBackground(Color.WHITE);
        area.setForeground(Color.BLACK);
        area.setSize(640, 180);
        // 测试不 realize 窗口，手动给根视图一个尺寸，modelToView 才有正常坐标
        area.getUI().getRootView(area).setSize(area.getWidth(), area.getHeight());
        return area;
    }

    private static BufferedImage paint(JTextArea area) {
        return paint(area, false);
    }

    private static BufferedImage paint(JTextArea area, boolean hideText) {
        BufferedImage img = new BufferedImage(area.getWidth(), area.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, img.getWidth(), img.getHeight());
            area.paint(g);
            BlockIdLinePainter.paint(area, g, hideText);
        } finally {
            g.dispose();
        }
        return img;
    }

    private static int darkestInLine(JTextArea area, BufferedImage img, int offset) throws Exception {
        Rectangle2D r = area.modelToView2D(offset);
        int x0 = Math.max(0, (int) r.getX());
        int y0 = Math.max(0, (int) r.getY());
        int x1 = Math.min(img.getWidth(), x0 + 320);
        int y1 = Math.min(img.getHeight(), y0 + Math.max(1, (int) r.getHeight()));
        int darkest = 255;
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                Color c = new Color(img.getRGB(x, y));
                int lum = (299 * c.getRed() + 587 * c.getGreen() + 114 * c.getBlue()) / 1000;
                darkest = Math.min(darkest, lum);
            }
        }
        return darkest;
    }
}