package com.gt;

import com.gt.kb.govern.KbHealthReport;

import javax.swing.BorderFactory;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Window;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.Locale;

/**
 * 体检报告窗口：左边检查项，右边可双击跳转的条目。
 *
 * 生成要读索引向量并两两比对，几千块可能需要几秒，所以先弹空壳再后台跑。
 * 打开后不自动关：跳转时留在原地，方便按清单一条条处理。
 */
public class KbHealthDialog extends JDialog {

    /** 后台生成报告；异常由对话框自己呈现。 */
    public interface Generator {
        KbHealthReport.Report generate();
    }

    /** 跳到某个发现；行号口径与块目录一致（正文内 0 基）。 */
    public interface Jump {
        void toBlock(String noteKey, String blockId, int startLine);
    }

    private static final KbHealthReport.Finding EMPTY =
            new KbHealthReport.Finding("", "", "无。", 0, null, null, null, "");
    private static final Color NOTE_KEY_COLOR = UIColors.TEXT_SECONDARY;

    private final JLabel header = new JLabel("正在体检…");
    private final JLabel sectionSummary = new JLabel(" ", javax.swing.SwingConstants.LEFT);
    private final DefaultListModel<KbHealthReport.Section> sectionModel = new DefaultListModel<>();
    private final JList<KbHealthReport.Section> sectionList = new JList<>(sectionModel);
    private final DefaultListModel<KbHealthReport.Finding> findingModel = new DefaultListModel<>();
    private final JList<KbHealthReport.Finding> findingList = new JList<>(findingModel);
    private final Jump jump;
    private final JPopupMenu findingMenu = new JPopupMenu();
    private KbHealthReport.Finding menuTarget;

