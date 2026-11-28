package com.gt;

import com.gt.kb.model.BlockMeta;
import com.gt.kb.search.RrfFusion.Channel;
import com.gt.vector.LuceneVectorSearchService.VectorSearchResult;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.text.BadLocationException;
import java.awt.*;
import java.awt.event.*;
import java.util.List;
import java.util.function.Consumer;

/**
 * 向量检索结果面板 - 显示 Top10 候选列表
 * 
 * 样式参考现有的 suggestList，支持键盘导航和主题切换
 */
public class VectorSearchPanel extends JWindow {
    
    /** 右键治理回调：面板只管界面，改状态与打开属性面板由主窗口实现。 */
    public interface GovernanceHandler {
        /** @return 状态栏提示语；抛异常表示失败。 */
        String markStatus(VectorSearchResult result, String status);
        void openProperties(VectorSearchResult result);
    }

    private JList<VectorSearchResult> resultList;
    private DefaultListModel<VectorSearchResult> listModel;
    private Consumer<VectorSearchResult> onSelectCallback;
    private GovernanceHandler governance;
    private JLabel statusLabel;
    
    // 主题颜色
    private Color backgroundColor = new Color(45, 45, 45);
    private Color foregroundColor = new Color(220, 220, 220);
    private Color selectionColor = new Color(70, 130, 180);
    private Color borderColor = new Color(80, 80, 80);
    
    // 跟随主窗口移动
    private JTextArea targetTextArea;
    private Window ownerWindow;
    private ComponentListener ownerListener;
    
    public VectorSearchPanel(Window owner) {
        super(owner);
        this.ownerWindow = owner;
        initComponents();
        setupOwnerListener();
    }
    
