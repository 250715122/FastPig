package com.gt;

import com.gt.config.ConfigKeys;
import com.gt.kb.SnapshotExporter;
import com.gt.kb.shard.StorageMigrationV2;
import com.gt.storage.NoteFileStorage;
import com.gt.vector.VectorSearchManager;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * 设置对话框
 * 提供应用程序的各项配置功能
 */
public class SettingsDialog extends JDialog {
    
    private final JFrame parent;
    private final AppConfig config;
    private final CardLayout cardLayout;
    private final JPanel contentPanel;
    
    // 左侧导航列表
    private final String[] categories = {
        "云同步", "编辑器", "界面", "安全", "快捷键", "全局热键", "检索", "索引", "知识库", "关于"
    };
    private JList<String> categoryList;
    
    // 配置面板
    private CloudSyncPanel cloudSyncPanel;
    private EditorPanel editorPanel;
    private UIPanel uiPanel;
    private SecurityPanel securityPanel;
    private ShortcutsPanel shortcutsPanel;
    private AboutPanel aboutPanel;
    
    // 由 ConfigKeys 自动生成的面板
    private final List<ConfigFormPanel> formPanels = new ArrayList<>();
    private ConfigFormPanel hotkeyPanel;
    private ConfigFormPanel searchPanel;
    private ConfigFormPanel indexPanel;
    private ConfigFormPanel kbPanel;
    
    // 底部按钮
    private JButton saveButton;
    private JButton cancelButton;
    private JButton applyButton;
    