    private KbHealthDialog(Window owner, Generator generator, Jump jump) {
        super(owner, "知识库体检", ModalityType.MODELESS);
        this.jump = jump;
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setLayout(new BorderLayout());
        getContentPane().setBackground(UIColors.BG_PRIMARY);

        header.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));
        header.setForeground(UIColors.TEXT_PRIMARY);
        header.setBorder(BorderFactory.createEmptyBorder(10, 12, 8, 12));
        add(header, BorderLayout.NORTH);

        sectionList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        sectionList.setBackground(UIColors.BG_PRIMARY);
        sectionList.setSelectionBackground(UIColors.LIST_SELECTION_BG);
        sectionList.setSelectionForeground(UIColors.LIST_SELECTION_FG);
        sectionList.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));
        sectionList.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                          boolean selected, boolean focused) {
                super.getListCellRendererComponent(list, value, index, selected, focused);
                KbHealthReport.Section s = (KbHealthReport.Section) value;
                setText(s.title() + "（" + s.findings().size() + "）");
                setBorder(BorderFactory.createEmptyBorder(5, 10, 5, 8));
                if (!selected) {
                    setBackground(UIColors.BG_PRIMARY);
                    setForeground(UIColors.TEXT_PRIMARY);
                }
                return this;
            }
        });
        sectionList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                showSection(sectionList.getSelectedValue());
            }
        });
        JScrollPane sectionScroll = new JScrollPane(sectionList);
        sectionScroll.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, UIColors.BORDER_BASE));
        sectionScroll.setPreferredSize(new Dimension(210, 0));

        findingList.setBackground(UIColors.BG_PRIMARY);
        findingList.setSelectionBackground(UIColors.LIST_SELECTION_BG);
        findingList.setSelectionForeground(UIColors.LIST_SELECTION_FG);
        findingList.setCellRenderer(new FindingRenderer());
        findingList.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    jumpTo(selectedFinding());
                }
            }

            @Override
            public void mousePressed(MouseEvent e) {
                maybePopup(e);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                maybePopup(e);
            }
        });

        JMenuItem jumpOther = new JMenuItem("跳到对照块");
        jumpOther.addActionListener(e -> {
            if (menuTarget == null || menuTarget.otherBlockId() == null
                    || menuTarget.otherBlockId().isBlank()) {
                return;
            }
            jumpTo(new KbHealthReport.Finding(menuTarget.otherBlockId(), menuTarget.otherNoteKey(),
                    menuTarget.otherTitle(), 0, null, null, null, ""));
        });
        findingMenu.add(jumpOther);

        sectionSummary.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 11));
        sectionSummary.setForeground(UIColors.TEXT_SECONDARY);
        sectionSummary.setBorder(BorderFactory.createEmptyBorder(6, 12, 6, 12));

        JPanel right = new JPanel(new BorderLayout());
        right.setBackground(UIColors.BG_PRIMARY);
        right.add(sectionSummary, BorderLayout.NORTH);
        JScrollPane findingScroll = new JScrollPane(findingList);
        findingScroll.setBorder(BorderFactory.createEmptyBorder());
        right.add(findingScroll, BorderLayout.CENTER);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, sectionScroll, right);
        split.setResizeWeight(0);
        split.setDividerSize(4);
        split.setBorder(BorderFactory.createEmptyBorder());
        add(split, BorderLayout.CENTER);

        JLabel hint = new JLabel("双击条目跳到对应知识块；对照块在右键菜单里。");
        hint.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 11));
        hint.setForeground(UIColors.TEXT_PLACEHOLDER);
        hint.setBorder(BorderFactory.createEmptyBorder(6, 12, 8, 12));
        add(hint, BorderLayout.SOUTH);

        setSize(880, 560);
        setLocationRelativeTo(owner);

        new SwingWorker<KbHealthReport.Report, Void>() {
            @Override
            protected KbHealthReport.Report doInBackground() {
                return generator.generate();
            }

            @Override
            protected void done() {
                try {
                    fill(get());
                } catch (Exception ex) {
                    Throwable cause = ex.getCause() == null ? ex : ex.getCause();
                    header.setText("体检失败：" + cause.getMessage());
                    header.setForeground(UIColors.DANGER);
                }
            }
        }.execute();
    }

    public static void open(Window owner, Generator generator, Jump jump) {
        new KbHealthDialog(owner, generator, jump).setVisible(true);
    }

    private void fill(KbHealthReport.Report report) {
        header.setForeground(UIColors.TEXT_PRIMARY);
        header.setText("生成时间 " + report.generatedAt() + " · " + report.notes() + " 篇 / "
                + report.blocks() + " 块" + (report.file() == null ? "" : " · " + report.file()));
        sectionModel.clear();
        for (KbHealthReport.Section s : report.sections()) {
            sectionModel.addElement(s);
        }
        if (!sectionModel.isEmpty()) {
            sectionList.setSelectedIndex(0);
        }
    }

    private void showSection(KbHealthReport.Section section) {
        sectionSummary.setText(section == null ? " " : section.summary());
        findingModel.clear();
        if (section == null) {
            return;
        }
        if (section.findings().isEmpty()) {
            findingModel.addElement(EMPTY);
            return;
        }
        for (KbHealthReport.Finding f : section.findings()) {
            findingModel.addElement(f);
        }
    }

    private KbHealthReport.Finding selectedFinding() {
        KbHealthReport.Finding f = findingList.getSelectedValue();
        return f == EMPTY ? null : f;
    }

    private void maybePopup(MouseEvent e) {
        if (!e.isPopupTrigger()) {
            return;
        }
        int idx = findingList.locationToIndex(e.getPoint());
        if (idx < 0) {
            return;
        }
        findingList.setSelectedIndex(idx);
        KbHealthReport.Finding f = findingModel.get(idx);
        if (f == EMPTY || f.otherBlockId() == null || f.otherBlockId().isBlank()) {
            return;
        }
        menuTarget = f;
        findingMenu.show(findingList, e.getX(), e.getY());
    }

    private void jumpTo(KbHealthReport.Finding f) {
        if (f == null || f.noteKey().isBlank()) {
            return;
        }
        dispose();
        jump.toBlock(f.noteKey(), f.blockId(), f.startLine());
    }

    /** 一行一条发现：noteKey · 块ID · 《标题》 · 第 N 行 — 说明。 */
    private static final class FindingRenderer extends JLabel implements javax.swing.ListCellRenderer<KbHealthReport.Finding> {

        FindingRenderer() {
            setOpaque(true);
            setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));
            setBorder(BorderFactory.createEmptyBorder(4, 12, 4, 8));
        }

        @Override
        public Component getListCellRendererComponent(JList<? extends KbHealthReport.Finding> list,
                                                      KbHealthReport.Finding f, int index,
                                                      boolean selected, boolean focused) {
            setBackground(selected ? UIColors.LIST_SELECTION_BG : UIColors.BG_PRIMARY);
            setForeground(selected ? UIColors.LIST_SELECTION_FG : UIColors.TEXT_PRIMARY);
            String text = render(f);
            setText(text);
            setToolTipText("<html><body style='width:480px'>" + escapeHtml(plain(f)) + "</body></html>");
            return this;
        }

        private static String render(KbHealthReport.Finding f) {
            if (f == EMPTY) {
                return "<html><body>无。</body></html>";
            }
            StringBuilder sb = new StringBuilder("<html><body style='padding:1px 0'>");
            if (!f.noteKey().isBlank()) {
                sb.append("<span style='color:").append(hex(NOTE_KEY_COLOR)).append("'>")
                        .append(escapeHtml(f.noteKey())).append("</span> · ");
            }
            if (!f.blockId().isBlank()) {
                sb.append("<b>").append(escapeHtml(f.blockId())).append("</b> · ");
            }
            if (f.title() != null && !f.title().isBlank()) {
                sb.append('《').append(escapeHtml(f.title())).append("》 · ");
            }
            if (f.startLine() > 0) {
                sb.append("第 ").append(f.startLine()).append(" 行 · ");
            }
            if (f.otherBlockId() != null && !f.otherBlockId().isBlank()) {
                sb.append("⇄ ").append(escapeHtml(f.otherNoteKey())).append(" · ")
                        .append(escapeHtml(f.otherBlockId()));
                if (f.otherTitle() != null && !f.otherTitle().isBlank()) {
                    sb.append(" · 《").append(escapeHtml(f.otherTitle())).append('》');
                }
                sb.append(" · ");
            }
            sb.append("— ").append(escapeHtml(f.detail()));
            return sb.append("</body></html>").toString();
        }

        private static String plain(KbHealthReport.Finding f) {
            return f.noteKey() + " · " + f.blockId() + " · " + f.title() + " · " + f.detail();
        }

        private static String hex(Color c) {
            return String.format(Locale.ROOT, "#%06x", c.getRGB() & 0xFFFFFF);
        }

        private static String escapeHtml(String text) {
            if (text == null) {
                return "";
            }
            return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }
    }
}