    private void initComponents() {
        // 不设置 AlwaysOnTop，让面板跟随主窗口的 z-order
        // 切换窗口时面板会正常被其他窗口遮盖
        // 禁止窗口获取焦点，保持输入框焦点
        setFocusableWindowState(false);
        
        // 主面板
        JPanel mainPanel = new JPanel(new BorderLayout());
        mainPanel.setBackground(backgroundColor);
        mainPanel.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(borderColor, 1),
            BorderFactory.createEmptyBorder(5, 5, 5, 5)
        ));
        
        // 标题标签
        JLabel titleLabel = new JLabel("向量检索结果");
        titleLabel.setFont(titleLabel.getFont().deriveFont(Font.BOLD, 12f));
        titleLabel.setForeground(foregroundColor);
        titleLabel.setBorder(new EmptyBorder(0, 5, 5, 5));
        mainPanel.add(titleLabel, BorderLayout.NORTH);
        
        // 结果列表
        listModel = new DefaultListModel<>();
        resultList = new JList<>(listModel);
        resultList.setCellRenderer(new ResultCellRenderer());
        resultList.setBackground(backgroundColor);
        resultList.setForeground(foregroundColor);
        resultList.setSelectionBackground(selectionColor);
        resultList.setSelectionForeground(Color.WHITE);
        resultList.setFixedCellHeight(28); // 单行显示
        resultList.setBorder(null);
        resultList.setFocusable(false); // 禁止列表获取焦点
        
        // 列表选择事件；右键弹出块治理菜单
        resultList.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (SwingUtilities.isRightMouseButton(e)) {
                    return;
                }
                if (e.getClickCount() == 2 || e.getClickCount() == 1) {
                    selectCurrent();
                }
            }

            @Override
            public void mousePressed(MouseEvent e) {
                if (e.isPopupTrigger()) {
                    showGovernanceMenu(e);
                }
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                if (e.isPopupTrigger()) {
                    showGovernanceMenu(e);
                }
            }
        });
        
        resultList.addKeyListener(new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_ENTER) {
                    selectCurrent();
                } else if (e.getKeyCode() == KeyEvent.VK_ESCAPE) {
                    hidePanel();
                }
            }
        });
        
        // 直接添加列表，不使用滚动条
        mainPanel.add(resultList, BorderLayout.CENTER);
        
        // 状态栏
        statusLabel = new JLabel(" ");
        statusLabel.setFont(statusLabel.getFont().deriveFont(10f));
        statusLabel.setForeground(new Color(150, 150, 150));
        statusLabel.setBorder(new EmptyBorder(5, 5, 0, 5));
        mainPanel.add(statusLabel, BorderLayout.SOUTH);
        
        add(mainPanel);
        pack();
    }
    
    /**
     * 设置主窗口监听器，实现面板跟随主窗口移动
     */
    private void setupOwnerListener() {
        if (ownerWindow == null) return;
        
        ownerListener = new ComponentAdapter() {
            @Override
            public void componentMoved(ComponentEvent e) {
                updatePosition();
            }
            
            @Override
            public void componentResized(ComponentEvent e) {
                updatePosition();
            }
        };
        
        ownerWindow.addComponentListener(ownerListener);
    }
    
    /**
     * 更新面板位置（跟随主窗口）
     */
    private void updatePosition() {
        if (!isVisible() || targetTextArea == null) {
            return;
        }
        
        try {
            // 宽度为编辑区的一半
            int panelWidth = targetTextArea.getWidth() / 2;
            setSize(panelWidth, getHeight());
            
            Rectangle caretRect = targetTextArea.modelToView(targetTextArea.getCaretPosition());
            if (caretRect == null) return;
            
            Point screenLoc = targetTextArea.getLocationOnScreen();
            int x = screenLoc.x;
            int y = screenLoc.y + caretRect.y + caretRect.height + 5;
            
            Dimension screenSize = Toolkit.getDefaultToolkit().getScreenSize();
            if (x + panelWidth > screenSize.width) {
                x = screenSize.width - panelWidth;
            }
            if (y + getHeight() > screenSize.height) {
                y = screenLoc.y + caretRect.y - getHeight() - 5;
            }
            if (y < 0) {
                y = 0;
            }
            
            setLocation(x, y);
        } catch (Exception e) {
            // 忽略位置更新异常
        }
    }
    
    /**
     * 设置搜索结果
     */
    public void setResults(List<VectorSearchResult> results, String query) {
        listModel.clear();
        for (VectorSearchResult result : results) {
            listModel.addElement(result);
        }
        
        if (!results.isEmpty()) {
            resultList.setSelectedIndex(0);
            statusLabel.setText(String.format("找到 %d 条相关结果", results.size()));
        } else {
            statusLabel.setText("未找到相关结果");
        }
        
        pack();
    }
    
    /**
     * 设置选择回调
     */
    public void setOnSelectCallback(Consumer<VectorSearchResult> callback) {
        this.onSelectCallback = callback;
    }

    /** 主窗口注入治理回调后，右键菜单才会启用块治理项。 */
    public void setGovernanceHandler(GovernanceHandler handler) {
        this.governance = handler;
    }
    
    /**
     * 显示在指定位置
     */
    public void showAt(int x, int y) {
        setLocation(x, y);
        setVisible(true);
        // 不获取焦点，让输入框保持焦点以便继续输入
    }
    
    /**
     * 显示在组件下方
     */
    public void showBelow(Component component) {
        Point loc = component.getLocationOnScreen();
        int x = loc.x;
        int y = loc.y + component.getHeight();
        
        // 确保不超出屏幕
        Dimension screenSize = Toolkit.getDefaultToolkit().getScreenSize();
        if (x + getWidth() > screenSize.width) {
            x = screenSize.width - getWidth();
        }
        if (y + getHeight() > screenSize.height) {
            y = loc.y - getHeight();
        }
        
        showAt(x, y);
    }
    
    /**
     * 显示在文本区域的光标下方
     * @param textArea 文本区域组件
     */
    public void showBelowCaret(JTextArea textArea) {
        // 保存引用，用于跟随主窗口移动时重新计算位置
        this.targetTextArea = textArea;
        
        try {
            // 宽度为编辑区的一半
            int panelWidth = textArea.getWidth() / 2;
            // 高度根据结果数量动态计算：行高 * 数量 + 标题 + 状态栏 + 边距
            int rowHeight = 28;
            int headerHeight = 25; // 标题高度
            int statusHeight = 20; // 状态栏高度
            int padding = 20; // 边距
            int itemCount = listModel.size();
            int panelHeight = headerHeight + (rowHeight * itemCount) + statusHeight + padding;
            
            // 获取光标位置的矩形
            Rectangle caretRect = textArea.modelToView(textArea.getCaretPosition());
            if (caretRect == null) {
                // 回退到组件下方显示
                showBelow(textArea);
                return;
            }
            
            // 计算屏幕坐标 - x 与编辑区左边对齐
            Point screenLoc = textArea.getLocationOnScreen();
            int x = screenLoc.x;
            int y = screenLoc.y + caretRect.y + caretRect.height + 5; // 光标下方 5 像素
            
            // 确保不超出屏幕
            Dimension screenSize = Toolkit.getDefaultToolkit().getScreenSize();
            if (x + panelWidth > screenSize.width) {
                x = screenSize.width - panelWidth;
            }
            if (y + panelHeight > screenSize.height) {
                // 如果下方空间不够，显示在光标上方
                y = screenLoc.y + caretRect.y - panelHeight - 5;
            }
            if (y < 0) {
                y = 0;
            }
            
            setSize(panelWidth, panelHeight);
            showAt(x, y);
        } catch (BadLocationException e) {
            // 发生异常时回退到组件下方显示
            showBelow(textArea);
        }
    }
    
    /**
     * 隐藏面板
     */
    public void hidePanel() {
        setVisible(false);
        targetTextArea = null; // 清除引用
    }
    
    /**
     * 选择上一项
     */
    public void selectPrevious() {
        int index = resultList.getSelectedIndex();
        if (index > 0) {
            resultList.setSelectedIndex(index - 1);
            resultList.ensureIndexIsVisible(index - 1);
        }
    }
    
    /**
     * 选择下一项
     */
    public void selectNext() {
        int index = resultList.getSelectedIndex();
        if (index < listModel.size() - 1) {
            resultList.setSelectedIndex(index + 1);
            resultList.ensureIndexIsVisible(index + 1);
        }
    }
    
    /**
     * 确认选择当前项
     */
    public void selectCurrent() {
        VectorSearchResult selected = resultList.getSelectedValue();
        if (selected != null && onSelectCallback != null) {
            hidePanel();
            onSelectCallback.accept(selected);
        }
    }

    /**
     * 右键菜单：在结果列表上直接做块治理，不必先跳进笔记。
     *
     * 命中的是笔记名文档（blockId 为空）时没有可治理的块，菜单项全部置灰。
     */
    private void showGovernanceMenu(MouseEvent e) {
        int index = resultList.locationToIndex(e.getPoint());
        if (index < 0 || index >= listModel.size()) {
            return;
        }
        resultList.setSelectedIndex(index);
        VectorSearchResult result = listModel.get(index);
        boolean hasBlock = result.blockId != null && !result.blockId.isEmpty();

        JPopupMenu menu = new JPopupMenu();
        menu.setBackground(backgroundColor);
        menu.setBorder(BorderFactory.createLineBorder(borderColor));
        menu.add(menuItem("标为已验证", hasBlock, () -> markStatus(result, BlockMeta.STATUS_VERIFIED)));
        menu.add(menuItem("标为已废弃", hasBlock, () -> markStatus(result, BlockMeta.STATUS_DEPRECATED)));
        menu.add(menuItem("标回草稿", hasBlock, () -> markStatus(result, BlockMeta.STATUS_DRAFT)));
        menu.addSeparator();
        menu.add(menuItem("块属性…", hasBlock && governance != null, () -> {
            if (governance != null) {
                hidePanel();
                governance.openProperties(result);
            }
        }));
        menu.show(resultList, e.getX(), e.getY());
    }

    private JMenuItem menuItem(String text, boolean enabled, Runnable action) {
        JMenuItem item = new JMenuItem(text);
        item.setEnabled(enabled);
        item.setFont(item.getFont().deriveFont(12f));
        item.setBackground(backgroundColor);
        item.setForeground(enabled ? foregroundColor : new Color(130, 130, 130));
        item.addActionListener(a -> action.run());
        return item;
    }

    private void markStatus(VectorSearchResult result, String status) {
        if (governance == null) {
            return;
        }
        try {
            String message = governance.markStatus(result, status);
            result.status = status;
            statusLabel.setText(message);
            resultList.repaint();
        } catch (RuntimeException ex) {
            statusLabel.setText("标记失败：" + ex.getMessage());
        }
    }
    
    /**
     * 应用主题
     */
    public void applyTheme(boolean isDark) {
        if (isDark) {
            backgroundColor = new Color(45, 45, 45);
            foregroundColor = new Color(220, 220, 220);
            selectionColor = new Color(70, 130, 180);
            borderColor = new Color(80, 80, 80);
        } else {
            backgroundColor = new Color(255, 255, 255);
            foregroundColor = new Color(50, 50, 50);
            selectionColor = new Color(100, 149, 237);
            borderColor = new Color(200, 200, 200);
        }
        
        // 更新组件颜色
        getContentPane().setBackground(backgroundColor);
        resultList.setBackground(backgroundColor);
        resultList.setForeground(foregroundColor);
        resultList.setSelectionBackground(selectionColor);
        
        repaint();
    }
    
    /** 命中通道标记：精=精确短语，关=BM25 关键词，语=向量语义。按枚举顺序输出，便于对照调参。 */
    private static String channelMarks(VectorSearchResult result) {
        StringBuilder marks = new StringBuilder();
        for (Channel channel : Channel.values()) {
            if (!result.channels.contains(channel)) {
                continue;
            }
            if (marks.length() > 0) {
                marks.append('+');
            }
            marks.append(switch (channel) {
                case EXACT -> "精";
                case BM25 -> "关";
                case VECTOR -> "语";
            });
        }
        return marks.length() == 0 ? "-" : marks.toString();
    }

    /**
     * 结果列表单元格渲染器
     * 格式：描述 | H1标题          [笔记名] | 精+语 0.0312
     * 左侧：描述 | H1标题（已废弃的块标出来）
     * 右侧：[笔记名] | 命中通道 + RRF 融合分
     */
    private class ResultCellRenderer extends DefaultListCellRenderer {
        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, 
                int index, boolean isSelected, boolean cellHasFocus) {
            
            VectorSearchResult result = (VectorSearchResult) value;
            
            // 使用 JPanel + BorderLayout 实现左右布局
            JPanel panel = new JPanel(new BorderLayout());
            panel.setBorder(new EmptyBorder(4, 8, 4, 8));
            
            // 左侧：描述 | H1标题
            StringBuilder leftText = new StringBuilder();
            if (result.noteDesc != null && !result.noteDesc.isEmpty()) {
                leftText.append(result.noteDesc);
            }
            // blockId 为空表示命中的是笔记名文档，不显示块标题
            String displayH1 = result.blockId == null || result.blockId.isEmpty() ? "" : result.h1Title;
            if (displayH1 != null && !displayH1.isEmpty()) {
                if (leftText.length() > 0) leftText.append(" | ");
                leftText.append(displayH1);
                // 超长知识块二次切分后命中的是块内小节，不标出来就看不出具体是哪一段
                if (!result.sectionTitle.isEmpty() && !result.sectionTitle.equals(displayH1)) {
                    leftText.append(" > ").append(result.sectionTitle);
                }
            }
            if (BlockMeta.STATUS_DEPRECATED.equals(result.status)) {
                leftText.append(result.supersededBy == null || result.supersededBy.isEmpty()
                        ? "（已废弃）"
                        : "（已废弃 → " + result.supersededBy + "）");
            }
            
            JLabel leftLabel = new JLabel(leftText.toString());
            leftLabel.setFont(leftLabel.getFont().deriveFont(12f));
            
            // 右侧：[笔记名] | 命中通道 + 融合分
            String rightText = String.format("[%s] | %s %.4f",
                result.noteKey, channelMarks(result), result.score);
            JLabel rightLabel = new JLabel(rightText);
            rightLabel.setFont(rightLabel.getFont().deriveFont(11f));
            
            // 设置颜色
            if (isSelected) {
                panel.setBackground(selectionColor);
                leftLabel.setForeground(Color.WHITE);
                rightLabel.setForeground(new Color(200, 200, 200));
            } else {
                panel.setBackground(backgroundColor);
                leftLabel.setForeground(foregroundColor);
                rightLabel.setForeground(new Color(150, 150, 150));
            }
            
            panel.add(leftLabel, BorderLayout.WEST);
            panel.add(rightLabel, BorderLayout.EAST);
            
            return panel;
        }
    }
}

