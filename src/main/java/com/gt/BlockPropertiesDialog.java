package com.gt;

import com.gt.config.ConfigKeys;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.repo.BlockCatalog;
import com.gt.service.NoteService;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.table.AbstractTableModel;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 块属性面板：改 type/scope/by/src/status，看历史版本并回滚。
 *
 * 属性不在这里直接落盘：保存时把改动交回主窗口，走编辑区的正常保存路径。
 * 这样编辑区里还没保存的正文不会被一次属性修改覆盖，也只产生一个版本号。
 */
public class BlockPropertiesDialog extends JDialog {

    /** 面板确认后的改动；类型为空串表示继承笔记。 */
    public record Patch(String type, String scope, String supersededBy, List<String> sources, String status) {
    }

    /** 历史回滚交回主窗口实现：它知道当前编辑的是哪篇、回滚后要不要重载。 */
    public interface RollbackHandler {
        String rollback(long historyId);
    }

    private static final String INHERIT = "（继承笔记）";
    private static final Map<String, String> TYPE_LABELS = new LinkedHashMap<>();
    private static final Map<String, String> STATUS_LABELS = new LinkedHashMap<>();

    static {
        TYPE_LABELS.put(INHERIT, "");
        for (String type : NoteDto.NOTE_TYPES) {
            TYPE_LABELS.put(type, type);
        }
        STATUS_LABELS.put("草稿", BlockMeta.STATUS_DRAFT);
        STATUS_LABELS.put("已验证", BlockMeta.STATUS_VERIFIED);
        STATUS_LABELS.put("已废弃", BlockMeta.STATUS_DEPRECATED);
        STATUS_LABELS.put("已归档", BlockMeta.STATUS_ARCHIVED);
    }

    private final KnowledgeBlock block;
    private final NoteService service;
    private final RollbackHandler rollbackHandler;

    private JComboBox<String> typeBox;
    private JTextField scopeField;
    private JTextField byField;
    private JTextField srcField;
    private JComboBox<String> statusBox;
    private JLabel updatedLabel;
    private HistoryModel historyModel;
    private JTable historyTable;
    private JTextArea historyPreview;
    private JButton rollbackButton;

    private Patch result;

    private BlockPropertiesDialog(Window parent, KnowledgeBlock block, NoteService service,
                                  RollbackHandler rollbackHandler) {
        super(parent, "块属性", ModalityType.APPLICATION_MODAL);
        this.block = block;
        this.service = service;
        this.rollbackHandler = rollbackHandler;
        initUI();
        pack();
        setLocationRelativeTo(parent);
    }

    /** 弹出属性面板；取消或回滚后返回 null。 */
    public static Patch prompt(Window parent, KnowledgeBlock block, NoteService service,
                               RollbackHandler rollbackHandler) {
        BlockPropertiesDialog dialog = new BlockPropertiesDialog(parent, block, service, rollbackHandler);
        dialog.setVisible(true);
        return dialog.result;
    }

    /** 状态的中文名，状态栏与历史列表共用。 */
    public static String statusLabel(String status) {
        String normalized = BlockMeta.normalizeStatus(status);
        for (Map.Entry<String, String> e : STATUS_LABELS.entrySet()) {
            if (e.getValue().equals(normalized)) {
                return e.getKey();
            }
        }
        return normalized;
    }

