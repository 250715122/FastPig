package com.gt;

import com.gt.kb.model.KnowledgeBlock;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.util.List;

/**
 * 提炼对话框：选目标笔记与块标题。
 *
 * 只收集两个输入，不落盘；目标笔记是否存在、是否私密由调用方校验，
 * 新块正文由 {@link com.gt.kb.distill.DistillWorkflow} 按模板渲染。
 */
public class KbDistillDialog extends JDialog {

    /** 用户确认的目标：笔记 key 与块标题。 */
    public record Target(String noteKey, String title) {
    }

    private final JComboBox<String> noteBox;
    private final JTextField titleField;
    private Target result;

    private KbDistillDialog(Window parent, KnowledgeBlock source, String selection, List<String> noteKeys) {
        super(parent, "提炼为知识", ModalityType.APPLICATION_MODAL);
        noteBox = new JComboBox<>(noteKeys.toArray(new String[0]));
        noteBox.setEditable(true);
        titleField = new JTextField(guessTitle(selection), 32);
        initUI(source);
        pack();
        setLocationRelativeTo(parent);
    }

    /** 弹出对话框；取消返回 null。 */
    public static Target prompt(Window parent, KnowledgeBlock source, String selection, List<String> noteKeys) {
        KbDistillDialog dialog = new KbDistillDialog(parent, source, selection, noteKeys);
        dialog.setVisible(true);
        return dialog.result;
    }

    private void initUI(KnowledgeBlock source) {
        JPanel content = new JPanel(new BorderLayout(10, 12));
        content.setBorder(new EmptyBorder(16, 20, 14, 20));
        content.setBackground(UIColors.BG_PRIMARY);

        JLabel header = new JLabel("从「" + displayTitle(source) + "」提炼一个新知识块");
        header.setFont(header.getFont().deriveFont(Font.BOLD, 14f));
        header.setForeground(UIColors.TEXT_PRIMARY);
        content.add(header, BorderLayout.NORTH);

        JPanel form = new JPanel(new GridBagLayout());
        form.setOpaque(false);
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(4, 0, 4, 8);
        c.anchor = GridBagConstraints.WEST;
        c.gridx = 0;
        c.gridy = 0;
        form.add(new JLabel("目标笔记"), c);
        c.gridx = 1;
        c.weightx = 1;
        c.fill = GridBagConstraints.HORIZONTAL;
        form.add(noteBox, c);
        c.gridy = 1;
        c.gridx = 0;
        c.weightx = 0;
        c.fill = GridBagConstraints.NONE;
        form.add(new JLabel("块标题"), c);
        c.gridx = 1;
        c.weightx = 1;
        c.fill = GridBagConstraints.HORIZONTAL;
        form.add(titleField, c);
        c.gridy = 2;
        c.gridx = 0;
        c.gridwidth = 2;
        c.weightx = 1;
        JLabel hint = new JLabel("<html>新块追加到目标笔记末尾，标 src=（来源块有 ID 时）、状态草稿；"
                + "原始块按 kb.distill.backlink 回链。</html>");
        hint.setForeground(UIColors.TEXT_SECONDARY);
        hint.setFont(hint.getFont().deriveFont(11f));
        form.add(hint, c);
        content.add(form, BorderLayout.CENTER);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.setOpaque(false);
        JButton cancel = new JButton("取消");
        cancel.addActionListener(e -> {
            result = null;
            dispose();
        });
        JButton ok = new JButton("提炼");
        ok.addActionListener(e -> confirm());
        buttons.add(cancel);
        buttons.add(ok);
        content.add(buttons, BorderLayout.SOUTH);

        setContentPane(content);
        getRootPane().setDefaultButton(ok);
        getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke("ESCAPE"), "cancelDistill");
        getRootPane().getActionMap().put("cancelDistill", new AbstractAction() {
            @Override
            public void actionPerformed(java.awt.event.ActionEvent e) {
                result = null;
                dispose();
            }
        });
    }

    private void confirm() {
        Object rawKey = noteBox.isEditable()
                ? noteBox.getEditor().getItem() : noteBox.getSelectedItem();
        String key = rawKey == null ? "" : rawKey.toString().strip();
        String title = titleField.getText() == null ? "" : titleField.getText().strip();
        if (key.isEmpty()) {
            JOptionPane.showMessageDialog(this, "请选择目标笔记", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (title.isEmpty()) {
            JOptionPane.showMessageDialog(this, "块标题不能为空", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        result = new Target(key, title);
        dispose();
    }

    private static String displayTitle(KnowledgeBlock block) {
        String title = block.title() == null ? "" : block.title().strip();
        return title.isEmpty() ? block.id() : title;
    }

    /** 标题猜测：取选中文本第一行有内容的字，去掉 Markdown 前缀，压到 40 字以内。 */
    static String guessTitle(String selection) {
        if (selection == null) {
            return "";
        }
        for (String line : selection.split("\r?\n")) {
            String v = line.strip().replaceAll("^#{1,6}\\s+", "").replaceAll("^[-*+>]\\s+", "");
            if (!v.isEmpty()) {
                return v.length() > 40 ? v.substring(0, 40) : v;
            }
        }
        return "";
    }
}