    public SettingsDialog(JFrame parent) {
        super(parent, "设置", true);
        this.parent = parent;
        this.config = AppConfig.getInstance();
        this.cardLayout = new CardLayout();
        this.contentPanel = new JPanel(cardLayout);
        
        initializeComponents();
        layoutComponents();
        bindEvents();
        loadConfiguration();
        
        // 应用当前主题
        applyTheme();

        // Windows 原生标题栏/边框（非 Swing 客户区）：在窗口显示后再应用
        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowOpened(java.awt.event.WindowEvent e) {
                WindowsTitleBarUtil.applyForCurrentTheme(SettingsDialog.this);
            }

            @Override
            public void windowActivated(java.awt.event.WindowEvent e) {
                WindowsTitleBarUtil.applyForCurrentTheme(SettingsDialog.this);
            }
        });
        
        setSize(900, 600);
        setLocationRelativeTo(parent);
        setResizable(false);
    }
    
    /**
     * 初始化组件
     */
    private void initializeComponents() {
        // 左侧分类列表
        categoryList = new JList<>(categories);
        categoryList.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 14));
        categoryList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        categoryList.setSelectedIndex(0);
        categoryList.setFixedCellHeight(50);
        categoryList.setBackground(UIColors.BG_SECONDARY);
        categoryList.setBorder(new EmptyBorder(10, 10, 10, 10));
        
        // 自定义列表渲染器
        categoryList.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value,
                    int index, boolean isSelected, boolean cellHasFocus) {
                JLabel label = (JLabel) super.getListCellRendererComponent(
                    list, value, index, isSelected, cellHasFocus);
                label.setBorder(new EmptyBorder(10, 15, 10, 15));
                label.setOpaque(true);
                
                if (isSelected) {
                    label.setBackground(UIColors.LIST_SELECTION_BG);
                    label.setForeground(UIColors.LIST_SELECTION_FG);
                    label.setFont(label.getFont().deriveFont(Font.BOLD));
                } else {
                    label.setBackground(UIColors.BG_SECONDARY);
                    label.setForeground(UIColors.TEXT_PRIMARY);
                }
                
                // 添加图标
                String icon = switch (String.valueOf(value)) {
                    case "云同步" -> "☁";
                    case "编辑器" -> "✏";
                    case "界面" -> "🎨";
                    case "安全" -> "🔒";
                    case "快捷键" -> "⌨";
                    case "全局热键" -> "🌐";
                    case "检索" -> "🔍";
                    case "索引" -> "🗂";
                    case "知识库" -> "📚";
                    case "关于" -> "ℹ";
                    default -> "";
                };
                label.setText(" " + icon + "  " + value);
                
                return label;
            }
        });
        
        // 创建各个配置面板
        cloudSyncPanel = new CloudSyncPanel(this);
        editorPanel = new EditorPanel(this);
        uiPanel = new UIPanel(this);
        securityPanel = new SecurityPanel(this);
        shortcutsPanel = new ShortcutsPanel(this);
        aboutPanel = new AboutPanel(this);
        
        hotkeyPanel = new ConfigFormPanel(this, ConfigKeys.Category.HOTKEY, "🌐 全局热键");
        searchPanel = new ConfigFormPanel(this, ConfigKeys.Category.SEARCH, "🔍 检索配置");
        indexPanel = new ConfigFormPanel(this, ConfigKeys.Category.INDEX, "🗂 索引配置");
        kbPanel = new ConfigFormPanel(this, ConfigKeys.Category.KB, "📚 知识库配置");
        formPanels.add(hotkeyPanel);
        formPanels.add(searchPanel);
        formPanels.add(indexPanel);
        formPanels.add(kbPanel);
        
        // 添加到卡片布局
        contentPanel.add(cloudSyncPanel, "云同步");
        contentPanel.add(editorPanel, "编辑器");
        contentPanel.add(uiPanel, "界面");
        contentPanel.add(securityPanel, "安全");
        contentPanel.add(shortcutsPanel, "快捷键");
        contentPanel.add(hotkeyPanel, "全局热键");
        contentPanel.add(searchPanel, "检索");
        contentPanel.add(indexPanel, "索引");
        contentPanel.add(kbPanelWithActions(), "知识库");
        contentPanel.add(aboutPanel, "关于");
        
        // 底部按钮
        saveButton = UIComponents.createPrimaryButton("保存");
        cancelButton = UIComponents.createSecondaryButton("取消");
        applyButton = UIComponents.createSecondaryButton("应用");
    }
    
    /**
     * 知识库配置页 = 配置表单 + 迁移入口。迁移本身要先 dry-run、再自动备份，
     * 所以按钮只负责串起这两步，真正的写盘逻辑在 StorageMigrationV2 里。
     */
    private JPanel kbPanelWithActions() {
        JPanel wrapper = new JPanel(new BorderLayout(0, 10));
        wrapper.setOpaque(false);
        wrapper.add(kbPanel, BorderLayout.CENTER);
        JPanel row = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        row.setOpaque(false);
        JButton migrate = UIComponents.createSecondaryButton("迁移到分片存储（v2）");
        migrate.setToolTipText("先 dry-run 规划，确认后自动备份再迁移；迁移期间请勿编辑或同步");
        migrate.addActionListener(e -> runStorageMigration());
        row.add(migrate);
        JButton export = UIComponents.createSecondaryButton("导出知识快照");
        export.setToolTipText("把 AI 档位此刻能读到的知识导出成 blocks.jsonl + by-topic；敏感规则同样生效");
        export.addActionListener(e -> runSnapshotExport());
        row.add(export);
        wrapper.add(row, BorderLayout.SOUTH);
        return wrapper;
    }

    private void runStorageMigration() {
        int first = JOptionPane.showConfirmDialog(this,
                "迁移会把每篇笔记的 note.md 拆成分片文件，开始前会自动备份整个 notes 目录。\n"
                        + "缺少块 ID 的块会先补 ID（只增注释行，不改正文）。\n"
                        + "迁移期间请勿编辑笔记或执行云同步，完成后重启 FastPig。\n\n"
                        + "先执行 dry-run 规划（不写任何文件）？",
                "迁移存储格式 v2", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        if (first != JOptionPane.YES_OPTION) {
            return;
        }
        Path notesDir = Paths.get(System.getProperty("user.dir"), "notes");
        new SwingWorker<StorageMigrationV2.Summary, Void>() {
            @Override
            protected StorageMigrationV2.Summary doInBackground() {
                StorageMigrationV2.Options options = migrationOptions(true);
                return StorageMigrationV2.run(notesDir, options);
            }

            @Override
            protected void done() {
                StorageMigrationV2.Summary summary;
                try {
                    summary = get();
                } catch (Exception e) {
                    ToastNotification.showError(parent, "dry-run 失败: " + e.getMessage());
                    return;
                }
                String report = StorageMigrationV2.describe(summary, true);
                if (summary.blocked() || summary.failed() > 0) {
                    showReport("迁移前置检查未通过", report);
                    return;
                }
                int go = JOptionPane.showConfirmDialog(SettingsDialog.this,
                        report + "\n现在开始迁移？迁移期间请不要编辑笔记或同步。",
                        "确认迁移", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
                if (go != JOptionPane.YES_OPTION) {
                    return;
                }
                runRealMigration(notesDir);
            }
        }.execute();
    }

    private void runRealMigration(Path notesDir) {
        new SwingWorker<StorageMigrationV2.Summary, Void>() {
            @Override
            protected StorageMigrationV2.Summary doInBackground() {
                StorageMigrationV2.Options options = migrationOptions(false);
                return StorageMigrationV2.run(notesDir, options);
            }

            @Override
            protected void done() {
                StorageMigrationV2.Summary summary;
                try {
                    summary = get();
                } catch (Exception e) {
                    ToastNotification.showError(parent, "迁移失败: " + e.getMessage());
                    return;
                }
                String report = StorageMigrationV2.describe(summary, false);
                showReport(summary.failed() == 0 && !summary.blocked() ? "迁移完成" : "迁移未全部完成", report);
                if (summary.failed() == 0 && !summary.blocked()) {
                    ToastNotification.showSuccess(parent, "存储格式已迁移，请重启 FastPig");
                }
            }
        }.execute();
    }

    private static StorageMigrationV2.Options migrationOptions(boolean dryRun) {
        StorageMigrationV2.Options options = new StorageMigrationV2.Options();
        options.dryRun = dryRun;
        options.out = new java.io.PrintStream(new java.io.ByteArrayOutputStream(), true,
                java.nio.charset.StandardCharsets.UTF_8);
        return options;
    }

    private void showReport(String title, String report) {
        JTextArea area = new JTextArea(report, 18, 80);
        area.setEditable(false);
        area.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 13));
        JOptionPane.showMessageDialog(this, new JScrollPane(area), title,
                JOptionPane.INFORMATION_MESSAGE);
    }

    /**
     * 导出知识快照：口径与检索一致（可见性/敏感/状态过滤），产物可直接进 git 审阅。
     */
    private void runSnapshotExport() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("选择快照导出目录");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        Path target = chooser.getSelectedFile().toPath();
        Path base = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        if (SnapshotExporter.isNoteBase(target)) {
            ToastNotification.showError(parent, "导出目录不能是笔记库或安装目录");
            return;
        }
        new SwingWorker<SnapshotExporter.Result, Void>() {
            @Override
            protected SnapshotExporter.Result doInBackground() {
                return SnapshotExporter.select(new NoteFileStorage(base.toString()).scanAllNotes());
            }

            @Override
            protected void done() {
                SnapshotExporter.Result result;
                try {
                    result = get();
                    SnapshotExporter.write(target, base, result);
                } catch (Exception e) {
                    ToastNotification.showError(parent, "导出失败: " + e.getMessage());
                    return;
                }
                SnapshotExporter.Counts c = result.counts();
                ToastNotification.showSuccess(parent, "快照已导出: " + c.exportedNotes()
                        + " 篇 / " + c.exportedBlocks() + " 块 → " + target);
            }
        }.execute();
    }

    /**
     * 布局组件
     */
    private void layoutComponents() {
        setLayout(new BorderLayout());
        
        // 左侧导航面板
        JScrollPane leftScrollPane = new JScrollPane(categoryList);
        leftScrollPane.setPreferredSize(new Dimension(180, 0));
        leftScrollPane.setBorder(null);
        leftScrollPane.setBackground(UIColors.BG_SECONDARY);
        leftScrollPane.getViewport().setBackground(UIColors.BG_SECONDARY);
        
        // 右侧内容面板
        contentPanel.setBackground(UIColors.BG_PRIMARY);
        contentPanel.setBorder(new EmptyBorder(20, 20, 20, 20));
        
        // 底部按钮面板
        JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 10));
        buttonPanel.setBackground(UIColors.BG_SECONDARY);
        buttonPanel.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, UIColors.BORDER_BASE));
        buttonPanel.add(applyButton);
        buttonPanel.add(cancelButton);
        buttonPanel.add(saveButton);
        
        // 主布局
        add(leftScrollPane, BorderLayout.WEST);
        add(contentPanel, BorderLayout.CENTER);
        add(buttonPanel, BorderLayout.SOUTH);
        
        // ESC 键关闭对话框
        getRootPane().registerKeyboardAction(
            e -> dispose(),
            KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
            JComponent.WHEN_IN_FOCUSED_WINDOW
        );
        
        // Ctrl+, 键也可以关闭对话框（与打开保持一致）
        getRootPane().registerKeyboardAction(
            e -> dispose(),
            KeyStroke.getKeyStroke(KeyEvent.VK_COMMA, KeyEvent.CTRL_DOWN_MASK),
            JComponent.WHEN_IN_FOCUSED_WINDOW
        );
    }
    
    /**
     * 绑定事件
     */
    private void bindEvents() {
        // 分类列表选择事件
        categoryList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                String selected = categoryList.getSelectedValue();
                cardLayout.show(contentPanel, selected);
            }
        });
        
        // 保存按钮
        saveButton.addActionListener(e -> {
            if (saveConfiguration()) {
                ToastNotification.showSuccess(parent, "配置保存成功");
                dispose();
            }
        });
        
        // 取消按钮
        cancelButton.addActionListener(e -> dispose());
        
        // 应用按钮
        applyButton.addActionListener(e -> {
            if (saveConfiguration()) {
                ToastNotification.showSuccess(parent, "配置已应用");
            }
        });
    }
    
    /**
     * 从配置文件加载配置到界面
     */
    private void loadConfiguration() {
        cloudSyncPanel.loadConfig();
        editorPanel.loadConfig();
        uiPanel.loadConfig();
        for (ConfigFormPanel panel : formPanels) {
            panel.loadConfig();
        }
    }
    
    /**
     * 保存配置
     */
    private boolean saveConfiguration() {
        try {
            // 验证配置
            if (!cloudSyncPanel.validateConfig()) {
                categoryList.setSelectedIndex(0);
                return false;
            }
            if (!editorPanel.validateConfig()) {
                categoryList.setSelectedIndex(1);
                return false;
            }
            if (!uiPanel.validateConfig()) {
                categoryList.setSelectedIndex(2);
                return false;
            }
            for (int i = 0; i < formPanels.size(); i++) {
                if (!formPanels.get(i).validateConfig()) {
                    categoryList.setSelectedIndex(5 + i);
                    return false;
                }
            }
            
            boolean needReindex = false;
            boolean hotkeyChanged = false;
            for (ConfigFormPanel panel : formPanels) {
                needReindex |= panel.hasReindexChanges();
                hotkeyChanged |= panel.hasHotkeyChanges();
            }
            
            // 保存配置
            cloudSyncPanel.saveConfig();
            editorPanel.saveConfig();
            uiPanel.saveConfig();
            for (ConfigFormPanel panel : formPanels) {
                panel.saveConfig();
            }
            
            // 持久化到文件
            config.save();
            
            // 应用配置
            applyConfiguration();
            
            if (hotkeyChanged) {
                ToastNotification.showSuccess(parent, "热键已保存，重启后生效");
            }
            if (needReindex) {
                promptRebuildIndex();
            }
            
            return true;
        } catch (Exception e) {
            ToastNotification.showError(parent, "保存配置失败: " + e.getMessage());
            return false;
        }
    }
    
    /**
     * 改了影响索引内容的项后，旧索引里的摘要/向量仍是按旧参数生成的，
     * 差量比对只看 blockHash，不会自动重算，必须显式全量重建。
     */
    private void promptRebuildIndex() {
        int choice = JOptionPane.showConfirmDialog(this,
            "此修改需要重建索引才能完全生效，现在重建？\n（重建期间检索结果可能不完整）",
            "重建向量索引", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE);
        if (choice != JOptionPane.YES_OPTION) {
            return;
        }
        Path notesDir = Paths.get(System.getProperty("user.dir"), "notes");
        VectorSearchManager.getInstance().rebuildAllIndex(notesDir, (current, total) ->
            UnifiedNoteAppFrame.updateStartupStatus("正在重建向量索引 " + current + "/" + total + "..."),
            () -> UnifiedNoteAppFrame.updateStartupStatus("就绪"));
    }
    
    /**
     * 应用配置（立即生效）
     */
    private void applyConfiguration() {
        // 应用编辑器配置
        editorPanel.applyConfig();
        
        // 其他配置在下次启动时生效
        // 可以在这里添加更多立即生效的配置
    }
    
    /**
     * 获取父窗口
     */
    public UnifiedNoteAppFrame getParentFrame() {
        return (UnifiedNoteAppFrame) parent;
    }
    
    /**
     * 获取配置管理器
     */
    public AppConfig getConfig() {
        return config;
    }
    
    /**
     * 应用主题到对话框
     */
    public void applyTheme() {
        ThemeManager themeManager = ThemeManager.getInstance();
        
        // 应用对话框背景
        getContentPane().setBackground(UIColors.BG_PRIMARY);
        
        // 应用分类列表主题
        categoryList.setBackground(UIColors.BG_SECONDARY);
        categoryList.repaint();
        
        // 遍历所有组件，更新左侧面板、内容面板、底部按钮面板
        for (Component comp : getContentPane().getComponents()) {
            if (comp instanceof JScrollPane) {
                // 左侧滚动面板
                JScrollPane scrollPane = (JScrollPane) comp;
                scrollPane.setBackground(UIColors.BG_SECONDARY);
                scrollPane.getViewport().setBackground(UIColors.BG_SECONDARY);
            } else if (comp instanceof JPanel) {
                JPanel panel = (JPanel) comp;
                
                // 判断是内容面板还是按钮面板
                if (panel == contentPanel) {
                    // 内容面板
                    contentPanel.setBackground(UIColors.BG_PRIMARY);
                } else {
                    // 按钮面板
                    panel.setBackground(UIColors.BG_SECONDARY);
                    panel.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, UIColors.BORDER_BASE));
                }
            }
        }
        
        // 应用内容面板主题
        themeManager.applyTheme(contentPanel);
        
        // 应用各个配置面板主题
        if (cloudSyncPanel != null) {
            cloudSyncPanel.setBackground(UIColors.BG_PRIMARY);
            themeManager.applyTheme(cloudSyncPanel);
        }
        if (editorPanel != null) {
            editorPanel.setBackground(UIColors.BG_PRIMARY);
            themeManager.applyTheme(editorPanel);
        }
        if (uiPanel != null) {
            uiPanel.setBackground(UIColors.BG_PRIMARY);
            themeManager.applyTheme(uiPanel);
        }
        if (shortcutsPanel != null) {
            shortcutsPanel.setBackground(UIColors.BG_PRIMARY);
            themeManager.applyTheme(shortcutsPanel);
        }
        if (aboutPanel != null) {
            aboutPanel.setBackground(UIColors.BG_PRIMARY);
            themeManager.applyTheme(aboutPanel);
        }
        for (ConfigFormPanel panel : formPanels) {
            panel.setBackground(UIColors.BG_PRIMARY);
            themeManager.applyTheme(panel);
        }
        
        // 重绘对话框
        repaint();
        revalidate();
    }
}