    private void initUI() {
        JPanel content = new JPanel(new BorderLayout(10, 12));
        content.setBorder(new EmptyBorder(16, 20, 14, 20));
        content.setBackground(UIColors.BG_PRIMARY);

        content.add(buildHeader(), BorderLayout.NORTH);
        content.add(buildBody(), BorderLayout.CENTER);
        content.add(buildButtons(), BorderLayout.SOUTH);

        setContentPane(content);
        getRootPane().setDefaultButton(null);
        getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "cancelProps");
        getRootPane().getActionMap().put("cancelProps", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                result = null;
                dispose();
            }
        });
    }

    private JComponent buildHeader() {
        JPanel header = new JPanel(new BorderLayout(0, 4));
        header.setOpaque(false);
        JLabel title = new JLabel("知识块属性");
        title.setFont(new Font("Microsoft YaHei UI", Font.BOLD, 14));
        title.setForeground(UIColors.TEXT_PRIMARY);
        header.add(title, BorderLayout.NORTH);

        String heading = block.title() == null || block.title().isEmpty() ? "(无标题)" : block.title();
        String lines = "第 " + block.startLine() + "–" + block.endLine() + " 行";
        JLabel meta = new JLabel("<html><span style='font-family:Consolas,monospace'>" + block.id() + "</span>"
                + " · " + escapeHtml(heading) + " · " + escapeHtml(block.noteKey()) + " · " + lines + "</html>");
        meta.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));
        meta.setForeground(UIColors.TEXT_SECONDARY);
        header.add(meta, BorderLayout.CENTER);
        return header;
    }

    private JComponent buildBody() {
        JPanel body = new JPanel(new BorderLayout(0, 10));
        body.setOpaque(false);
        body.add(buildForm(), BorderLayout.NORTH);
        body.add(buildHistory(), BorderLayout.CENTER);
        return body;
    }

    private JComponent buildForm() {
        JPanel form = new JPanel(new GridBagLayout());
        form.setOpaque(false);
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(4, 0, 4, 8);
        gc.anchor = GridBagConstraints.WEST;

        BlockMeta meta = block.meta();
        String type = meta.type() == null ? "" : meta.type();
        List<String> typeItems = new ArrayList<>(TYPE_LABELS.keySet());
        typeBox = new JComboBox<>(typeItems.toArray(new String[0]));
        typeBox.setSelectedItem(type.isEmpty() ? INHERIT : type);

        scopeField = new JTextField(meta.scope());
        byField = new JTextField(meta.supersededBy());
        srcField = new JTextField(String.join(", ", meta.sources()));
        statusBox = new JComboBox<>(STATUS_LABELS.keySet().toArray(new String[0]));
        statusBox.setSelectedItem(statusLabel(meta.status()));

        Long upd = meta.updatedAt();
        updatedLabel = new JLabel(upd == null ? "—" : new SimpleDateFormat("yyyy-MM-dd").format(new Date(upd)));
        updatedLabel.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));
        updatedLabel.setForeground(UIColors.TEXT_SECONDARY);

        addRow(form, gc, 0, "类型", typeBox);
        addRow(form, gc, 1, "适用范围", scopeField);
        addRow(form, gc, 2, "取代者", byField);
        addRow(form, gc, 3, "来源块", srcField);
        addRow(form, gc, 4, "状态", statusBox);
        addRow(form, gc, 5, "更新日期", updatedLabel);

        JLabel hint = new JLabel("<html>属性写在块的 ID 注释行上，跟着笔记文件一起同步；"
                + "类型留空表示继承笔记。<br>取代者填新块 ID（ku_xxxxxxxx）；来源块可填多个，用逗号分隔。</html>");
        hint.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 11));
        hint.setForeground(UIColors.TEXT_SECONDARY);
        gc.gridx = 0;
        gc.gridy = 6;
        gc.gridwidth = 2;
        form.add(hint, gc);
        return form;
    }

    private JComponent buildHistory() {
        JPanel history = new JPanel(new BorderLayout(0, 6));
        history.setOpaque(false);

        JLabel title = new JLabel("历史版本（内容变化时自动留档）");
        title.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));
        title.setForeground(UIColors.TEXT_SECONDARY);
        history.add(title, BorderLayout.NORTH);

        historyModel = new HistoryModel(loadHistory());
        historyTable = new JTable(historyModel) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
        historyTable.setRowHeight(22);
        historyTable.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));
        historyTable.getTableHeader().setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 11));
        historyTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        historyTable.getSelectionModel().addListSelectionListener(e -> showHistoryPreview());
        if (historyModel.getRowCount() > 0) {
            historyTable.setRowSelectionInterval(0, 0);
        }

        historyPreview = new JTextArea(4, 20);
        historyPreview.setEditable(false);
        historyPreview.setLineWrap(true);
        historyPreview.setWrapStyleWord(true);
        historyPreview.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));
        historyPreview.setForeground(UIColors.TEXT_SECONDARY);
        historyPreview.setBackground(UIColors.BG_PRIMARY);

        rollbackButton = new JButton("回滚到这一版");
        rollbackButton.setEnabled(historyModel.getRowCount() > 0);
        rollbackButton.addActionListener(e -> rollbackSelected());

        JPanel previewBox = new JPanel(new BorderLayout(0, 4));
        previewBox.setOpaque(false);
        previewBox.add(new JScrollPane(historyPreview), BorderLayout.CENTER);
        JPanel rollbackRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        rollbackRow.setOpaque(false);
        rollbackRow.add(rollbackButton);
        previewBox.add(rollbackRow, BorderLayout.SOUTH);

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT,
                new JScrollPane(historyTable), previewBox);
        split.setResizeWeight(0.6);
        split.setBorder(null);
        history.add(split, BorderLayout.CENTER);
        return history;
    }

    private JComponent buildButtons() {
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        buttons.setOpaque(false);
        JButton cancel = new JButton("取消");
        JButton save = new JButton("保存");
        cancel.addActionListener(e -> {
            result = null;
            dispose();
        });
        save.addActionListener(e -> save());
        buttons.add(cancel);
        buttons.add(save);
        getRootPane().setDefaultButton(save);
        return buttons;
    }

    private void addRow(JPanel form, GridBagConstraints gc, int row, String label, JComponent field) {
        gc.gridx = 0;
        gc.gridy = row;
        gc.gridwidth = 1;
        JLabel l = new JLabel(label);
        l.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));
        l.setForeground(UIColors.TEXT_PRIMARY);
        form.add(l, gc);
        gc.gridx = 1;
        if (field instanceof JTextField || field instanceof JComboBox) {
            field.setPreferredSize(new Dimension(280, 26));
        }
        form.add(field, gc);
    }

    private List<BlockCatalog.HistoryRow> loadHistory() {
        int max = AppConfig.getInstance().getInt(ConfigKeys.KB_BLOCK_HISTORY_MAX);
        if (max <= 0 || !BlockIdCodec.isValidId(block.id())) {
            return List.of();
        }
        try {
            return service.blockRepository().history(block.id(), max);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private void showHistoryPreview() {
        int row = historyTable.getSelectedRow();
        rollbackButton.setEnabled(row >= 0);
        if (row < 0) {
            historyPreview.setText("");
            return;
        }
        BlockCatalog.HistoryRow h = historyModel.rowAt(historyTable.convertRowIndexToModel(row));
        historyPreview.setText((h.title().isEmpty() ? "(无标题)" : h.title()) + "\n\n" + h.body());
        historyPreview.setCaretPosition(0);
    }

    private void rollbackSelected() {
        int row = historyTable.getSelectedRow();
        if (row < 0 || rollbackHandler == null) {
            return;
        }
        BlockCatalog.HistoryRow h = historyModel.rowAt(historyTable.convertRowIndexToModel(row));
        int choice = JOptionPane.showConfirmDialog(this,
                "把「" + (block.title().isEmpty() ? block.id() : block.title()) + "」的标题和正文恢复为 "
                        + new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date(h.savedAt()))
                        + "（v" + h.noteVersion() + "）保存的那一版？\n\n"
                        + "只恢复标题与正文，块 ID、状态、类型等治理属性保持当前值；回滚本身也是一次普通保存。",
                "回滚块正文", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) {
            return;
        }
        rollbackButton.setEnabled(false);
        try {
            String message = rollbackHandler.rollback(h.id());
            JOptionPane.showMessageDialog(this, message, "回滚完成", JOptionPane.INFORMATION_MESSAGE);
            result = null;
            dispose();
        } catch (Exception e) {
            JOptionPane.showMessageDialog(this, "回滚失败：" + e.getMessage(),
                    "回滚失败", JOptionPane.ERROR_MESSAGE);
            rollbackButton.setEnabled(true);
        }
    }

    private void save() {
        String type = TYPE_LABELS.getOrDefault(String.valueOf(typeBox.getSelectedItem()), "");
        String scope = scopeField.getText() == null ? "" : scopeField.getText().strip();

        String by = BlockIdCodec.normalizeRef(byField.getText());
        if (!by.isEmpty() && !BlockIdCodec.isValidId(by)) {
            JOptionPane.showMessageDialog(this, "取代者只能填块 ID（形如 ku_xxxxxxxx），收到：" + by,
                    "属性不合法", JOptionPane.WARNING_MESSAGE);
            return;
        }

        List<String> sources = new ArrayList<>();
        String rawSrc = srcField.getText() == null ? "" : srcField.getText();
        for (String part : rawSrc.split("[,，\\s]+")) {
            if (part.isBlank()) {
                continue;
            }
            String ref = BlockIdCodec.normalizeRef(part);
            if (!BlockIdCodec.isValidId(ref)) {
                JOptionPane.showMessageDialog(this, "来源只能填块 ID（形如 ku_xxxxxxxx），收到：" + part,
                        "属性不合法", JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (!sources.contains(ref)) {
                sources.add(ref);
            }
        }

        String status = STATUS_LABELS.getOrDefault(String.valueOf(statusBox.getSelectedItem()),
                BlockMeta.STATUS_DRAFT);
        result = new Patch(type, scope, by, sources, status);
        dispose();
    }

    private static String escapeHtml(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** 只读历史版本表；行数据保持目录返回的顺序（新→旧）。 */
    private static class HistoryModel extends AbstractTableModel {
        private final List<BlockCatalog.HistoryRow> rows;
        private final String[] columns = {"版本", "保存时间", "标题", "状态"};

        HistoryModel(List<BlockCatalog.HistoryRow> rows) {
            this.rows = rows;
        }

        BlockCatalog.HistoryRow rowAt(int index) {
            return rows.get(index);
        }

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return columns.length;
        }

        @Override
        public String getColumnName(int column) {
            return columns[column];
        }

        @Override
        public Object getValueAt(int rowIndex, int columnIndex) {
            BlockCatalog.HistoryRow h = rows.get(rowIndex);
            return switch (columnIndex) {
                case 0 -> "v" + h.noteVersion();
                case 1 -> new SimpleDateFormat("MM-dd HH:mm").format(new Date(h.savedAt()));
                case 2 -> h.title();
                default -> statusLabel(h.status());
            };
        }
    }
}