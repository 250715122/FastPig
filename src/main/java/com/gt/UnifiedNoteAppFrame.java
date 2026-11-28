package com.gt;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Base64;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import javax.swing.text.Highlighter;
import javax.swing.text.DefaultHighlighter;
import javax.swing.event.UndoableEditEvent;
import javax.swing.event.UndoableEditListener;
import javax.swing.undo.UndoManager;
import java.io.File;
import java.io.Reader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.util.ast.Node;
import com.vladsch.flexmark.util.data.MutableDataSet;
import com.vladsch.flexmark.ext.tables.TablesExtension;
import com.vladsch.flexmark.ext.attributes.AttributesExtension;
import com.vladsch.flexmark.util.misc.Extension;
import java.util.Arrays;
import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Clipboard;
import java.awt.Toolkit;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import org.scilab.forge.jlatexmath.TeXConstants;
import org.scilab.forge.jlatexmath.TeXFormula;
import org.scilab.forge.jlatexmath.TeXIcon;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.gt.config.ConfigKeys;
import com.gt.kb.TaxonomyGuesser;
import com.gt.kb.chunk.ChunkProfile;
import com.gt.kb.chunk.DefaultChunker;
import com.gt.kb.distill.DistillWorkflow;
import com.gt.kb.id.BlockAttributes;
import com.gt.kb.id.BlockIdAssigner;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.id.BlockIdEditorSync;
import com.gt.kb.id.BlockIdGenerator;
import com.gt.kb.id.BlockStatus;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.shard.ShardedNoteStore;
import com.gt.vector.LuceneVectorSearchService.VectorSearchResult;
import com.gt.vector.VectorSearchManager;
import com.gt.vector.NoteH1Parser;

public class UnifiedNoteAppFrame extends JFrame {
    
    private static final Logger logger = LogManager.getLogger(UnifiedNoteAppFrame.class);
    
    // 静态实例引用，供启动进度更新使用
    private static UnifiedNoteAppFrame instance;
    
    /**
     * 行号显示组件
     * 显示在编辑区左侧，不属于编辑内容，复制时不会被复制
     */
    private class LineNumberComponent extends JComponent {
        private static final int PADDING = 8; // 行号与边界的间距
        private int lastLineCount = -1;
        
        public LineNumberComponent() {
            setFont(new Font(Font.MONOSPACED, Font.PLAIN, 14));
            setBackground(UIColors.LINE_NUMBER_BG);
            setForeground(UIColors.LINE_NUMBER_TEXT);
            setOpaque(true);
            
            // 监听文档变化，实时更新行号显示
            bodyArea.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
                public void insertUpdate(javax.swing.event.DocumentEvent e) { onDocumentChanged(); }
                public void removeUpdate(javax.swing.event.DocumentEvent e) { onDocumentChanged(); }
                public void changedUpdate(javax.swing.event.DocumentEvent e) { onDocumentChanged(); }
            });
            
            // 监听光标变化，确保行号区域及时更新
            bodyArea.addCaretListener(e -> repaint());
        }
        
        /**
         * 宽度只取决于总行数，因此只在行数真正变化时才 revalidate，
         * 避免每次按键都触发一次布局。
         */
        private void onDocumentChanged() {
            int lines = bodyArea.getLineCount();
            if (lines != lastLineCount) {
                lastLineCount = lines;
                revalidate();
            }
            repaint();
        }
        
        @Override
        public Dimension getPreferredSize() {
            // 计算行号区域的宽度
            int lines = bodyArea.getLineCount();
            int digits = Math.max(String.valueOf(lines).length(), 3); // 至少3位宽度
            FontMetrics fm = getFontMetrics(getFont());
            int width = fm.stringWidth("0") * digits + PADDING * 2;
            return new Dimension(width, bodyArea.getHeight());
        }
        
        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2d = (Graphics2D) g;
            g2d.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            
            // 绘制背景
            g2d.setColor(getBackground());
            g2d.fillRect(0, 0, getWidth(), getHeight());
            
            // 绘制行号
            g2d.setColor(getForeground());
            g2d.setFont(getFont());
            FontMetrics fm = g2d.getFontMetrics();
            
            try {
                // 获取可见区域的起始和结束行
                Rectangle visibleRect = bodyArea.getVisibleRect();
                int startOffset = bodyArea.viewToModel2D(new Point(0, visibleRect.y));
                int endOffset = bodyArea.viewToModel2D(new Point(0, visibleRect.y + visibleRect.height));
                
                // 用 Element 结构定位（O(log n)），不再拷贝全文逐字符扫描。
                // 行号按逻辑行绘制：自动换行折出的多个视觉行只在起始行显示一次号码。
                int lineCount = bodyArea.getLineCount();
                int startLine = bodyArea.getLineOfOffset(Math.max(0, startOffset));
                int endLine = Math.min(bodyArea.getLineOfOffset(Math.max(0, endOffset)), lineCount - 1);
                
                // 绘制每一行的行号
                for (int line = startLine; line <= endLine; line++) {
                    int offset = bodyArea.getLineStartOffset(line);
                    Rectangle r = bodyArea.modelToView2D(offset).getBounds();
                    String lineNum = String.valueOf(line + 1); // Element 行号 0 基，显示 1 基
                    int x = getWidth() - fm.stringWidth(lineNum) - PADDING;
                    int y = r.y + fm.getAscent();
                    g2d.drawString(lineNum, x, y);
                }
                
            } catch (Exception e) {
                // 如果出现异常，不影响编辑器的正常使用
            }
        }
    }
    
    /**
     * 目录项数据结构
     */
    private static class TocItem {
        String text;        // 标题文本
        int level;          // 标题级别（1-6）
        int lineNumber;     // 在编辑器中的行号
        String anchorId;    // HTML预览中的锚点ID
        
        TocItem(String text, int level, int lineNumber, String anchorId) {
            this.text = text;
            this.level = level;
            this.lineNumber = lineNumber;
            this.anchorId = anchorId;
        }
        
        @Override
        public String toString() {
            return text;
        }
    }

    private final NoteRepository repository;
    private final com.gt.service.NoteService noteService;

    /** 供设置面板等外部组件复用同一个服务实例 */
    public com.gt.service.NoteService getNoteService() {
        return noteService;
    }
    private TrayIcon trayIcon; // 系统托盘图标

    // 首行承载"快捷命令 空格 描述"，不再使用独立的输入框
    private final JPopupMenu suggestPopup = new JPopupMenu();
    private final DefaultListModel<String> suggestModel = new DefaultListModel<>();
    private final JList<String> suggestList = new JList<>(suggestModel);
    private JScrollPane suggestScrollPane; // 补全面板滚动容器
    private int suggestSelectedIndex = -1;
    // 与 suggestModel 同下标：非空表示这一轮联想是「key/前缀」的块候选，回车走跳块而不是开笔记
    private final List<com.gt.kb.model.BlockSummary> suggestBlockHits = new ArrayList<>();
    // 去除左侧结果列表，以输入联想替代

    // 去除标签与独立标题编辑，仅保留正文编辑区
    private final JTextArea bodyArea = new JTextArea(){
        @Override protected void paintComponent(Graphics g){
            super.paintComponent(g);
            try{
                if (getDocument().getLength()==0){
                    drawShortcutGuide(g);
                }
            }catch(Exception ignored){}
            String mode = blockIdMode;
            if (!"off".equals(mode)) {
                BlockIdLinePainter.paint(this, g, "hidden".equals(mode));
            }
        }
    };
    /** 块 ID 注释显示模式：gray=浅灰 / off=普通 / hidden=隐藏；由 editor.blockid.display 控制。 */
    private volatile String blockIdMode = "gray";
    private final Highlighter.HighlightPainter firstLinePainter = new DefaultHighlighter.DefaultHighlightPainter(UIColors.HIGHLIGHT_FIRST_LINE);
    private Object firstLineHighlightTag;

    // 页内搜索组件
    private JPanel searchPanel;
    private JTextField searchField;
    private JLabel searchResultLabel;
    private final Highlighter.HighlightPainter searchHighlightPainter = new DefaultHighlighter.DefaultHighlightPainter(UIColors.HIGHLIGHT_SEARCH);
    private final List<Object> searchHighlightTags = new ArrayList<>();
    private int currentSearchIndex = -1;
    private final List<Integer> searchMatchPositions = new ArrayList<>();

    // 批量替换组件
    private JPanel replacePanel;
    private JTextField replaceFindField;
    private JTextField replaceWithField;
    private JLabel replaceResultLabel;
    private JCheckBox replaceCaseSensitive;
    private JCheckBox replaceUseRegex;
    private final List<Object> replaceHighlightTags = new ArrayList<>();
    private int currentReplaceIndex = -1;
    private final List<Integer> replaceMatchPositions = new ArrayList<>();
    private final List<Integer> replaceMatchLengths = new ArrayList<>();

    // 多光标管理器
    private MultiCursorManager multiCursorManager;

    // 撤销/重做管理器。必须是字段而非局部变量：切换笔记时要 discardAllEdits，
    // 否则 setText 产生的编辑记录会让 Ctrl+Z 回滚到上一篇笔记的内容。
    private final UndoManager undoManager = new UndoManager();

    private NoteDto current;
    
    // 加载笔记时的标志位，防止加载时触发自动保存
    private volatile boolean isLoading = false;

    // 上一次落盘/加载完成时编辑区的原文，用来判断有没有还没保存的字。
    // 不能拿 current.bodyMd 反推：加载会补一个前导换行，保存又会插 ID 行，
    // 规范化之后的结果和编辑区文本并不严格相等，脏检查就会天天误报。
    private String savedEditorText = "";

    // 保存被挡下时把编辑区抄一份到 drafts/，随后的重载就冲不掉用户敲的字
    private com.gt.service.EditorDraftService draftService;

    public UnifiedNoteAppFrame(NoteRepository repository) {
        super("迅猪");
        instance = this; // 设置静态实例引用
        this.repository = repository;
        this.noteService = com.gt.service.NoteService.getInstance(repository);
        this.draftService = new com.gt.service.EditorDraftService(
                noteService.getFileStorage().getNotesDir());
        setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
        setSize(1100, 720);
        setLocationRelativeTo(null);
        
        // 应用当前主题
        ThemeManager themeManager = ThemeManager.getInstance();
        bodyArea.setBackground(themeManager.getColor("editor.background"));
        bodyArea.setForeground(themeManager.getColor("editor.foreground"));
        bodyArea.setCaretColor(themeManager.getColor("editor.caret"));
        bodyArea.setSelectionColor(themeManager.getColor("editor.selection"));
        blockIdMode = configuredBlockIdMode();
        
        // 设置窗口背景色
        getContentPane().setBackground(UIColors.BG_PRIMARY);
        
        // 设置窗口图标
        setWindowIcon();
        
        // 初始化系统托盘
        initSystemTray();
        
        // 添加窗口关闭监听器：点击 X 时最小化到托盘，而不是退出
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                // 隐藏窗口到托盘
                hideToTray();
            }
        });

        // Windows 原生标题栏/边框：深色主题下启用沉浸式深色（非 Swing 客户区，需 DWM 支持）
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowOpened(WindowEvent e) {
                WindowsTitleBarUtil.applyForCurrentTheme(UnifiedNoteAppFrame.this);
            }

            @Override
            public void windowActivated(WindowEvent e) {
                // 从托盘/切换焦点回来时，确保标题栏状态正确
                WindowsTitleBarUtil.applyForCurrentTheme(UnifiedNoteAppFrame.this);
            }
        });

        ThemeManager.getInstance().addThemeChangeListener(newTheme ->
            SwingUtilities.invokeLater(() -> WindowsTitleBarUtil.apply(UnifiedNoteAppFrame.this, newTheme == ThemeManager.Theme.DARK))
        );

        // 顶部按钮已移除（搜索、预览不再显示，预览保留 Alt+P 快捷键）

        // 建议弹层
        suggestScrollPane = new JScrollPane(suggestList);
        suggestScrollPane.setPreferredSize(new Dimension(420, 160));
        suggestPopup.add(suggestScrollPane);
        suggestList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        // 不让弹层或列表抢焦点，方向键由输入框驱动
        suggestList.setFocusable(false);
        suggestScrollPane.setFocusable(false);
        suggestPopup.setFocusable(false);
        // 初始化补全面板主题色
        suggestPopup.setBackground(UIColors.BG_PRIMARY);
        suggestPopup.setBorder(BorderFactory.createLineBorder(UIColors.BORDER_BASE));
        suggestList.setBackground(UIColors.BG_PRIMARY);
        suggestList.setForeground(UIColors.TEXT_PRIMARY);
        suggestList.setSelectionBackground(UIColors.LIST_SELECTION_BG);
        suggestList.setSelectionForeground(UIColors.LIST_SELECTION_FG);
        suggestScrollPane.setBackground(UIColors.BG_PRIMARY);
        suggestScrollPane.getViewport().setBackground(UIColors.BG_PRIMARY);
        applyScrollPaneTheme(suggestScrollPane);
        suggestList.addMouseListener(new java.awt.event.MouseAdapter(){
            public void mouseClicked(java.awt.event.MouseEvent e){
                if (e.getClickCount()==2){
                    applySuggestion();
                }
            }
        });
        // 将方向键与回车交互绑定到正文首行（使用 bodyArea 捕获按键）
        bodyArea.addKeyListener(new java.awt.event.KeyAdapter(){
            @Override public void keyTyped(java.awt.event.KeyEvent e) {
                // 监听 `/` 键，弹出快捷命令菜单
                if (e.getKeyChar() == '/') {
                    int pos = bodyArea.getCaretPosition();
                    String text = bodyArea.getText();
                    // 检查是否在行首或空格后（避免在正常文本中间弹出）
                    if (pos == 0 || (pos > 0 && (text.charAt(pos - 1) == '\n' || text.charAt(pos - 1) == ' '))) {
                        SwingUtilities.invokeLater(() -> showSlashCommandMenu());
                        e.consume(); // 阻止 `/` 输入
                    }
                }
            }
            
            @Override public void keyPressed(java.awt.event.KeyEvent e) {
                // 拦截 Alt + T（不区分左右 Alt）
                if (e.getKeyCode() == java.awt.event.KeyEvent.VK_T && e.isAltDown() && !e.isControlDown() && !e.isShiftDown()) {
                    toggleTocPanel();
                    e.consume(); // 阻止事件继续传播
                }
            }
            
            @Override public void keyReleased(java.awt.event.KeyEvent e){
                int code = e.getKeyCode();
                VectorSearchManager vsm = VectorSearchManager.getInstance();
                
                // 向量检索结果导航
                if (vsm.isResultsVisible()) {
                    if (code == java.awt.event.KeyEvent.VK_DOWN) {
                        vsm.selectNext();
                        return;
                    }
                    if (code == java.awt.event.KeyEvent.VK_UP) {
                        vsm.selectPrevious();
                        return;
                    }
                    if (code == java.awt.event.KeyEvent.VK_ENTER) {
                        vsm.confirmSelection();
                        return;
                    }
                    if (code == java.awt.event.KeyEvent.VK_ESCAPE) {
                        vsm.hideResults();
                        return;
                    }
                }
                
                // 普通建议列表导航
                if (code==java.awt.event.KeyEvent.VK_DOWN){
                    if (suggestModel.size()>0){
                        suggestSelectedIndex = (suggestSelectedIndex + 1 + suggestModel.size()) % suggestModel.size();
                        suggestList.setSelectedIndex(suggestSelectedIndex);
                        suggestList.ensureIndexIsVisible(suggestSelectedIndex);
                    }
                    return;
                }
                if (code==java.awt.event.KeyEvent.VK_UP){
                    if (suggestModel.size()>0){
                        suggestSelectedIndex = (suggestSelectedIndex - 1 + suggestModel.size()) % suggestModel.size();
                        suggestList.setSelectedIndex(suggestSelectedIndex);
                        suggestList.ensureIndexIsVisible(suggestSelectedIndex);
                    }
                    return;
                }
                if (code==java.awt.event.KeyEvent.VK_ENTER){
                    if (suggestPopup.isVisible() && suggestModel.size()>0){
                        applySuggestion();
                        return;
                    }
                }
                if (code==java.awt.event.KeyEvent.VK_ESCAPE){ suggestPopup.setVisible(false); return; }
                updateSuggestions();
            }
        });

        // 左侧：结果列表
        // （已移除结果列表UI）

        // 顶部栏移除

        // 优化编辑器字体：使用等宽字体栈
        Font editorFont = new Font("Consolas", Font.PLAIN, 14);
        // 如果 Consolas 不可用，尝试其他等宽字体
        if (!editorFont.getFamily().equals("Consolas")) {
            editorFont = new Font("Monaco", Font.PLAIN, 14);
        }
        if (!editorFont.getFamily().equals("Monaco")) {
            editorFont = new Font(Font.MONOSPACED, Font.PLAIN, 14);
        }
        bodyArea.setFont(editorFont);

        // 撤销/重做支持（Ctrl+Z / Ctrl+Y）
        bodyArea.getDocument().addUndoableEditListener(new UndoableEditListener() {
            @Override public void undoableEditHappened(UndoableEditEvent e) {
                undoManager.addEdit(e.getEdit());
            }
        });
        // 绑定快捷键
        KeyStroke ksUndo = KeyStroke.getKeyStroke("control Z");
        KeyStroke ksRedo = KeyStroke.getKeyStroke("control Y");
        bodyArea.getInputMap(JComponent.WHEN_FOCUSED).put(ksUndo, "editorUndo");
        bodyArea.getActionMap().put("editorUndo", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){
                try { if (undoManager.canUndo()) undoManager.undo(); } catch (Exception ignored) {}
            }
        });
        bodyArea.getInputMap(JComponent.WHEN_FOCUSED).put(ksRedo, "editorRedo");
        bodyArea.getActionMap().put("editorRedo", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){
                try { if (undoManager.canRedo()) undoManager.redo(); } catch (Exception ignored) {}
            }
        });
        bodyArea.setLineWrap(true);
        // 移除默认内边距，避免顶部/四周出现浅色空隙
        bodyArea.setMargin(new Insets(0, 0, 0, 0));
        
        // 图片粘贴功能已整合到 installPasteHandlers() → doPasteWithChoice() → tryPasteImage()
        // 注释掉此行避免 TransferHandler 冲突导致复制功能失效
        // setupImagePasteHandler();
        
        bodyScrollPane = new JScrollPane(bodyArea);
        
        // 添加行号显示组件到 JScrollPane 的左侧行头
        lineNumberComponent = new LineNumberComponent();
        bodyScrollPane.setRowHeaderView(lineNumberComponent);
        
        // 应用初始主题到滚动面板
        applyScrollPaneTheme(bodyScrollPane);
        
        // 首行高亮：随内容变化动态更新
        bodyArea.getDocument().addDocumentListener(new javax.swing.event.DocumentListener(){
            public void insertUpdate(javax.swing.event.DocumentEvent e){ updateFirstLineHighlight(); }
            public void removeUpdate(javax.swing.event.DocumentEvent e){ updateFirstLineHighlight(); }
            public void changedUpdate(javax.swing.event.DocumentEvent e){ updateFirstLineHighlight(); }
        });

        // 底部状态栏
        statusLeft = new JLabel("就绪");
        statusLeft.setForeground(UIColors.TEXT_PRIMARY);
        statusRight = new JLabel("");
        statusRight.setForeground(UIColors.TEXT_SECONDARY);
        classifyLabel = new JLabel("");
        classifyLabel.setForeground(UIColors.TEXT_SECONDARY);
        classifyLabel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        classifyLabel.setToolTipText("点击修改分类");
        classifyLabel.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) { openClassifyDialog(); }
        });
        blockStatusLabel = new JLabel("");
        blockStatusLabel.setForeground(UIColors.TEXT_SECONDARY);
        blockStatusLabel.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        blockStatusLabel.setToolTipText("块属性（"
                + AppConfig.getInstance().getString(ConfigKeys.KB_BLOCK_PROPS_HOTKEY) + "）");
        blockStatusLabel.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override public void mouseClicked(java.awt.event.MouseEvent e) { openBlockPropertiesAtCaret(); }
        });
        JPanel statusRightBox = new JPanel(new FlowLayout(FlowLayout.RIGHT, 12, 0));
        statusRightBox.setOpaque(false);
        statusRightBox.add(blockStatusLabel);
        statusRightBox.add(statusRight);
        statusRightBox.add(classifyLabel);
        statusBar = new JPanel(new BorderLayout(8, 0));
        statusBar.setBackground(UIColors.BG_PRIMARY);
        statusBar.setBorder(BorderFactory.createEmptyBorder(4,8,4,8));
        statusBar.add(statusLeft, BorderLayout.WEST);
        statusBar.add(statusRightBox, BorderLayout.EAST);

        // 光标进入另一块时刷新状态栏的块状态；块列表按文档内容缓存，不会每次重切
        bodyArea.addCaretListener(e -> scheduleBlockStatusUpdate());

        // 初始化页内搜索面板
        initSearchPanel();

        // 初始化批量替换面板
        initReplacePanel();
        
        // 初始化多光标管理器
        multiCursorManager = new MultiCursorManager(bodyArea);
        multiCursorManager.install();

        editorPanel = new JPanel(new BorderLayout());
        editorPanel.setBackground(UIColors.BG_PRIMARY);
        editorPanel.add(bodyScrollPane, BorderLayout.CENTER);
        editorPanel.add(statusBar, BorderLayout.SOUTH);

        setLayout(new BorderLayout());
        add(editorPanel, BorderLayout.CENTER);
        centerComponent = editorPanel;
        ACTIVE = this;

        // 绑定全局快捷键：Ctrl+S -> 保存
        JRootPane root = getRootPane();
        KeyStroke saveKs = KeyStroke.getKeyStroke("control S");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(saveKs, "saveUnified");
        root.getActionMap().put("saveUnified", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { saveUnified(true); }
        });

        // 程序内快捷键：块属性面板（默认 Ctrl+Alt+V，可在设置里改 kb.block.props.hotkey）
        String propsHotkey = AppConfig.getInstance().getString(ConfigKeys.KB_BLOCK_PROPS_HOTKEY);
        KeyStroke propsKs = null;
        if (propsHotkey != null && !propsHotkey.isBlank()) {
            try {
                propsKs = KeyStroke.getKeyStroke(propsHotkey);
            } catch (IllegalArgumentException ex) {
                logger.warn("[快捷键] kb.block.props.hotkey 写法认不出，已忽略: {}", propsHotkey);
            }
        }
        if (propsKs != null) {
            root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(propsKs, "openBlockProperties");
            root.getActionMap().put("openBlockProperties", new AbstractAction() {
                @Override public void actionPerformed(ActionEvent e) { openBlockPropertiesAtCaret(); }
            });
        }
        // 自动保存：去抖间隔取设置里的「自动保存间隔（秒）」，网页端早就读这个键了
        int autosaveSeconds = AppConfig.getInstance().getInt(ConfigKeys.EDITOR_AUTOSAVE_INTERVAL);
        javax.swing.Timer autosaveTimer = new javax.swing.Timer(autosaveSeconds * 1000, e -> {
            // 首行未形成"key 空格 desc"，不执行自动保存；敲到首行上方的那种能回收，放行
            if (!isFirstLineStructured() && findMisplacedKeyLine(bodyArea.getText()) < 0) {
                return;
            }
            saveUnified(false);
        });
        autosaveTimer.setRepeats(false);
        bodyArea.getDocument().addDocumentListener(new javax.swing.event.DocumentListener(){
            public void insertUpdate(javax.swing.event.DocumentEvent e){ 
                if (!isLoading) autosaveTimer.restart(); // 加载笔记时不触发自动保存
                updateEditorStatus(); 
            }
            public void removeUpdate(javax.swing.event.DocumentEvent e){ 
                if (!isLoading) autosaveTimer.restart(); 
                updateEditorStatus(); 
            }
            public void changedUpdate(javax.swing.event.DocumentEvent e){ 
                if (!isLoading) autosaveTimer.restart(); 
                updateEditorStatus(); 
            }
        });
        
        // 为普通编辑模式的目录更新添加去抖定时器
        javax.swing.Timer tocUpdateTimer = new javax.swing.Timer(300, e -> {
            if (!previewVisible && tocVisibleInEditMode && tocModel != null) {
                updateTocPanel();
            }
        });
        tocUpdateTimer.setRepeats(false);
        bodyArea.getDocument().addDocumentListener(new javax.swing.event.DocumentListener(){
            public void insertUpdate(javax.swing.event.DocumentEvent e){ 
                if (!previewVisible && tocVisibleInEditMode) {
                    tocUpdateTimer.restart();
                }
            }
            public void removeUpdate(javax.swing.event.DocumentEvent e){ 
                if (!previewVisible && tocVisibleInEditMode) {
                    tocUpdateTimer.restart();
                }
            }
            public void changedUpdate(javax.swing.event.DocumentEvent e){ 
                if (!previewVisible && tocVisibleInEditMode) {
                    tocUpdateTimer.restart();
                }
            }
        });
        
        // 程序内快捷键：Alt+P / 右Alt(AltGr)+P / Ctrl+Alt+P -> 预览/收起预览
        KeyStroke ksAltP = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_P, java.awt.event.InputEvent.ALT_DOWN_MASK);
        KeyStroke ksAltGrP = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_P, java.awt.event.InputEvent.ALT_GRAPH_DOWN_MASK);
        KeyStroke ksCtrlAltP = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_P, java.awt.event.InputEvent.ALT_DOWN_MASK | java.awt.event.InputEvent.CTRL_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltP, "togglePreview");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltGrP, "togglePreview");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksCtrlAltP, "togglePreview");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksAltP, "togglePreview");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksAltGrP, "togglePreview");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksCtrlAltP, "togglePreview");
        root.getActionMap().put("togglePreview", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { toggleInAppPreview(); }
        });
        
        // 程序内快捷键：Alt+F / 右Alt(AltGr)+F / Ctrl+Alt+F -> 全屏预览/退出全屏
        KeyStroke ksAltF = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_F, java.awt.event.InputEvent.ALT_DOWN_MASK);
        KeyStroke ksAltGrF = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_F, java.awt.event.InputEvent.ALT_GRAPH_DOWN_MASK);
        KeyStroke ksCtrlAltF = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_F, java.awt.event.InputEvent.ALT_DOWN_MASK | java.awt.event.InputEvent.CTRL_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltF, "toggleFullscreenPreview");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltGrF, "toggleFullscreenPreview");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksCtrlAltF, "toggleFullscreenPreview");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksAltF, "toggleFullscreenPreview");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksAltGrF, "toggleFullscreenPreview");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksCtrlAltF, "toggleFullscreenPreview");
        root.getActionMap().put("toggleFullscreenPreview", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { toggleFullscreenPreview(); }
        });
        
        // 程序内快捷键：Alt+T / 右Alt(AltGr)+T / Ctrl+Alt+T -> 切换目录面板
        KeyStroke ksAltT = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_T, java.awt.event.InputEvent.ALT_DOWN_MASK);
        KeyStroke ksAltGrT = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_T, java.awt.event.InputEvent.ALT_GRAPH_DOWN_MASK);
        KeyStroke ksCtrlAltT = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_T, java.awt.event.InputEvent.ALT_DOWN_MASK | java.awt.event.InputEvent.CTRL_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltT, "toggleToc");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltGrT, "toggleToc");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksCtrlAltT, "toggleToc");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksAltT, "toggleToc");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksAltGrT, "toggleToc");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksCtrlAltT, "toggleToc");
        root.getActionMap().put("toggleToc", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { toggleTocPanel(); }
        });

        // 程序内快捷键：Alt+D / 右Alt(AltGr)+D / Ctrl+Alt+D -> 删除(软)
        KeyStroke ksAltD = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_D, java.awt.event.InputEvent.ALT_DOWN_MASK);
        KeyStroke ksAltGrD = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_D, java.awt.event.InputEvent.ALT_GRAPH_DOWN_MASK);
        KeyStroke ksCtrlAltD = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_D, java.awt.event.InputEvent.ALT_DOWN_MASK | java.awt.event.InputEvent.CTRL_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltD, "softDelete");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltGrD, "softDelete");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksCtrlAltD, "softDelete");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksAltD, "softDelete");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksAltGrD, "softDelete");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksCtrlAltD, "softDelete");
        root.getActionMap().put("softDelete", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { deleteCurrent(); }
        });
        // 撤销删除 Alt+Z（左右 Alt/AltGr/Ctrl+Alt 兜底）
        KeyStroke ksAltZ = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_Z, java.awt.event.InputEvent.ALT_DOWN_MASK);
        KeyStroke ksAltGrZ = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_Z, java.awt.event.InputEvent.ALT_GRAPH_DOWN_MASK);
        KeyStroke ksCtrlAltZ = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_Z, java.awt.event.InputEvent.ALT_DOWN_MASK | java.awt.event.InputEvent.CTRL_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltZ, "undoSoftDelete");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltGrZ, "undoSoftDelete");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksCtrlAltZ, "undoSoftDelete");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksAltZ, "undoSoftDelete");
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksAltGrZ, "undoSoftDelete");
        
        // 页内搜索 Ctrl+F
        KeyStroke ksCtrlF = KeyStroke.getKeyStroke("control F");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksCtrlF, "toggleSearch");
        root.getActionMap().put("toggleSearch", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { toggleSearchPanel(); }
        });
        
        // Alt+K -> 把当前笔记设为私密/取消私密
        KeyStroke ksAltK = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_K, java.awt.event.InputEvent.ALT_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltK, "togglePrivate");
        root.getActionMap().put("togglePrivate", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { togglePrivateNote(); }
        });
        root.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(ksCtrlAltZ, "undoSoftDelete");
        root.getActionMap().put("undoSoftDelete", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { undoSoftDelete(); }
        });
        
        // 程序内快捷键：Alt+C / 右Alt(AltGr)+C / Ctrl+Alt+C -> 将选中文本包裹为代码块
        KeyStroke ksAltC = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_C, java.awt.event.InputEvent.ALT_DOWN_MASK);
        KeyStroke ksAltGrC = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_C, java.awt.event.InputEvent.ALT_GRAPH_DOWN_MASK);
        KeyStroke ksCtrlAltC = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_C, java.awt.event.InputEvent.ALT_DOWN_MASK | java.awt.event.InputEvent.CTRL_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltC, "wrapCodeBlock");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltGrC, "wrapCodeBlock");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksCtrlAltC, "wrapCodeBlock");
        root.getActionMap().put("wrapCodeBlock", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { wrapCodeBlock(); }
        });
        
        // 程序内快捷键：Alt+X / 右Alt(AltGr)+X / Ctrl+Alt+X -> 清空编辑区
        KeyStroke ksAltX = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_X, java.awt.event.InputEvent.ALT_DOWN_MASK);
        KeyStroke ksAltGrX = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_X, java.awt.event.InputEvent.ALT_GRAPH_DOWN_MASK);
        KeyStroke ksCtrlAltX = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_X, java.awt.event.InputEvent.ALT_DOWN_MASK | java.awt.event.InputEvent.CTRL_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltX, "clearEditor");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksAltGrX, "clearEditor");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksCtrlAltX, "clearEditor");
        root.getActionMap().put("clearEditor", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { clearEditor(); }
        });
        
        // Ctrl+` 插入代码块
        KeyStroke ksCtrlBacktick = KeyStroke.getKeyStroke('`', java.awt.event.InputEvent.CTRL_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksCtrlBacktick, "insertCodeBlock");
        root.getActionMap().put("insertCodeBlock", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){
                String tpl = "```\n\n```\n";
                bodyArea.replaceSelection(tpl);
            }
        });
        // Ctrl+Shift+M 插入行内 LaTeX 模板 \(…\)
        KeyStroke ksInlineMath = KeyStroke.getKeyStroke('M', java.awt.event.InputEvent.CTRL_DOWN_MASK | java.awt.event.InputEvent.SHIFT_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksInlineMath, "insertInlineMath");
        root.getActionMap().put("insertInlineMath", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){
                bodyArea.replaceSelection("\\(  \\)");
            }
        });
        // Ctrl+Shift+L 插入块级 LaTeX 模板 $$…$$
        KeyStroke ksBlockMath = KeyStroke.getKeyStroke('L', java.awt.event.InputEvent.CTRL_DOWN_MASK | java.awt.event.InputEvent.SHIFT_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksBlockMath, "insertBlockMath");
        root.getActionMap().put("insertBlockMath", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){
                bodyArea.replaceSelection("$$\n\n$$\n");
            }
        });
        // 列表缩进/反缩进与续项
        KeyStroke ksTab = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_TAB, 0);
        KeyStroke ksShiftTab = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_TAB, java.awt.event.InputEvent.SHIFT_DOWN_MASK);
        KeyStroke ksEnter = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ENTER, 0);
        bodyArea.setFocusTraversalKeysEnabled(false); // 确保 Tab 由编辑器处理，不做焦点跳转
        bodyArea.getInputMap(JComponent.WHEN_FOCUSED).put(ksTab, "listIndent");
        bodyArea.getActionMap().put("listIndent", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){ indentSelection(true); }
        });
        bodyArea.getInputMap(JComponent.WHEN_FOCUSED).put(ksShiftTab, "listOutdent");
        bodyArea.getActionMap().put("listOutdent", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){ indentSelection(false); }
        });
        bodyArea.getInputMap(JComponent.WHEN_FOCUSED).put(ksEnter, "listNewline");
        bodyArea.getActionMap().put("listNewline", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){ continueListWithEnter(); }
        });
        
        // Ctrl+B 加粗
        KeyStroke ksBold = KeyStroke.getKeyStroke('B', java.awt.event.InputEvent.CTRL_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksBold, "boldSelection");
        root.getActionMap().put("boldSelection", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){ wrapSelection("**", "**"); }
        });
        // Ctrl+Shift+R 标红
        KeyStroke ksRed = KeyStroke.getKeyStroke('R', java.awt.event.InputEvent.CTRL_DOWN_MASK | java.awt.event.InputEvent.SHIFT_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksRed, "redSelection");
        root.getActionMap().put("redSelection", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){ wrapSelection("<span style=\"color:#e53935\">", "</span>"); }
        });
        // Ctrl+R 批量替换
        KeyStroke ksReplace = KeyStroke.getKeyStroke('R', java.awt.event.InputEvent.CTRL_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksReplace, "showReplacePanel");
        root.getActionMap().put("showReplacePanel", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){ toggleReplacePanel(); }
        });
        // Ctrl+, 切换设置对话框
        KeyStroke ksSettings = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_COMMA, 
            java.awt.event.InputEvent.CTRL_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksSettings, "toggleSettings");
        root.getActionMap().put("toggleSettings", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){ toggleSettings(); }
        });
        // Alt+Shift+Up/Down 多光标
        KeyStroke ksMultiCursorUp = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_UP, 
            java.awt.event.InputEvent.ALT_DOWN_MASK | java.awt.event.InputEvent.SHIFT_DOWN_MASK);
        KeyStroke ksMultiCursorDown = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_DOWN, 
            java.awt.event.InputEvent.ALT_DOWN_MASK | java.awt.event.InputEvent.SHIFT_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksMultiCursorUp, "addCaretUp");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksMultiCursorDown, "addCaretDown");
        root.getActionMap().put("addCaretUp", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){ 
                if (multiCursorManager != null) multiCursorManager.addCaretUp(); 
            }
        });
        root.getActionMap().put("addCaretDown", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){ 
                if (multiCursorManager != null) multiCursorManager.addCaretDown(); 
            }
        });
        // Ctrl+1..5 标题级别
        KeyStroke ksH1 = KeyStroke.getKeyStroke('1', java.awt.event.InputEvent.CTRL_DOWN_MASK);
        KeyStroke ksH2 = KeyStroke.getKeyStroke('2', java.awt.event.InputEvent.CTRL_DOWN_MASK);
        KeyStroke ksH3 = KeyStroke.getKeyStroke('3', java.awt.event.InputEvent.CTRL_DOWN_MASK);
        KeyStroke ksH4 = KeyStroke.getKeyStroke('4', java.awt.event.InputEvent.CTRL_DOWN_MASK);
        KeyStroke ksH5 = KeyStroke.getKeyStroke('5', java.awt.event.InputEvent.CTRL_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksH1, "h1Selection");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksH2, "h2Selection");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksH3, "h3Selection");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksH4, "h4Selection");
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksH5, "h5Selection");
        root.getActionMap().put("h1Selection", new AbstractAction(){ @Override public void actionPerformed(ActionEvent e){ prefixLineSelection("# "); }});
        root.getActionMap().put("h2Selection", new AbstractAction(){ @Override public void actionPerformed(ActionEvent e){ prefixLineSelection("## "); }});
        root.getActionMap().put("h3Selection", new AbstractAction(){ @Override public void actionPerformed(ActionEvent e){ prefixLineSelection("### "); }});
        root.getActionMap().put("h4Selection", new AbstractAction(){ @Override public void actionPerformed(ActionEvent e){ prefixLineSelection("#### "); }});
        root.getActionMap().put("h5Selection", new AbstractAction(){ @Override public void actionPerformed(ActionEvent e){ prefixLineSelection("##### "); }});
        // Alt+S 同步数据库到云端已改为全局热键，在 HotKeyManager 中处理
        // Esc 关闭补全
        KeyStroke ksEsc = KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksEsc, "hideSuggest");
        root.getActionMap().put("hideSuggest", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){ suggestPopup.setVisible(false); }
        });

        // 添加 KeyEventDispatcher 作为兜底方案，捕获所有 Alt+P 组合
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(new KeyEventDispatcher() {
            @Override
            public boolean dispatchKeyEvent(java.awt.event.KeyEvent e) {
                // 只处理当前窗口的按键事件
                if (!SwingUtilities.isDescendingFrom(e.getComponent(), UnifiedNoteAppFrame.this)) {
                    return false;
                }
                
                // 检查是否为 Alt+P 组合（按键按下事件）
                if (e.getID() == java.awt.event.KeyEvent.KEY_PRESSED && 
                    e.getKeyCode() == java.awt.event.KeyEvent.VK_P &&
                    (e.isAltDown() || e.isAltGraphDown())) {
                    
                    logger.debug("KeyEventDispatcher 捕获到 Alt+P，触发预览切换");
                    SwingUtilities.invokeLater(() -> toggleInAppPreview());
                    return true; // 消费此事件
                }
                // 检查是否为 Alt+F 组合（全屏预览）
                if (e.getID() == java.awt.event.KeyEvent.KEY_PRESSED && 
                    e.getKeyCode() == java.awt.event.KeyEvent.VK_F &&
                    (e.isAltDown() || e.isAltGraphDown())) {
                    
                    logger.debug("KeyEventDispatcher 捕获到 Alt+F，触发全屏预览切换");
                    SwingUtilities.invokeLater(() -> toggleFullscreenPreview());
                    return true; // 消费此事件
                }
                // 检查是否为 Alt+D 组合（按键按下事件）
                if (e.getID() == java.awt.event.KeyEvent.KEY_PRESSED &&
                    e.getKeyCode() == java.awt.event.KeyEvent.VK_D &&
                    (e.isAltDown() || e.isAltGraphDown())) {
                    logger.debug("KeyEventDispatcher 捕获到 Alt+D，触发删除(软)");
                    SwingUtilities.invokeLater(() -> deleteCurrent());
                    return true;
                }
                // Alt+Z 撤销删除
                if (e.getID() == java.awt.event.KeyEvent.KEY_PRESSED &&
                    e.getKeyCode() == java.awt.event.KeyEvent.VK_Z &&
                    (e.isAltDown() || e.isAltGraphDown())) {
                    logger.debug("KeyEventDispatcher 捕获到 Alt+Z，撤销删除");
                    SwingUtilities.invokeLater(() -> undoSoftDelete());
                    return true;
                }
                return false;
            }
        });
        // 选区悬浮工具条（Ctrl+E 手动触发；有选区时自动出现）
        initSelectionToolbar();
        // 安装粘贴处理：Ctrl+V 弹窗选择，Ctrl+Shift+V 纯文本
        installPasteHandlers(root);
        bodyArea.addCaretListener(e -> {
            if (!selectionToolbarInitialized) return;
            if (bodyArea.getSelectionStart() != bodyArea.getSelectionEnd()) {
                showSelectionToolbarAtSelection();
            } else {
                if (selectionToolbar != null) selectionToolbar.setVisible(false);
            }
        });
        KeyStroke ksToggleSel = KeyStroke.getKeyStroke('E', java.awt.event.InputEvent.CTRL_DOWN_MASK);
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(ksToggleSel, "toggleSelectionToolbar");
        root.getActionMap().put("toggleSelectionToolbar", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){ toggleSelectionToolbar(); }
        });
        
        // 初始化向量检索服务
        initVectorSearch();
    }
    
    /**
     * 初始化向量检索服务
     */
    private void initVectorSearch() {
        // 在后台线程初始化，避免阻塞 UI
        new Thread(() -> {
            try {
                VectorSearchManager vsm = VectorSearchManager.getInstance();
                vsm.setBlockRepository(noteService.blockRepository());
                vsm.initialize(UnifiedNoteAppFrame.this);
                
                // 设置选择回调：有块 ID 时精确跳到块，否则退回按 H1 定位
                vsm.setOnSelectCallback(result -> {
                    SwingUtilities.invokeLater(() -> {
                        if (result.blockId != null && !result.blockId.isEmpty()) {
                            openNoteAndJumpToBlock(result.noteKey, result.blockId, result.startLine);
                        } else {
                            openNoteAndJumpToH1(result.noteKey, result.h1Title);
                        }
                    });
                });

                // 结果列表右键：直接标状态 / 打开块属性面板
                vsm.setGovernanceHandler(new VectorSearchPanel.GovernanceHandler() {
                    @Override
                    public String markStatus(VectorSearchResult result, String status) {
                        return markBlockStatusFromSearch(result, status);
                    }

                    @Override
                    public void openProperties(VectorSearchResult result) {
                        openBlockPropertiesFromSearch(result);
                    }
                });
                
                // 应用主题
                vsm.applyTheme(ThemeManager.getInstance().getCurrentTheme() == ThemeManager.Theme.DARK);
                
                logger.info("向量检索服务初始化完成");
            } catch (Exception e) {
                logger.error("向量检索服务初始化失败: {}", e.getMessage(), e);
            }
        }, "VectorSearch-Init").start();
    }
    
    /**
     * 打开笔记并跳转到指定 H1 标题位置
     */
    private void openNoteAndJumpToH1(String noteKey, String h1Title) {
        if (com.gt.kb.KbDirectory.AGGREGATE_KEY.equals(noteKey)) {
            openKbTreeForAggregate();
            return;
        }
        // 清空首行输入
        clearFirstLine();
        
        // 加载笔记
        NoteDto note = repository.findByKey(noteKey);
        if (note == null) {
            ToastNotification.showError(this, "未找到笔记: " + noteKey);
            return;
        }
        
        loadNote(note);
        
        // 如果有 H1 标题，定位到该位置
        if (h1Title != null && !h1Title.isEmpty()) {
            String content = bodyArea.getText();
            int pos = NoteH1Parser.findH1Position(content, h1Title);
            
            if (pos >= 0) {
                // 设置光标位置
                bodyArea.setCaretPosition(pos);
                
                // 将目标行滚动到视窗中间
                try {
                    Rectangle viewRect = bodyArea.modelToView(pos);
                    if (viewRect != null && bodyScrollPane != null) {
                        JViewport viewport = bodyScrollPane.getViewport();
                        int viewHeight = viewport.getHeight();
                        int targetY = viewRect.y - viewHeight / 2;
                        if (targetY < 0) targetY = 0;
                        viewport.setViewPosition(new Point(0, targetY));
                    }
                } catch (Exception e) {
                    // 滚动失败时至少确保可见
                    bodyArea.requestFocusInWindow();
                }
            }
        }
        
        bodyArea.requestFocusInWindow();
    }
    
    /**
     * 清空首行（向量检索选择后）
     */
    private void clearFirstLine() {
        String text = bodyArea.getText();
        int nl = text.indexOf('\n');
        if (nl >= 0) {
            bodyArea.setText(text.substring(nl + 1));
        } else {
            bodyArea.setText("");
        }
    }

    private boolean previewVisible = false;
    private boolean previewFullscreen = false; // 预览是否全屏显示
    private JSplitPane previewSplit;
    private JEditorPane htmlPane;
    private JScrollPane htmlScrollPane; // 右侧预览区的滚动面板，用于滚动同步
    private javax.swing.Timer previewTimer;
    private JScrollPane bodyScrollPane;
    private LineNumberComponent lineNumberComponent; // 行号组件

    // Mermaid 异步渲染：kroki.io 请求超时各 15 秒，绝不能放在 EDT 上执行
    private static final String KROKI_MERMAID_URL = "https://kroki.io/mermaid/png";
    private final java.util.Set<String> mermaidPending = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Set<String> mermaidFailed = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ExecutorService mermaidExecutor =
        java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "mermaid-render");
            t.setDaemon(true);
            return t;
        });
    private javax.swing.Timer mermaidRefreshTimer; // 合并多张图先后到达引起的重复刷新

    // 预览自适应渲染：超过阈值只渲染光标所在章节。
    // 大文档预览的开销大头是 JEditorPane 解析 HTML，必须限制送进去的内容量。
    // 阈值见 preview.section.on.kb / preview.section.off.kb，两者构成滞回区间。
    private boolean previewSectionMode = false;
    private int previewSectionStart = 0;
    private int previewSectionEnd = Integer.MAX_VALUE;
    private int lastRenderedSectionStart = -1;
    private javax.swing.event.DocumentListener previewDocListener; // 复用，避免每次开预览都新增一个
    private javax.swing.event.CaretListener previewCaretListener;
    /** 分片笔记的预览分段：优先整片渲染（≤ kb.shard.max.kb），对不上或非分片时回退 H1 分节。 */
    private List<String> previewShardTexts;
    private String previewShardTextsFor;
    
    // 目录面板相关
    private boolean tocVisible = false; // 预览模式下目录面板默认隐藏
    private boolean tocVisibleInEditMode = false; // 普通编辑模式下目录面板默认隐藏
    private JSplitPane previewWithTocSplit; // 预览区与目录的分割面板
    private JSplitPane editWithTocSplit; // 编辑模式下编辑区与目录的分割面板
    private JPanel tocPanel; // 目录面板容器
    private JList<TocItem> tocList; // 目录列表组件
    private DefaultListModel<TocItem> tocModel; // 目录数据模型
    private JScrollPane tocScrollPane; // 本文目录的滚动容器，主题切换时要单独刷
    private JTabbedPane sidebarTabs; // 侧栏分页：本文目录 | 知识库树
    private KbTreePanel kbTreePanel;
    /** 侧栏宽度。原先各处硬编码 200，树形目录要显示「分类/主题/笔记/块」四级，200 太窄。 */
    private static final int SIDEBAR_WIDTH = 260;
    private JPanel statusBar;
    private JLabel statusLeft;
    private JLabel statusRight;
    private JLabel classifyLabel;
    private JLabel blockStatusLabel;
    /** 状态栏块状态用的缓存：文档内容没变就不重切，光标移动是高频事件。 */
    private String blockCacheSource;
    private List<KnowledgeBlock> blockCache = List.of();
    /** 块状态栏刷新去抖：每敲一个字都重切全文太贵，停手 200ms 再算一次。 */
    private javax.swing.Timer blockStatusTimer;
    private long lastSavedAt = 0L;
    private boolean darkTheme = false;
    private Component centerComponent;
    private JPanel editorPanel; // 持有编辑器的面板，用于动态添加搜索栏
    // 预览按钮已移除，保留占位避免大范围改动
    // private JButton previewBtnRef;
    // 保持最近激活实例，便于全局热键调用
    private static volatile UnifiedNoteAppFrame ACTIVE;
    private SettingsDialog settingsDialog; // 设置对话框实例，支持 toggle
    public static UnifiedNoteAppFrame getActiveInstance() { return ACTIVE; }
    // 选区悬浮工具条
    private JPopupMenu selectionToolbar;
    private boolean selectionToolbarInitialized = false;
    // 记住文本组件原始的 TransferHandler，用于保持复制/剪切等行为
    private TransferHandler originalTransferHandler;
    
    /**
     * 让主编辑区获得焦点
     */
    public void focusEditor() {
        try {
            SwingUtilities.invokeLater(() -> bodyArea.requestFocusInWindow());
        } catch (Exception ignored) {}
    }

    /**
     * 切换全屏预览模式
     * 如果预览未启动，先启动预览然后切换到全屏
     * 如果已是分屏预览，切换到全屏
     * 如果已是全屏，切换回分屏
     */
    private void toggleFullscreenPreview() {
        // 如果预览还未启动，先启动预览
        if (!previewVisible) {
            toggleInAppPreview();
        }
        
        // 切换全屏/分屏模式
        if (previewFullscreen) {
            // 从全屏切换回分屏
            exitFullscreenPreview();
        } else {
            // 从分屏切换到全屏
            enterFullscreenPreview();
        }
    }
    
    /**
     * 进入全屏预览模式
     */
    private void enterFullscreenPreview() {
        if (!previewVisible) return;
        
        try {
            // 移除当前的分屏布局
            getContentPane().remove(centerComponent);
            
            // 全屏显示：目录区 | 预览区（如果目录可见）
            if (tocVisible && tocPanel != null) {
                // 重新创建目录和预览的分割面板
                previewWithTocSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                        tocPanel, htmlScrollPane);
                previewWithTocSplit.setResizeWeight(0);
                centerComponent = previewWithTocSplit;
                SwingUtilities.invokeLater(() -> previewWithTocSplit.setDividerLocation(SIDEBAR_WIDTH));
            } else {
                // 只显示预览面板（全屏）
                centerComponent = htmlScrollPane;
            }
            
            getContentPane().add(centerComponent, BorderLayout.CENTER);
            
            previewFullscreen = true;
            revalidate();
            repaint();
            
            // 显示提示浮标
            showPreviewBadge("全屏预览（Alt+F退出，Alt+T切换目录）");
            
            logger.debug("[预览] 已进入全屏预览模式");
        } catch (Exception e) {
            logger.error("[预览] 进入全屏预览失败: {}", e.getMessage(), e);
        }
    }
    
    /**
     * 退出全屏预览，返回分屏模式
     */
    private void exitFullscreenPreview() {
        if (!previewVisible || !previewFullscreen) return;
        
        try {
            // 移除全屏预览
            getContentPane().remove(centerComponent);
            
            // 恢复三栏分屏布局：编辑区 | 目录区 | 预览区
            JScrollPane leftScrollPane = new JScrollPane(bodyArea);
            // 复用同一个行号实例：每 new 一个都会给 Document 和 bodyArea 各挂一个
            // 永不移除的监听器，反复切换预览会线性累积重绘开销
            leftScrollPane.setRowHeaderView(lineNumberComponent);
            applyScrollPaneTheme(leftScrollPane);
            bodyScrollPane = leftScrollPane;
            
            // 重新创建目录和预览的分割面板（内层）
            previewWithTocSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                    tocVisible ? tocPanel : null, htmlScrollPane);
            previewWithTocSplit.setResizeWeight(0);
            if (!tocVisible) {
                previewWithTocSplit.setLeftComponent(null);
            }
            
            // 创建编辑区和(目录+预览)的分割面板（外层）
            previewSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                    leftScrollPane, previewWithTocSplit);
            previewSplit.setResizeWeight(0.5);
            
            centerComponent = previewSplit;
            getContentPane().add(centerComponent, BorderLayout.CENTER);
            
            previewFullscreen = false;
            revalidate();
            repaint();
            SwingUtilities.invokeLater(() -> {
                previewSplit.setDividerLocation(0.5);
                if (tocVisible) {
                    previewWithTocSplit.setDividerLocation(SIDEBAR_WIDTH);
                }
            });
            
            // 重新添加滚动同步
            addScrollSync(leftScrollPane);
            
            // 显示提示浮标
            showPreviewBadge("分屏预览（Alt+P退出，Alt+T切换目录）");
            
            logger.debug("[预览] 已退出全屏预览模式");
        } catch (Exception e) {
            logger.error("[预览] 退出全屏预览失败: {}", e.getMessage(), e);
        }
    }
    
    /**
     * 切换目录面板显示/隐藏
     * 支持预览模式和普通编辑模式
     */
    private void toggleTocPanel() {
        if (previewVisible) {
            // 预览模式下切换目录
            tocVisible = !tocVisible;
            
            try {
                if (previewFullscreen) {
                    // 全屏模式下切换目录
                    getContentPane().remove(centerComponent);
                    
                    if (tocVisible && tocPanel != null) {
                        // 显示目录：目录区 | 预览区
                        previewWithTocSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                                tocPanel, htmlScrollPane);
                        previewWithTocSplit.setResizeWeight(0);
                        centerComponent = previewWithTocSplit;
                        SwingUtilities.invokeLater(() -> previewWithTocSplit.setDividerLocation(SIDEBAR_WIDTH));
                    } else {
                        // 隐藏目录：只显示预览区
                        centerComponent = htmlScrollPane;
                    }
                    
                    getContentPane().add(centerComponent, BorderLayout.CENTER);
                } else {
                    // 分屏模式下切换目录
                    if (tocVisible && tocPanel != null) {
                        // 显示目录
                        previewWithTocSplit.setLeftComponent(tocPanel);
                        SwingUtilities.invokeLater(() -> previewWithTocSplit.setDividerLocation(SIDEBAR_WIDTH));
                    } else {
                        // 隐藏目录
                        previewWithTocSplit.setLeftComponent(null);
                    }
                }
                
                revalidate();
                repaint();
                
                String msg = tocVisible ? "目录已显示" : "目录已隐藏";
                showPreviewBadge(msg);
                logger.debug("[TOC] {}", msg);
                
                // 焦点返回到编辑区
                SwingUtilities.invokeLater(() -> bodyArea.requestFocusInWindow());
            } catch (Exception e) {
                logger.error("[TOC] 切换目录失败: {}", e.getMessage(), e);
            }
        } else {
            // 普通编辑模式下切换目录
            tocVisibleInEditMode = !tocVisibleInEditMode;
            
            try {
                getContentPane().remove(centerComponent);
                
                if (tocVisibleInEditMode) {
                    // 显示目录：编辑区 | 目录区
                    // 创建或更新目录面板
                    if (tocPanel == null) {
                        tocPanel = createTocPanel();
                    }
                    updateTocPanel();
                    
                    // 创建编辑区和目录区的分割面板
                    editWithTocSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                            bodyScrollPane, tocPanel);
                    editWithTocSplit.setResizeWeight(1.0); // 编辑区占据大部分空间
                    
                    // 创建包含分割面板和状态栏的面板
                    JPanel containerPanel = new JPanel(new BorderLayout());
                    containerPanel.setBackground(UIColors.BG_PRIMARY);
                    containerPanel.add(editWithTocSplit, BorderLayout.CENTER);
                    containerPanel.add(statusBar, BorderLayout.SOUTH);
                    
                    centerComponent = containerPanel;
                    getContentPane().add(centerComponent, BorderLayout.CENTER);
                    
                    SwingUtilities.invokeLater(() -> {
                        int width = getWidth();
                        editWithTocSplit.setDividerLocation(width - SIDEBAR_WIDTH - 10);
                    });
                } else {
                    // 隐藏目录：只显示编辑区
                    JPanel editorOnlyPanel = new JPanel(new BorderLayout());
                    editorOnlyPanel.setBackground(UIColors.BG_PRIMARY);
                    editorOnlyPanel.add(bodyScrollPane, BorderLayout.CENTER);
                    editorOnlyPanel.add(statusBar, BorderLayout.SOUTH);
                    
                    centerComponent = editorOnlyPanel;
                    getContentPane().add(centerComponent, BorderLayout.CENTER);
                }
                
                revalidate();
                repaint();
                
                String msg = tocVisibleInEditMode ? "目录已显示" : "目录已隐藏";
                showPreviewBadge(msg);
                logger.debug("[TOC] 编辑模式 - {}", msg);
                
                // 焦点返回到编辑区
                SwingUtilities.invokeLater(() -> bodyArea.requestFocusInWindow());
            } catch (Exception e) {
                logger.error("[TOC] 编辑模式切换目录失败: {}", e.getMessage(), e);
            }
        }
    }
    
    /**
     * 添加滚动同步监听器
     */
    private void addScrollSync(JScrollPane leftScrollPane) {
        leftScrollPane.getVerticalScrollBar().addAdjustmentListener(e -> {
            if (!e.getValueIsAdjusting()) {
                try {
                    JScrollBar leftBar = leftScrollPane.getVerticalScrollBar();
                    JScrollBar rightBar = htmlScrollPane.getVerticalScrollBar();

                    int rightMax = rightBar.getMaximum() - rightBar.getVisibleAmount();
                    if (rightMax <= 0) return;

                    double scrollPercent;
                    if (previewSectionMode) {
                        // 编辑区滚动条覆盖全文，预览只有当前章节，直接按整条比例映射会乱跳。
                        // 改为把视口顶部换算成文档偏移，再取它在本章节内的相对位置。
                        Rectangle visible = bodyArea.getVisibleRect();
                        int topOffset = bodyArea.viewToModel2D(new Point(0, visible.y));
                        int span = previewSectionEnd - previewSectionStart;
                        if (span <= 0) return;
                        scrollPercent = (double) (topOffset - previewSectionStart) / span;
                        scrollPercent = Math.max(0.0, Math.min(1.0, scrollPercent));
                    } else {
                        int leftMax = leftBar.getMaximum() - leftBar.getVisibleAmount();
                        if (leftMax <= 0) return;
                        scrollPercent = (double) leftBar.getValue() / leftMax;
                    }
                    rightBar.setValue((int) (scrollPercent * rightMax));
                } catch (Exception ignored) {
                }
            }
        });
    }
    
    /**
     * 显示预览提示浮标
     */
    private void showPreviewBadge(String text) {
        try {
            JLayeredPane layered = getLayeredPane();
            JLabel badge = new JLabel(text);
            badge.setOpaque(true);
            badge.setBackground(new Color(0,0,0,150));
            badge.setForeground(Color.WHITE);
            badge.setBorder(BorderFactory.createEmptyBorder(4,8,4,8));
            Dimension sz = badge.getPreferredSize();
            int x = getWidth() - sz.width - 24;
            int y = 12;
            badge.setBounds(x, y, sz.width, sz.height);
            layered.add(badge, JLayeredPane.POPUP_LAYER);
            javax.swing.Timer t = new javax.swing.Timer(1500, e -> {
                layered.remove(badge);
                layered.revalidate();
                layered.repaint();
            });
            t.setRepeats(false);
            t.start();
        } catch (Exception ignored) {}
    }
    
    /**
     * 创建目录面板UI
     */
    private JPanel createTocPanel() {
        tocModel = new DefaultListModel<>();
        tocList = new JList<>(tocModel);
        tocList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        tocList.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        tocList.setBackground(UIColors.BG_PRIMARY);
        tocList.setForeground(UIColors.TEXT_PRIMARY);
        
        // 自定义渲染器实现标题层级缩进
        tocList.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, 
                    int index, boolean isSelected, boolean cellHasFocus) {
                JLabel label = (JLabel) super.getListCellRendererComponent(
                        list, value, index, isSelected, cellHasFocus);
                
                if (value instanceof TocItem) {
                    TocItem item = (TocItem) value;
                    // 根据层级缩进：每级缩进 15 像素
                    int indent = (item.level - 1) * 15;
                    label.setBorder(BorderFactory.createEmptyBorder(3, indent + 5, 3, 5));
                    
                    // 根据层级设置不同的字体大小
                    int fontSize = 12;
                    if (item.level == 1) fontSize = 14;
                    else if (item.level == 2) fontSize = 13;
                    label.setFont(new Font(Font.SANS_SERIF, 
                            item.level <= 2 ? Font.BOLD : Font.PLAIN, fontSize));
                    
                    // 应用主题色
                    if (!isSelected) {
                        label.setBackground(UIColors.BG_PRIMARY);
                        label.setForeground(UIColors.TEXT_PRIMARY);
                    }
                }
                
                return label;
            }
        });
        
        // 添加点击监听器
        tocList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                TocItem selected = tocList.getSelectedValue();
                if (selected != null) {
                    jumpToHeading(selected);
                }
            }
        });
        
        JScrollPane scrollPane = new JScrollPane(tocList);
        // 使用自定义边框而不是 TitledBorder，避免白色边框
        scrollPane.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 0, 1, UIColors.BORDER_BASE),
            BorderFactory.createEmptyBorder(5, 5, 5, 5)
        ));
        applyScrollPaneTheme(scrollPane);
        tocScrollPane = scrollPane;

        kbTreePanel = new KbTreePanel(new KbTreeHost());

        // 分页取代原来的「目录」标题标签：本文目录与知识库目录共用一个侧栏
        sidebarTabs = new JTabbedPane(JTabbedPane.TOP, JTabbedPane.SCROLL_TAB_LAYOUT);
        sidebarTabs.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 12));
        sidebarTabs.setBackground(UIColors.BG_SECONDARY);
        sidebarTabs.setForeground(UIColors.TEXT_PRIMARY);
        sidebarTabs.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, UIColors.BORDER_BASE));
        sidebarTabs.addTab("本文", scrollPane);
        sidebarTabs.addTab("知识库", kbTreePanel);
        sidebarTabs.addChangeListener(e -> {
            if (sidebarTabs.getSelectedComponent() == kbTreePanel) {
                kbTreePanel.ensureBuilt();
            }
        });

        JPanel panel = new JPanel(new BorderLayout());
        panel.setBackground(UIColors.BG_PRIMARY);
        panel.add(sidebarTabs, BorderLayout.CENTER);
        panel.setPreferredSize(new Dimension(SIDEBAR_WIDTH, 0));
        panel.setMinimumSize(new Dimension(SIDEBAR_WIDTH, 0));

        return panel;
    }

    /** 树形目录的数据与导航都走宿主，本类只负责把仓库和编辑器接上去。 */
    private final class KbTreeHost implements KbTreePanel.Host {
        @Override
        public List<NoteDto> noteMetadata() {
            return repository.findAllMetadata();
        }

        @Override
        public com.gt.kb.Taxonomy taxonomy() {
            return com.gt.kb.Taxonomy.loadReadOnly(noteService.getFileStorage().getNotesDir());
        }

        @Override
        public java.util.Map<String, Integer> blockCounts() {
            return noteService.blockRepository().blockCounts();
        }

        @Override
        public List<com.gt.kb.model.BlockSummary> blockSummaries(String noteKey) {
            return noteService.blockRepository().listBlockSummaries(noteKey);
        }

        @Override
        public void openNote(String noteKey) {
            openNoteAndJumpToH1(noteKey, null);
        }

        @Override
        public void openBlock(String noteKey, String blockId, int startLine) {
            openNoteAndJumpToBlock(noteKey, blockId, startLine);
        }

        @Override
        public void openHealthReport() {
            openKbHealthReport();
        }
    }

    /** 保存/删除/恢复后让树自更新；侧栏没打开过时是空操作。 */
    private void refreshKbTree() {
        if (kbTreePanel != null) {
            kbTreePanel.scheduleRefresh();
        }
    }

    /**
     * 「all」命令的落点：聚合笔记已退役为派生视图（{@link com.gt.kb.KbDirectory}），
     * 不再打开那篇真笔记，改开知识库目录。
     *
     * 首行可能刚被用户敲成 all，先还原成当前笔记自己的「key desc」，
     * 否则下一次保存会把正文挂到保留键 all 上。
     */
    private void openKbTreeForAggregate() {
        if (current != null) {
            String first = (current.key == null ? "" : current.key)
                    + (current.desc != null && !current.desc.isEmpty() ? " " + current.desc : "");
            String text = bodyArea.getText();
            int nl = text.indexOf('\n');
            if (!(nl < 0 ? text : text.substring(0, nl)).equals(first)) {
                bodyArea.setText(nl < 0 ? first : first + text.substring(nl));
                updateFirstLineHighlight();
            }
        }
        if (sidebarTabs != null && kbTreePanel != null) {
            sidebarTabs.setSelectedComponent(kbTreePanel);
            kbTreePanel.ensureBuilt();
        }
        statusLeft.setText("all 聚合已退役，已打开知识库目录");
    }
    
    /**
     * 更新目录列表
     */
    private void updateTocPanel() {
        if (tocModel == null) return;
        updateTocPanel(extractTocFromMarkdown(bodyArea.getText()));
    }

    /** 目录始终基于全文，即使预览只渲染当前章节，也保持全篇导航能力 */
    private void updateTocPanel(List<TocItem> toc) {
        if (tocModel == null) return;

        tocModel.clear();
        for (TocItem item : toc) {
            tocModel.addElement(item);
        }
    }
    
    /**
     * 跳转到指定标题
     * 同时滚动编辑区和预览区到对应位置
     */
    private void jumpToHeading(TocItem item) {
        if (item == null) return;

        try {
            scrollEditorToLine(item.lineNumber);

            // 跳转预览区：使用锚点ID
            if (htmlPane != null && item.anchorId != null && !item.anchorId.isEmpty()) {
                SwingUtilities.invokeLater(() -> {
                    htmlPane.scrollToReference(item.anchorId);
                });
            }
        } catch (Exception e) {
            logger.error("[TOC] 跳转失败: {}", e.getMessage(), e);
        }
    }

    /**
     * 把编辑区第 lineNumber 行（1 起，逻辑行）滚动到视口中央并置光标。
     *
     * 编辑区开了自动换行，getLineStartOffset 数的是显示行，与目录/块目录的逻辑行号对不上，
     * 所以这里按换行符累加偏移。
     */
    private void scrollEditorToLine(int lineNumber) {
        String[] lines = bodyArea.getText().split("\n", -1);
        if (lineNumber <= 0 || lineNumber > lines.length) {
            return;
        }
        int offset = 0;
        for (int i = 0; i < lineNumber - 1; i++) {
            offset += lines[i].length() + 1; // +1 for newline
        }
        bodyArea.setCaretPosition(offset);
        bodyArea.requestFocusInWindow();
        try {
            Rectangle rect = bodyArea.modelToView(offset);
            if (rect != null) {
                Rectangle visibleRect = bodyArea.getVisibleRect();
                rect.y = Math.max(0, rect.y - visibleRect.height / 2);
                bodyArea.scrollRectToVisible(rect);
            }
        } catch (Exception e) {
            // 忽略滚动错误
        }
    }

    /**
     * 打开笔记并跳到指定知识块（任务 1.8 精确跳转）。
     *
     * startLine 是块目录里相对正文的行号，而编辑区首行是 key/desc 命令行，故 +1。
     * 索引子块（{@code ku_xxx#pN}）的行号只能由调用方给出；传 ≤0 时回落到父块定位。
     */
    private void openNoteAndJumpToBlock(String noteKey, String blockId, int startLine) {
        openNoteAndJumpToH1(noteKey, null);
        int line = startLine;
        if (line <= 0 && blockId != null && !blockId.isEmpty()) {
            line = noteService.blockRepository().locate(blockId)
                    .map(com.gt.kb.repo.BlockLocation::startLine).orElse(0);
        }
        if (line > 0) {
            scrollEditorToLine(line + 1);
        }
    }

    // ==================== 块治理面板 ====================

    /**
     * 编辑区当前文本切出的知识块。
     *
     * 按文本缓存：光标每移动一次都要问「光标在哪个块」，整篇重切太贵；
     * 缓存键就是全文，保存回填块 ID 后文本变了会自然重切。
     */
    private List<KnowledgeBlock> editorBlocks() {
        if (current == null) {
            return List.of();
        }
        String text = bodyArea.getText();
        // 切块受笔记类型/层影响，缓存键要把它们带上：改分类但不改正文时也要重切
        String cacheKey = current.key + '\u0000' + current.noteType + '\u0000' + current.layer + '\u0000' + text;
        if (cacheKey.equals(blockCacheSource)) {
            return blockCache;
        }
        int nl = text.indexOf('\n');
        String body = nl < 0 ? "" : text.substring(nl + 1);
        try {
            blockCache = new DefaultChunker().chunk(current.key, current.desc, body,
                    ChunkProfile.forNote(current.noteType, current.layer));
        } catch (RuntimeException e) {
            logger.warn("[块属性] 切块失败，状态栏暂不显示块状态: {}", e.getMessage());
            blockCache = List.of();
        }
        blockCacheSource = cacheKey;
        return blockCache;
    }

    /** 光标所在的知识块：嵌套时取包含该行的最小一块；光标在首行时返回 null。 */
    private KnowledgeBlock currentBlockAtCaret() {
        if (current == null) {
            return null;
        }
        String text = bodyArea.getText();
        int firstNl = text.indexOf('\n');
        if (firstNl < 0 || bodyArea.getCaretPosition() <= firstNl) {
            return null;
        }
        int lineIndex;
        try {
            lineIndex = bodyArea.getLineOfOffset(bodyArea.getCaretPosition());
        } catch (Exception e) {
            return null;
        }
        // chunk 的行号是 1 基正文行；编辑区第 1 行是 key desc，故光标所在正文行号 = lineIndex
        KnowledgeBlock best = null;
        for (KnowledgeBlock b : editorBlocks()) {
            if (lineIndex < b.startLine() || lineIndex > b.endLine()) {
                continue;
            }
            if (best == null || (b.endLine() - b.startLine()) < (best.endLine() - best.startLine())) {
                best = b;
            }
        }
        return best;
    }

    /** 去抖刷新块状态栏：连续打字时只算最后一次，停手 200ms 后再切块。 */
    private void scheduleBlockStatusUpdate() {
        if (blockStatusLabel == null) {
            return;
        }
        if (blockStatusTimer == null) {
            blockStatusTimer = new javax.swing.Timer(200, e -> updateBlockStatusLabel());
            blockStatusTimer.setRepeats(false);
        }
        blockStatusTimer.restart();
    }

    /** 状态栏里显示光标所在块的 ID 与状态；没有块或块还没编号时留空。 */
    private void updateBlockStatusLabel() {
        if (blockStatusLabel == null) {
            return;
        }
        KnowledgeBlock block = currentBlockAtCaret();
        if (block == null || !BlockIdCodec.isValidId(block.id())) {
            blockStatusLabel.setText("");
            return;
        }
        String status = BlockStatus.statusOf(bodyArea.getText(), block.id());
        blockStatusLabel.setText("块 " + block.id() + " · " + BlockPropertiesDialog.statusLabel(status));
        blockStatusLabel.setForeground(switch (status) {
            case com.gt.kb.model.BlockMeta.STATUS_VERIFIED -> new Color(52, 140, 90);
            case com.gt.kb.model.BlockMeta.STATUS_DEPRECATED,
                 com.gt.kb.model.BlockMeta.STATUS_ARCHIVED -> new Color(184, 112, 42);
            default -> UIColors.TEXT_SECONDARY;
        });
    }

    /** 快捷键/状态栏入口：改光标所在块的属性。块还没有 ID 时先保存一次，让保存路径补号。 */
    private void openBlockPropertiesAtCaret() {
        if (current == null) {
            JOptionPane.showMessageDialog(this, "请先打开一篇笔记", "提示", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (current.encrypted) {
            JOptionPane.showMessageDialog(this, "私密笔记的正文只以密文落盘，改不了块属性",
                    "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        KnowledgeBlock block = currentBlockAtCaret();
        if (block == null) {
            JOptionPane.showMessageDialog(this, "光标不在一段知识块里：把光标放到正文某个标题段落内再试",
                    "提示", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        if (!BlockIdCodec.isValidId(block.id())) {
            if (!saveUnified(true)) {
                return;
            }
            block = currentBlockAtCaret();
        }
        if (block == null || !BlockIdCodec.isValidId(block.id())) {
            JOptionPane.showMessageDialog(this, "这一块保存后仍没有块 ID，暂时不能写属性",
                    "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        openBlockProperties(block);
    }

    private void openBlockProperties(KnowledgeBlock block) {
        BlockPropertiesDialog.Patch patch = BlockPropertiesDialog.prompt(this, block, noteService,
                historyId -> rollbackBlockFromDialog(block, historyId));
        if (patch != null) {
            applyBlockPatch(block, patch);
        }
        updateBlockStatusLabel();
    }

    /** 属性改动写回编辑区并走正常保存：未保存的正文、版本号与历史档都按同一条路径处理。 */
    private void applyBlockPatch(KnowledgeBlock block, BlockPropertiesDialog.Patch patch) {
        String text = bodyArea.getText();
        String next = BlockAttributes.apply(text, block.id(),
                patch.type(), patch.scope(), patch.supersededBy(), patch.sources());
        next = BlockStatus.apply(next, block.id(), patch.status());
        if (next.equals(text)) {
            statusLeft.setText("块属性没有变化");
            return;
        }
        int caret = bodyArea.getCaretPosition();
        bodyArea.setText(next);
        try {
            bodyArea.setCaretPosition(Math.min(caret, bodyArea.getDocument().getLength()));
        } catch (RuntimeException ignored) {
        }
        if (saveUnified(true)) {
            ToastNotification.showSuccess(this, "已保存块属性: " + block.id());
        }
    }

    /** 历史回滚：动真实正文前先把未保存的改动落盘，失败就取消，避免回滚把它们冲掉。 */
    private String rollbackBlockFromDialog(KnowledgeBlock block, long historyId) {
        if (current == null) {
            throw new IllegalStateException("还没有打开笔记");
        }
        if (isEditorDirty()) {
            int choice = JOptionPane.showConfirmDialog(this,
                    "编辑区还有未保存的内容。回滚会用历史正文覆盖这篇笔记，先把这些改动保存下来？\n"
                            + "选「否」将取消回滚。",
                    "有未保存的内容", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (choice != JOptionPane.YES_OPTION) {
                throw new IllegalStateException("已取消：编辑区还有未保存的内容");
            }
            if (!saveUnified(true) || isEditorDirty()) {
                throw new IllegalStateException("当前内容没有保存成功，已取消回滚");
            }
        }
        com.gt.service.NoteService.RollbackOutcome outcome = noteService.rollbackBlock(block.id(), historyId);
        if (!outcome.changed()) {
            return "历史正文与当前内容一致，没有改动";
        }
        NoteDto reloaded = noteService.load(current.id);
        if (reloaded != null) {
            loadNote(reloaded);
            KnowledgeBlock after = null;
            for (KnowledgeBlock b : editorBlocks()) {
                if (b.id().equals(block.id())) {
                    after = b;
                    break;
                }
            }
            if (after != null) {
                scrollEditorToLine(after.startLine() + 1);
            }
        }
        return "已把 " + block.id() + " 恢复为历史正文（" + outcome.noteKey()
                + " v" + outcome.version() + "）";
    }

    /** 检索结果右键：改块状态。当前打开的笔记走编辑区保存，其它笔记直接走服务端保存。 */
    private String markBlockStatusFromSearch(VectorSearchResult result, String status) {
        String blockId = BlockIdCodec.normalizeRef(result.blockId);
        if (!BlockIdCodec.isValidId(blockId)) {
            throw new IllegalStateException("这条搜索结果没有块 ID，无法标记");
        }
        String label = BlockPropertiesDialog.statusLabel(status);
        String title = result.h1Title == null || result.h1Title.isEmpty() ? blockId : result.h1Title;
        if (current != null && current.key.equals(result.noteKey)) {
            if (current.encrypted) {
                throw new IllegalStateException("私密笔记改不了块状态");
            }
            String text = bodyArea.getText();
            String next = BlockStatus.apply(text, blockId, status);
            if (next.equals(text)) {
                return "「" + title + "」已经是" + label;
            }
            int caret = bodyArea.getCaretPosition();
            bodyArea.setText(next);
            try {
                bodyArea.setCaretPosition(Math.min(caret, bodyArea.getDocument().getLength()));
            } catch (RuntimeException ignored) {
            }
            if (!saveUnified(true)) {
                throw new IllegalStateException("改块状态没有保存成功");
            }
            return "已把「" + title + "」标为" + label;
        }
        noteService.updateBlockStatus(blockId, status);
        return "已把「" + title + "」标为" + label;
    }

    /** 检索结果右键「块属性」：先把目标笔记和块位置打开，再弹面板。 */
    private void openBlockPropertiesFromSearch(VectorSearchResult result) {
        String blockId = BlockIdCodec.normalizeRef(result.blockId);
        if (!BlockIdCodec.isValidId(blockId)) {
            return;
        }
        if (current == null || !current.key.equals(result.noteKey)) {
            openNoteAndJumpToBlock(result.noteKey, blockId, result.startLine);
        }
        if (current == null || !current.key.equals(result.noteKey)) {
            return;
        }
        KnowledgeBlock block = null;
        for (KnowledgeBlock b : editorBlocks()) {
            if (b.id().equals(blockId)) {
                block = b;
                break;
            }
        }
        if (block == null) {
            ToastNotification.showWarning(this,
                    "编辑区里找不到块 " + blockId + "（可能刚改过标题或尚未同步），请把光标放到该块后按属性快捷键");
            return;
        }
        openBlockProperties(block);
    }
    
    /**
     * 打开知识库体检。生成要读索引向量并两两比对，交给对话框的后台线程，窗口先出来。
     *
     * 报告与网页端共用同一份生成器：块目录 + 索引里已存的向量 + 点选日志，不重新 embedding，
     * 也不改任何 note.md。落盘位置是 notes/_kb/health/，不参与云同步。
     */
    private void openKbHealthReport() {
        KbHealthDialog.open(this, () -> {
            long now = System.currentTimeMillis();
            int days = AppConfig.getInstance().getInt(ConfigKeys.KB_HEALTH_POPULAR_DAYS);
            java.util.Map<String, Integer> picks;
            try (com.gt.kb.repo.SearchLog log = new com.gt.kb.repo.SearchLog(
                    java.nio.file.Paths.get(System.getProperty("user.dir"), "searchlog.db").toString())) {
                picks = log.pickCountsSince(now - days * 86_400_000L);
            }
            return com.gt.kb.govern.KbHealthReport.generate(
                    noteService.getFileStorage().getNotesDir(),
                    repository.findAllMetadata(),
                    noteService.blockRepository().allCatalogRows(),
                    VectorSearchManager.getInstance().allVectors(),
                    picks, now);
        }, this::openNoteAndJumpToBlock);
    }

    private void toggleInAppPreview() {
        if (!previewVisible) {
            // 创建右侧 HTML 预览（离线，无JS），公式以内联图片呈现
            htmlPane = new JEditorPane();
            htmlPane.setEditable(false);
            htmlPane.setContentType("text/html;charset=UTF-8");
            htmlPane.setBackground(UIColors.BG_PRIMARY);

            // 为预览模式创建带行号的 JScrollPane
            JScrollPane leftScrollPane = new JScrollPane(bodyArea);
            leftScrollPane.setRowHeaderView(lineNumberComponent);
            applyScrollPaneTheme(leftScrollPane);
            // 让 bodyScrollPane 始终指向当前真正承载 bodyArea 的容器，
            // 否则 openNoteAndJumpToH1 会对着已脱离视图树的旧容器做滚动定位
            bodyScrollPane = leftScrollPane;
            
            // 创建右侧预览区的滚动面板
            htmlScrollPane = new JScrollPane(htmlPane);
            applyScrollPaneTheme(htmlScrollPane);
            
            // 创建目录面板（编辑模式下可能已建过，复用以免多出一套树和刷新定时器）
            if (tocPanel == null) {
                tocPanel = createTocPanel();
            }
            
            // 创建目录区和预览区的分割面板（内层）
            // 布局：目录区 | 预览区
            previewWithTocSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                    tocVisible ? tocPanel : null, htmlScrollPane);
            previewWithTocSplit.setResizeWeight(0);
            if (!tocVisible) {
                previewWithTocSplit.setLeftComponent(null);
            }
            
            // 创建编辑区和(目录+预览)的分割面板（外层）
            // 布局：编辑区 | (目录区 + 预览区)
            previewSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT,
                    leftScrollPane, previewWithTocSplit);
            previewSplit.setResizeWeight(0.5);
            
            getContentPane().remove(centerComponent);
            centerComponent = previewSplit;
            getContentPane().add(centerComponent, BorderLayout.CENTER);
            revalidate();
            repaint();
            SwingUtilities.invokeLater(() -> {
                previewSplit.setDividerLocation(0.5);
                if (tocVisible) {
                    previewWithTocSplit.setDividerLocation(SIDEBAR_WIDTH);
                }
            });
            
            // 添加滚动同步
            addScrollSync(leftScrollPane);

            previewVisible = true;
            previewFullscreen = false; // 初始为分屏模式
            lastRenderedSectionStart = -1;
            refreshInAppPreview();
            // 安装实时预览（去抖200ms）
            if (previewTimer == null) {
                previewTimer = new javax.swing.Timer(200, e -> refreshInAppPreview());
                previewTimer.setRepeats(false);
            }
            // 监听器只创建一次并在关闭预览时移除，否则每按一次 Alt+P 就多累积一个
            if (previewDocListener == null) {
                previewDocListener = new javax.swing.event.DocumentListener() {
                    public void insertUpdate(javax.swing.event.DocumentEvent e) { previewTimer.restart(); }
                    public void removeUpdate(javax.swing.event.DocumentEvent e) { previewTimer.restart(); }
                    public void changedUpdate(javax.swing.event.DocumentEvent e) { previewTimer.restart(); }
                };
            }
            bodyArea.getDocument().addDocumentListener(previewDocListener);

            // 分节模式下预览跟随光标：只有当光标离开当前章节范围才重渲染。
            // 这里刻意只比较已缓存的边界，保持 O(1)，不能在每次光标移动时重新扫描全文。
            if (previewCaretListener == null) {
                previewCaretListener = e -> {
                    if (!previewVisible || !previewSectionMode) return;
                    int dot = e.getDot();
                    if (dot < previewSectionStart || dot >= previewSectionEnd) {
                        previewTimer.restart();
                    }
                };
            }
            bodyArea.addCaretListener(previewCaretListener);

            showPreviewBadge("分屏预览（Alt+P退出，Alt+T切换目录）");
            
            // 焦点返回到编辑区
            SwingUtilities.invokeLater(() -> bodyArea.requestFocusInWindow());
        } else {
            // 关闭预览，恢复原布局
            if (previewTimer != null) previewTimer.stop();
            if (previewDocListener != null) bodyArea.getDocument().removeDocumentListener(previewDocListener);
            if (previewCaretListener != null) bodyArea.removeCaretListener(previewCaretListener);
            getContentPane().remove(centerComponent);
            bodyScrollPane = new JScrollPane(bodyArea);
            
            // 添加行号显示组件（恢复普通模式时也需要行号）
            bodyScrollPane.setRowHeaderView(lineNumberComponent);
            
            JPanel editor2 = new JPanel(new BorderLayout());
            editor2.setBackground(UIColors.BG_PRIMARY);
            editor2.add(bodyScrollPane, BorderLayout.CENTER);
            editor2.add(statusBar, BorderLayout.SOUTH);
            centerComponent = editor2;
            getContentPane().add(centerComponent, BorderLayout.CENTER);
            revalidate();
            repaint();
            previewVisible = false;
            previewFullscreen = false; // 重置全屏状态
            tocVisible = false; // 重置目录可见状态为默认值（隐藏）
            
            // 焦点返回到编辑区
            SwingUtilities.invokeLater(() -> bodyArea.requestFocusInWindow());
        }
    }

    /** 阈值配置单位是 KB，换算成与正文长度可比的字符数。 */
    private static int previewSectionThreshold(ConfigKeys key) {
        return AppConfig.getInstance().getInt(key) * 1024;
    }

    /**
     * 预览按分片边界分段：当前笔记是 v2 分片且编辑区正文与磁盘分片逐字一致时，
     * 返回覆盖光标那一片的字符区间；否则返回 null 由 H1 分节接手。
     */
    private int[] shardPreviewRange(String fullMd) {
        if (current == null || current.folderPath == null || current.folderPath.isEmpty()) {
            return null;
        }
        String sig = current.key + "#" + current.version + "#" + current.folderPath;
        if (!sig.equals(previewShardTextsFor)) {
            previewShardTextsFor = sig;
            previewShardTexts = null;
            try {
                Path folder = Paths.get(current.folderPath);
                if (Files.isDirectory(folder) && ShardedNoteStore.isSharded(folder)) {
                    previewShardTexts = new ShardedNoteStore(folder.getParent()).shardTexts(folder);
                }
            } catch (Exception e) {
                logger.debug("读取分片预览边界失败: {} - {}", current.folderPath, e.getMessage());
            }
        }
        if (previewShardTexts == null || previewShardTexts.size() < 2) {
            return null;
        }
        return ShardedNoteStore.previewRange(fullMd, bodyArea.getCaretPosition(), previewShardTexts);
    }

    private void refreshInAppPreview() {
        if (htmlPane == null) return;
        String fullMd = bodyArea.getText();
        if (fullMd == null) fullMd = "";

        // 滞回切换渲染模式，避免正文在阈值上下横跳时预览来回切。
        // 回落阈值必须严格小于进入阈值，否则配错会让模式每帧翻转。
        int sectionOn = previewSectionThreshold(ConfigKeys.PREVIEW_SECTION_ON_KB);
        int sectionOff = Math.min(previewSectionThreshold(ConfigKeys.PREVIEW_SECTION_OFF_KB), sectionOn - 1);
        if (!previewSectionMode && fullMd.length() > sectionOn) {
            previewSectionMode = true;
        } else if (previewSectionMode && fullMd.length() < sectionOff) {
            previewSectionMode = false;
        }

        String md;
        if (previewSectionMode) {
            // 分片边界优先：一片就是一个渲染单位；编辑区与磁盘对不上（编辑中）再按 H1 分节
            int[] range = shardPreviewRange(fullMd);
            if (range == null) {
                range = NoteH1Parser.findSectionRange(fullMd, bodyArea.getCaretPosition());
            }
            previewSectionStart = range[0];
            previewSectionEnd = range[1];
            md = fullMd.substring(range[0], range[1]);
        } else {
            previewSectionStart = 0;
            previewSectionEnd = Integer.MAX_VALUE;
            md = fullMd;
        }

        // 同一章节内的刷新（例如打字）保持滚动位置，切换章节才回到顶部
        boolean sameSection = (previewSectionStart == lastRenderedSectionStart);
        int prevScroll = (sameSection && htmlScrollPane != null)
                ? htmlScrollPane.getVerticalScrollBar().getValue() : 0;
        lastRenderedSectionStart = previewSectionStart;

        // 分节后单次渲染量已经很小，去抖统一回到 200ms（原先提到 600ms 后从不回落）
        if (previewTimer != null) {
            int delay = (!previewSectionMode && fullMd.length() > sectionOn) ? 600 : 200;
            if (previewTimer.getDelay() != delay) previewTimer.setDelay(delay);
        }

        // 预处理：为 Markdown 表格自动补充必要的空行，避免被当作普通段落渲染
        md = normalizeMarkdownTables(md);
        // 将所有 LaTeX 片段替换为内联图片占位
        String mdWithImgs = replaceAllLatexWithImages(md);
        // 将所有 Mermaid 代码块替换为图片
        mdWithImgs = replaceAllMermaidWithImages(mdWithImgs);
        // 规范化将标题后的 (#id) 转为 {#id}
        String normalized = normalizeHeadingAnchors(mdWithImgs);
        
        // 目录基于全文提取，同时用它为锚点计数预置种子：
        // 分节渲染只看得到局部内容，没有种子的话同名标题的序号会与目录对不上
        List<TocItem> toc = extractTocFromMarkdown(fullMd);
        java.util.Map<String, Integer> anchorSeed = new java.util.HashMap<>();
        if (previewSectionMode) {
            int sectionStartLine = NoteH1Parser.getLineNumber(fullMd, previewSectionStart);
            for (TocItem it : toc) {
                if (it.lineNumber >= sectionStartLine) break;
                nextHeadingAnchor(it.text, anchorSeed);
            }
        }
        // 为没有锚点ID的标题自动添加锚点
        String withAnchors = addHeadingAnchors(normalized, anchorSeed);
        String html = renderMarkdown(withAnchors);
        
        // 将相对图片路径转换为绝对路径（用于预览本地图片）
        html = convertImagePathsToAbsolute(html);
        
        try {
            String snippet = mdWithImgs.length() > 200 ? mdWithImgs.substring(0, 200) + "..." : mdWithImgs;
            logger.debug("[预览] Markdown 片段: {}", snippet);
            logger.debug("[预览] 是否包含<table>: {}", (html.contains("<table") ? "是" : "否"));
        } catch (Exception ignore) {}
        
        // 构建完整的 HTML（使用动态主题样式）
        String fullHtml = "<html><head><meta charset='utf-8'><style>" +
                         getPreviewHtmlStyle() +
                         "</style></head><body>" + html + "</body></html>";
        htmlPane.setText(fullHtml);
        htmlPane.setCaretPosition(0);
        if (prevScroll > 0 && htmlScrollPane != null) {
            final int restore = prevScroll;
            SwingUtilities.invokeLater(() -> htmlScrollPane.getVerticalScrollBar().setValue(restore));
        }
        
        // 更新目录面板（复用上面已按全文提取的结果）
        updateTocPanel(toc);
    }
    
    /**
     * 根据当前主题生成预览区的 HTML CSS 样式
     * @return CSS 样式字符串
     */
    private String getPreviewHtmlStyle() {
        String bgPrimary = colorToHex(UIColors.BG_PRIMARY);
        String textPrimary = colorToHex(UIColors.TEXT_PRIMARY);
        String bgSecondary = colorToHex(UIColors.BG_SECONDARY);
        String bgHover = colorToHex(UIColors.BG_HOVER);
        String bgPanel = colorToHex(UIColors.BG_PANEL);
        String borderBase = colorToHex(UIColors.BORDER_BASE);
        String textSecondary = colorToHex(UIColors.TEXT_SECONDARY);
        
        return "body { font-family: 'Segoe UI', sans-serif; line-height: 1.6; padding: 10px; " +
               "background-color: " + bgPrimary + "; color: " + textPrimary + "; }" +
               "p { white-space: pre-wrap; }" +
               "pre { background-color: " + bgSecondary + "; padding: 10px; border-radius: 5px; overflow-x: auto; white-space: pre-wrap; }" +
               "code { background-color: " + bgHover + "; padding: 2px 4px; border-radius: 3px; }" +
               "img { max-width: 100%; height: auto; display: block; margin: 10px auto; }" +
               "table { border-collapse: collapse; width: 100%; margin: 10px 0; white-space: normal; }" +
               "th, td { border: 1px solid " + borderBase + "; padding: 8px 12px; text-align: left; color: " + textPrimary + "; }" +
               "th { background-color: " + bgSecondary + "; font-weight: bold; }" +
               "tr:nth-child(even) { background-color: " + bgPanel + "; }" +
               "a { color: #409eff; }" +
               "blockquote { border-left: 4px solid " + borderBase + "; margin: 10px 0; padding-left: 15px; color: " + textSecondary + "; }" +
               "h1, h2, h3, h4, h5, h6 { color: " + textPrimary + "; margin-top: 20px; margin-bottom: 10px; }";
    }
    
    /**
     * 将 Color 对象转换为 CSS hex 格式
     * @param color 颜色对象
     * @return CSS hex 格式字符串 (如 #ffffff)
     */
    private String colorToHex(Color color) {
        return String.format("#%02x%02x%02x", color.getRed(), color.getGreen(), color.getBlue());
    }
    
    /**
     * 将所有 Mermaid 代码块替换为图片
     */
    private String replaceAllMermaidWithImages(String text) {
        if (text == null) return "";
        
        // 匹配 ```mermaid ... ``` 代码块（更宽松的匹配）
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(
            "```mermaid\\s*([\\s\\S]*?)```",
            java.util.regex.Pattern.MULTILINE
        );
        
        StringBuffer result = new StringBuffer();
        java.util.regex.Matcher matcher = pattern.matcher(text);
        
        while (matcher.find()) {
            String mermaidCode = matcher.group(1).trim();
            String imageTag = convertMermaidToImageTag(mermaidCode);
            matcher.appendReplacement(result, java.util.regex.Matcher.quoteReplacement(imageTag));
        }
        matcher.appendTail(result);
        
        return result.toString();
    }
    
    /**
     * 清理 Mermaid 代码中的特殊字符和格式问题
     */
    private String cleanMermaidCode(String mermaidCode) {
        if (mermaidCode == null || mermaidCode.isEmpty()) return mermaidCode;
        
        String cleaned = mermaidCode;
        
        // 1. 移除零宽字符（常见的不可见字符）
        cleaned = cleaned.replaceAll("[\u200B\u200C\u200D\uFEFF]", "");
        
        // 2. 移除每行开头和结尾的竖线（当它们不是合法的 Mermaid 语法时）
        // 检测模式：行首的 | + 非空格内容，或内容 + 行尾的 |
        cleaned = cleaned.replaceAll("(?m)^\\s*\\|([^|])", "$1");  // 行首的单个 |
        cleaned = cleaned.replaceAll("(?m)([^|])\\|\\s*$", "$1");  // 行尾的单个 |
        
        // 3. 规范化行尾空白
        cleaned = cleaned.replaceAll("(?m)[ \\t]+$", "");
        
        // 4. 移除多余的空行（保留最多一个空行）
        cleaned = cleaned.replaceAll("\\n{3,}", "\n\n");
        
        return cleaned.trim();
    }
    
    /**
     * 预处理 Mermaid 代码以提高兼容性
     */
    private String preprocessMermaidCode(String mermaidCode) {
        String processed = mermaidCode;
        
        // 1. 将 flowchart 转换为 graph（兼容旧版本 Mermaid，作为兜底）
        processed = processed.replaceAll("(?m)^\\s*flowchart\\s+", "graph ");
        
        // 2. 移除 Font Awesome 图标前缀（如果 Kroki 不支持）
        // fa:fa-xxx 保留后面的文本
        processed = processed.replaceAll("fa:fa-\\w+\\s+", "");
        
        return processed;
    }
    
    /**
     * 将 Mermaid 代码转换为图片标签
     * 使用 kroki.io 备用API（POST 方式，支持更多 Mermaid 特性），下载图片到本地后使用 file:// 协议加载
     */
    private String convertMermaidToImageTag(String mermaidCode) {
        try {
            String processedCode = preprocessMermaidCode(cleanMermaidCode(mermaidCode));
            File cached = mermaidCacheFile(processedCode);

            // 命中缓存：直接出图，不发起任何网络请求。这也是异步刷新能够收敛的依据。
            if (cached.exists() && cached.length() > 0) {
                return "\n<img src='" + cached.toURI().toString() + "' alt='Mermaid Diagram'"
                     + " style='max-width:100%; display:block; margin:10px auto;'/>\n";
            }

            if (mermaidFailed.contains(cached.getName())) {
                return "\n<div style='color:orange; border:1px solid orange; padding:10px; margin:10px;'>" +
                       "⚠️ Mermaid 图表加载失败，请检查网络连接</div>\n";
            }

            scheduleMermaidRender(processedCode, cached);
            return "\n<div style='color:gray; border:1px dashed gray; padding:10px; margin:10px;'>" +
                   "⏳ Mermaid 图表渲染中…</div>\n";

        } catch (Exception e) {
            logger.error("[Mermaid] 转换失败: {}", e.getMessage(), e);
            return "\n<div style='color:red; border:1px solid red; padding:10px; margin:10px;'>" +
                   "❌ Mermaid 图表转换失败<br/>" +
                   "错误: " + e.getMessage() + "</div>\n";
        }
    }

    /**
     * Mermaid 图片的缓存文件位置。以处理后代码的哈希命名，供渲染前查表与下载后落盘共用。
     */
    private File mermaidCacheFile(String processedCode) {
        File tempDir = new File(System.getProperty("java.io.tmpdir"), "fastpig_mermaid");
        if (!tempDir.exists()) {
            tempDir.mkdirs();
        }
        return new File(tempDir, Integer.toHexString(processedCode.hashCode()) + ".png");
    }

    /**
     * 在后台线程渲染 Mermaid 图，完成后合并刷新预览。
     * 同一张图并发只会有一个任务；失败的图记入 mermaidFailed 不再重试，
     * 因此由刷新触发的渲染不会再触发新的刷新，循环可收敛。
     */
    private void scheduleMermaidRender(String processedCode, File target) {
        final String key = target.getName();
        if (!mermaidPending.add(key)) return; // 已有任务在跑

        mermaidExecutor.submit(() -> {
            File result = null;
            try {
                result = downloadMermaidImagePost(KROKI_MERMAID_URL, processedCode);
            } catch (Exception e) {
                logger.error("[Mermaid] 后台渲染失败: {}", e.getMessage(), e);
            } finally {
                mermaidPending.remove(key);
            }
            if (result == null || !result.exists() || result.length() == 0) {
                mermaidFailed.add(key);
            }
            SwingUtilities.invokeLater(this::scheduleMermaidPreviewRefresh);
        });
    }

    /**
     * 图片就绪后刷新预览。用 300ms 去抖合并多张图先后到达的情况，
     * 且不复用 previewTimer，避免干扰用户输入的去抖节奏。
     */
    private void scheduleMermaidPreviewRefresh() {
        if (!previewVisible) return;
        if (mermaidRefreshTimer == null) {
            mermaidRefreshTimer = new javax.swing.Timer(300, e -> {
                if (previewVisible) refreshInAppPreview();
            });
            mermaidRefreshTimer.setRepeats(false);
        }
        mermaidRefreshTimer.restart();
    }
    
    /**
     * 下载 Mermaid 图片到本地临时目录（使用 POST 方式）
     * @param apiUrl Kroki API 的端点 URL
     * @param mermaidCode 原始 Mermaid 代码
     * @return 本地图片文件，如果下载失败返回 null
     */
    private File downloadMermaidImagePost(String apiUrl, String mermaidCode) {
        try {
            File localFile = mermaidCacheFile(mermaidCode);
            
            // 如果文件已存在，直接返回（缓存）
            if (localFile.exists() && localFile.length() > 0) {
                logger.debug("[Mermaid] 使用缓存图片: {}", localFile.getName());
                return localFile;
            }
            
            // 使用 POST 请求下载图片
            logger.debug("[Mermaid] 正在通过 POST 请求下载图片...");
            java.net.URL url = new java.net.URL(apiUrl);
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("Content-Type", "text/plain; charset=UTF-8");
            
            // 发送 Mermaid 代码
            java.io.OutputStream os = conn.getOutputStream();
            os.write(mermaidCode.getBytes("UTF-8"));
            os.flush();
            os.close();
            
            int responseCode = conn.getResponseCode();
            logger.debug("[Mermaid] HTTP 响应码: {}", responseCode);
            
            if (responseCode == 200) {
                // 先写入临时文件再原子改名：渲染线程与 EDT 的刷新是并发的，
                // 若直接写目标文件，刷新可能读到只下了一半的图片并当作缓存命中
                File partFile = new File(localFile.getAbsolutePath() + ".part");
                try (java.io.InputStream in = conn.getInputStream();
                     java.io.FileOutputStream out = new java.io.FileOutputStream(partFile)) {
                    byte[] buffer = new byte[8192];
                    int bytesRead;
                    while ((bytesRead = in.read(buffer)) != -1) {
                        out.write(buffer, 0, bytesRead);
                    }
                }
                java.nio.file.Files.move(partFile.toPath(), localFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                
                logger.debug("[Mermaid] 图片下载成功: {} 字节", localFile.length());
                return localFile;
            } else {
                // 读取错误信息
                java.io.InputStream errorStream = conn.getErrorStream();
                if (errorStream != null) {
                    java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(errorStream, "UTF-8"));
                    StringBuilder errorMsg = new StringBuilder();
                    String line;
                    while ((line = reader.readLine()) != null) {
                        errorMsg.append(line).append("\n");
                    }
                    reader.close();
                    logger.error("[Mermaid] 服务器错误信息: {}", errorMsg.toString());
                }
                logger.error("[Mermaid] HTTP 错误: {}", responseCode);
                return null;
            }
            
        } catch (Exception e) {
            logger.error("[Mermaid] 下载失败: {}", e.getMessage(), e);
            return null;
        }
    }

    private String renderMarkdown(String md) {
        MutableDataSet opts = new MutableDataSet();
        // 关键：将软换行渲染为 <br/>，避免 JEditorPane 折叠换行
        opts.set(HtmlRenderer.SOFT_BREAK, "<br/>");
        // 启用表格与属性扩展（属性用于 {#id} 锚点）
        opts.set(Parser.EXTENSIONS, Arrays.asList(TablesExtension.create(), AttributesExtension.create()));
        Parser parser = Parser.builder(opts).build();
        HtmlRenderer renderer = HtmlRenderer.builder(opts).build();
        Node doc = parser.parse(md == null ? "" : md);
        return renderer.render(doc);
    }
    
    /**
     * 从 Markdown 文本中提取目录结构
     */
    private List<TocItem> extractTocFromMarkdown(String md) {
        List<TocItem> toc = new ArrayList<>();
        if (md == null || md.isEmpty()) return toc;
        
        String[] lines = md.split("\n", -1);
        java.util.regex.Pattern headingPattern = java.util.regex.Pattern.compile("^(#{1,6})\\s+(.+?)(?:\\s*\\{#([A-Za-z0-9_-]+)\\})?\\s*$");
        java.util.regex.Pattern codeBlockPattern = java.util.regex.Pattern.compile("^```"); // 匹配代码块分隔符
        
        boolean inCodeBlock = false; // 跟踪是否在代码块内
        java.util.Map<String, Integer> dupCounter = new java.util.HashMap<>();
        
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            
            // 检查是否进入/退出代码块
            if (codeBlockPattern.matcher(line.trim()).find()) {
                inCodeBlock = !inCodeBlock;
                continue; // 跳过代码块分隔符行
            }
            
            // 在代码块内，跳过标题匹配
            if (inCodeBlock) {
                continue;
            }
            
            // 正常的标题匹配逻辑
            java.util.regex.Matcher matcher = headingPattern.matcher(line);
            if (matcher.find()) {
                String hashes = matcher.group(1);
                String text = matcher.group(2).trim();
                String anchorId = matcher.group(3);
                
                int level = hashes.length();
                int lineNumber = i + 1; // 行号从1开始
                
                // 如果没有显式指定 anchorId，按标题文本生成。
                // 不能用行号：预览分节渲染时行号会错位，而表格规范化与公式/图表替换
                // 也会增删行，使行号在全文模式下同样对不上。
                if (anchorId == null || anchorId.isEmpty()) {
                    anchorId = nextHeadingAnchor(text, dupCounter);
                }
                
                toc.add(new TocItem(text, level, lineNumber, anchorId));
            }
        }
        
        return toc;
    }

    /**
     * 规范化 Markdown 表格：
     * - 在表格块前后确保有一个空行
     * - 去除表格行首多余的竖线左侧空白
     */
    private String normalizeMarkdownTables(String src) {
        if (src == null || src.isEmpty()) return src;
        String[] lines = src.split("\n", -1);
        StringBuilder out = new StringBuilder(src.length() + 64);
        boolean inTableBlock = false;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();

            boolean isFence = trimmed.startsWith("```");
            boolean isRow = !isFence && looksLikeTableRow(trimmed);
            boolean isSep = !isFence && looksLikeTableSeparator(trimmed);

            if (!inTableBlock && (isRow || isSep)) {
                // 表格块开始：确保表格前有一个空行（即前面以两个换行结尾）
                if (out.length() > 0) {
                    int len = out.length();
                    boolean hasBlank = len >= 2 && out.charAt(len - 1) == '\n' && out.charAt(len - 2) == '\n';
                    if (!hasBlank) out.append('\n');
                }
                inTableBlock = true;
            } else if (inTableBlock && !(isRow || isSep)) {
                // 表格块结束：补空行
                if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
                out.append('\n');
                inTableBlock = false;
            }

            if (inTableBlock && (isRow || isSep)) {
                // 简单规范化：两端加上竖线
                String t = trimmed;
                // 避免影响对齐符号（:-:）的列，两侧只补缺失的一侧
                if (!t.startsWith("|")) t = "|" + t;
                if (!t.endsWith("|")) t = t + "|";
                out.append(t).append('\n');
            } else {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    // 将 "## 标题 (#id)" 规范化为 "## 标题 {#id}"，便于 AttributesExtension 识别
    private String normalizeHeadingAnchors(String src){
        if (src == null || src.isEmpty()) return src;
        String[] lines = src.split("\n", -1);
        StringBuilder out = new StringBuilder(src.length());
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("^(#{1,6}\\s+.*)\\s\\(#([A-Za-z0-9_-]+)\\)\\s*$");
        for (String line : lines){
            java.util.regex.Matcher m = p.matcher(line);
            if (m.find()){
                String left = m.group(1);
                String id = m.group(2);
                out.append(left).append(' ').append("{#").append(id).append("}").append('\n');
            } else {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }
    
    /**
     * 为所有标题添加锚点ID（如果尚未指定）
     */
    /**
     * 由标题文本生成锚点 ID，同名标题按出现序号区分。
     * 目录提取与锚点注入必须共用此方法，否则点击目录跳不到预览的对应位置。
     */
    private String nextHeadingAnchor(String text, java.util.Map<String, Integer> dupCounter) {
        String slug = text.toLowerCase()
                          .replaceAll("[^a-z0-9\\u4e00-\\u9fa5]+", "-")
                          .replaceAll("^-+|-+$", "");
        if (slug.isEmpty()) slug = "h";
        int n = dupCounter.merge(slug, 1, Integer::sum);
        return "h-" + Integer.toHexString(slug.hashCode()) + (n > 1 ? ("-" + n) : "");
    }

    /**
     * 为没有锚点的标题注入 {#id}。
     *
     * @param dupSeed 章节之前已出现过的同名标题计数。分节渲染时只看得到局部内容，
     *                必须由调用方按全文预置，同名标题的序号才能与目录一致。
     */
    private String addHeadingAnchors(String src, java.util.Map<String, Integer> dupSeed) {
        if (src == null || src.isEmpty()) return src;
        
        String[] lines = src.split("\n", -1);
        StringBuilder out = new StringBuilder(src.length());
        
        // 匹配标题行，可能已经有 {#id} 或没有
        java.util.regex.Pattern headingPattern = java.util.regex.Pattern.compile("^(#{1,6}\\s+)(.+?)(?:\\s*\\{#([A-Za-z0-9_-]+)\\})?\\s*$");
        java.util.regex.Pattern codeBlockPattern = java.util.regex.Pattern.compile("^```");
        boolean inCodeBlock = false;
        
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            
            // 与目录提取保持一致地跳过代码块，否则代码里的 # 注释会拿到锚点、
            // 使标题序列错位，目录跳转全部偏移
            if (codeBlockPattern.matcher(line.trim()).find()) {
                inCodeBlock = !inCodeBlock;
                out.append(line).append('\n');
                continue;
            }
            if (inCodeBlock) {
                out.append(line).append('\n');
                continue;
            }
            
            java.util.regex.Matcher matcher = headingPattern.matcher(line);
            
            if (matcher.find()) {
                String hashes = matcher.group(1);
                String text = matcher.group(2).trim();
                String existingId = matcher.group(3);
                
                if (existingId == null || existingId.isEmpty()) {
                    // 没有锚点ID，自动生成
                    String anchorId = nextHeadingAnchor(text, dupSeed);
                    out.append(hashes).append(text).append(" {#").append(anchorId).append("}").append('\n');
                } else {
                    // 已有锚点ID，保持原样
                    out.append(line).append('\n');
                }
            } else {
                // 不是标题行，保持原样
                out.append(line).append('\n');
            }
        }
        
        return out.toString();
    }

    private boolean looksLikeTableRow(String trimmed) {
        // 至少包含两个竖线，且不是标题/列表行
        long bars = trimmed.chars().filter(ch -> ch == '|').count();
        if (bars < 2) return false;
        if (trimmed.startsWith("#") || trimmed.startsWith("*") || trimmed.startsWith("-") && !trimmed.contains("|")) return false;
        return true;
    }

    private boolean looksLikeTableSeparator(String trimmed) {
        if (!trimmed.contains("|")) return false;
        String withoutPipes = trimmed.replace("|", "").trim();
        // 仅由 - : 和 空格 组成
        for (int i = 0; i < withoutPipes.length(); i++) {
            char c = withoutPipes.charAt(i);
            if (!(c == '-' || c == ':' || Character.isWhitespace(c))) return false;
        }
        // 至少包含一个 -
        return withoutPipes.indexOf('-') >= 0;
    }

    private String replaceAllLatexWithImages(String text) {
        if (text == null) return "";
        String out = text;
        out = replaceByRegex(out, "\\$\\$(.+?)\\$\\$", true);
        out = replaceByRegex(out, "\\\\\\[(.+?)\\\\\\]", true);
        out = replaceByRegex(out, "\\\\\\((.+?)\\\\\\)", false);
        return out;
    }

    private final java.util.Map<String, BufferedImage> latexImageCache = new java.util.HashMap<>();
    private BufferedImage renderLatexToImage(String latex) {
        try{
            if (latexImageCache.containsKey(latex)) return latexImageCache.get(latex);
            TeXFormula formula = new TeXFormula(latex);
            TeXIcon icon = formula.createTeXIcon(TeXConstants.STYLE_DISPLAY, 20f);
            BufferedImage image = new BufferedImage(icon.getIconWidth(), icon.getIconHeight(), BufferedImage.TYPE_INT_ARGB);
            Graphics2D g2 = image.createGraphics();
            g2.setColor(new Color(0,0,0,0));
            g2.fillRect(0, 0, image.getWidth(), image.getHeight());
            g2.setColor(Color.BLACK);
            icon.paintIcon(new JLabel(), g2, 0, 0);
            g2.dispose();
            latexImageCache.put(latex, image);
            return image;
        }catch(Exception ex){
            return new BufferedImage(1,1,BufferedImage.TYPE_INT_ARGB);
        }
    }

    private String replaceByRegex(String input, String regex, boolean block) {
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(regex, java.util.regex.Pattern.DOTALL);
        java.util.regex.Matcher m = p.matcher(input);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String latex = m.group(1);
            try {
                BufferedImage img = renderLatexToImage(latex);
                // 将图片写入临时文件，通过 file:// URI 嵌入，避免 JEditorPane 不支持 data URI 的问题
                File dir = new File(System.getProperty("java.io.tmpdir"), "fastpig_preview");
                if (!dir.exists()) dir.mkdirs();
                String name = Integer.toHexString((latex+"|"+block).hashCode()) + ".png";
                File f = new File(dir, name);
                ImageIO.write(img, "png", f);
                String style = block ? "display:block;margin:8px 0;" : "vertical-align:middle;";
                String tag = "<img style='"+style+"' src='" + f.toURI().toString() + "'/>";
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(tag));
            } catch (Exception e) {
                m.appendReplacement(sb, "<span style='color:#c00'>公式错误</span>");
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private void updateSuggestions(){
        // 仅在首行时触发联想
        int caret = bodyArea.getCaretPosition();
        int firstNl = bodyArea.getText().indexOf('\n');
        if (firstNl >= 0 && caret > firstNl) { suggestPopup.setVisible(false); return; }
        String[] parsed = parseFirstLine(bodyArea.getText());
        String q = parsed[1].isEmpty()? parsed[2] : parsed[1];
        if (q == null) q = "";
        
        // 调试日志
        logger.debug("[updateSuggestions] q='{}', isVectorTrigger={}", q, VectorSearchManager.isVectorSearchTrigger(q));
        
        if (q.isEmpty()) { suggestPopup.setVisible(false); return; }

        // 块直达必须排在向量检索之前：isVectorSearchTrigger 对任何不以 : 开头的输入都返回 true，
        // 放在后面就永远轮不到。只有真命中块候选才拦截，没命中仍走原来的向量检索/笔记联想。
        if (showBlockSuggestions(q, firstNl)) {
            return;
        }

        // 检查是否为向量检索触发（直接输入触发，: 或 ： 开头不触发）
        if (VectorSearchManager.isVectorSearchTrigger(q)) {
            logger.debug("[updateSuggestions] 触发向量检索分支, q='{}'", q);
            suggestPopup.setVisible(false);
            // 交给 VectorSearchManager 处理（带 debounce）
            VectorSearchManager.getInstance().onInputChanged(q, bodyArea);
            return;
        }

        // 快捷命令匹配：去掉 : 或 ： 前缀
        String searchKey = q;
        if (q.startsWith(":") || q.startsWith("：")) {
            searchKey = q.substring(1);
        }

        // 普通首字母/前缀匹配
        // 优先 key 前缀，无结果再按描述包含
        List<NoteDto> list = repository.searchByKeyPrefix(searchKey, 20);
        if (list.isEmpty()) list = repository.searchByDescContains(searchKey, 20);
        suggestModel.clear();
        suggestBlockHits.clear();
        for (NoteDto n : list){
            String key = (n.key!=null?n.key:"");
            String desc = (n.desc!=null?n.desc: n.title!=null?n.title:"");
            suggestModel.addElement(key + (key.isEmpty()? "": " ") + desc);
        }
        showSuggestPopup(firstNl);
    }

    /**
     * 「key/前缀」直达块：分隔符左边必须精确命中一篇未删除、非私密的笔记，且真的查到块候选，
     * 才弹出联想并返回 true。返回 false 时不改任何状态，调用方继续走向量检索或笔记联想，
     * 所以描述里本来就带斜杠的笔记、以及没匹配上的前缀都不受影响。
     */
    private boolean showBlockSuggestions(String q, int firstNl) {
        String separator = AppConfig.getInstance().getString(ConfigKeys.SEARCH_BLOCK_SEPARATOR);
        var blockQuery = com.gt.kb.search.BlockPrefixQuery.parse(q, separator);
        if (blockQuery.isEmpty()) {
            return false;
        }
        NoteDto owner = repository.findByKey(blockQuery.get().noteKey());
        if (owner == null || owner.deleted || owner.encrypted || owner.key == null) {
            return false;
        }
        int limit = AppConfig.getInstance().getInt(ConfigKeys.SEARCH_BLOCK_PREFIX_LIMIT);
        List<com.gt.kb.model.BlockSummary> hits = noteService.blockRepository()
                .searchBlockTitlePrefix(owner.key, blockQuery.get().prefix(), limit);
        if (hits.isEmpty()) {
            return false;
        }
        suggestModel.clear();
        suggestBlockHits.clear();
        for (com.gt.kb.model.BlockSummary b : hits) {
            String title = b.title() == null || b.title().isEmpty() ? "（无标题块）" : b.title();
            suggestModel.addElement(title + "  · 第 " + b.startLine() + " 行");
            suggestBlockHits.add(b);
        }
        showSuggestPopup(firstNl);
        return true;
    }

    /** 联想候选非空时在首行下方弹出，只剩一项就自动选中；空则收起。 */
    private void showSuggestPopup(int firstNl) {
        if (suggestModel.size() == 0) {
            suggestPopup.setVisible(false);
            return;
        }
        if (suggestModel.size() == 1) {
            suggestSelectedIndex = 0;
            suggestList.setSelectedIndex(0);
            suggestList.ensureIndexIsVisible(0);
        }
        try{
            // 在正文首行下方显示
            Rectangle r = bodyArea.modelToView(Math.min(firstNl>=0? firstNl : bodyArea.getText().length(), bodyArea.getCaretPosition()));
            if (r == null) r = new Rectangle(0, 0, 400, bodyArea.getFontMetrics(bodyArea.getFont()).getHeight());
            suggestPopup.show(bodyArea, 0, r.y + r.height);
            javax.swing.SwingUtilities.invokeLater(() -> bodyArea.requestFocusInWindow());
        }catch(Exception ignored){}
    }

    private void applySuggestion(){
        int idx = suggestSelectedIndex >= 0 && suggestSelectedIndex < suggestModel.size()
                ? suggestSelectedIndex
                : (suggestModel.size() > 0 ? 0 : -1);
        if (idx < 0) return;
        // 块候选：开笔记并跳到块所在行，首行由 openNoteAndJumpToH1 清掉
        if (!suggestBlockHits.isEmpty()) {
            com.gt.kb.model.BlockSummary b = suggestBlockHits.get(idx);
            suggestPopup.setVisible(false);
            suggestSelectedIndex = -1;
            openNoteAndJumpToBlock(b.noteKey(), b.blockId(), b.startLine());
            return;
        }
        String s = suggestModel.get(idx);
        if (s.trim().isEmpty()) return;
        String key; String desc = "";
        int sp = s.indexOf(' ');
        if (sp > 0) { key = s.substring(0, sp).trim(); desc = s.substring(sp+1).trim(); }
        else { key = s.trim(); }
        suggestPopup.setVisible(false);
        suggestSelectedIndex = -1;
        if (com.gt.kb.KbDirectory.AGGREGATE_KEY.equals(key)) {
            openKbTreeForAggregate();
            return;
        }
        List<NoteDto> list = repository.searchByKeyOrText(key, 1);
        if (!list.isEmpty()) {
            // loadNote 会整体覆盖编辑区，不必先替换首行；先过脏检查，避免丢掉上一篇没落盘的字
            loadNote(list.get(0));
            return;
        }
        // 没有这篇笔记：把首行写成选中的 key，其余正文保持，等用户保存成新建笔记
        String text = bodyArea.getText();
        int nl = text.indexOf('\n');
        String rest = nl >= 0 ? text.substring(nl) : "";
        bodyArea.setText(key + (desc.isEmpty()? "": (" " + desc)) + rest);
        updateFirstLineHighlight();
    }

    /**
     * 编辑区里还有没落盘的字时，先问一句再覆盖。
     *
     * 以前 loadNote 无条件 setText：用户「再过来查看」时，刚敲的内容被磁盘上的旧正文换掉，
     * 同一时刻 undo 栈也被丢弃，字就再也找不回来了。
     *
     * @return false 表示用户取消，调用方不要继续覆盖编辑区
     */
    private boolean confirmDiscardUnsaved(String targetKey) {
        if (isLoading) return true;
        if (!AppConfig.getInstance().getBoolean(ConfigKeys.EDITOR_RELOAD_CONFIRM)) return true;
        if (!isEditorDirty()) return true;

        String draft = draftService.snapshot(current == null ? targetKey : current.key,
                bodyArea.getText(), "切换笔记前未保存");
        String from = current == null ? targetKey : current.key;
        int choice = JOptionPane.showOptionDialog(this,
                "「" + from + "」还有没保存的内容，继续加载「" + targetKey + "」会丢掉编辑区里没落盘的字。"
                        + (draft == null ? "" : ("\n已抄一份草稿到：\n" + draft)),
                "有未保存的内容", JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE,
                null, new Object[]{"先保存再加载", "丢弃并加载", "取消"}, "取消");
        if (choice == JOptionPane.CANCEL_OPTION || choice == JOptionPane.CLOSED_OPTION) {
            return false;
        }
        if (choice == JOptionPane.YES_OPTION) {
            saveUnified(true);
            // 还是没存上就别覆盖，否则「先保存」等于把字丢两次
            return !isEditorDirty();
        }
        return true;
    }

    /** 编辑区当前文本与上一次落盘/加载的文本不一致，就是还有没保存的字。 */
    private boolean isEditorDirty() {
        return !bodyArea.getText().equals(savedEditorText);
    }

    /** 落盘或加载完成时打点，脏检查以此为基准。 */
    private void markEditorSaved() {
        savedEditorText = bodyArea.getText();
    }

    private void loadNote(NoteDto n){
        if (n == null) return;
        if (com.gt.kb.KbDirectory.AGGREGATE_KEY.equals(n.key)) {
            openKbTreeForAggregate();
            return;
        }
        if (!confirmDiscardUnsaved(n.key)) return;
        isLoading = true; // 开始加载，防止触发自动保存
        try {
            // 确保从文件加载最新正文
            try {
                NoteDto full = noteService.load(n.id);
                if (full != null) {
                    n = full;
                }
            } catch (Exception e) {
                logger.error("加载笔记正文失败: {} - {}", n.id, e.getMessage());
            }

        // 上一篇如果是私密笔记，切走时立即清掉内存中的明文密钥
        com.gt.crypto.NoteEncryptionService.lock(current);

        // 私密笔记：先解锁再灌入编辑区，解锁失败就不打开
        if (n.encrypted && !unlockNote(n)) {
            return;
        }

        current = n;
        String first = (n.key==null? "" : n.key) + (n.desc!=null && !n.desc.isEmpty()? (" " + n.desc) : "");
        String body = n.bodyMd==null? "" : n.bodyMd;
        if (!body.startsWith("\n") && !body.isEmpty()) body = "\n" + body;
        // 先清理与旧文档绑定的偏移量状态，此时偏移仍然有效
        resetEditorTransientState();
        bodyArea.setText(first + body);
        // setText 产生"删除全文 + 插入全文"两条编辑记录，必须在此丢弃
        undoManager.discardAllEdits();
        // 将光标移到文档开头（首行末尾）
        bodyArea.setCaretPosition(first.length());
        updateFirstLineHighlight();
        updateEditorStatus();
        markEditorSaved();
        } finally {
            isLoading = false; // 加载完成
        }
    }

    /**
     * 把当前笔记设为私密，或取消私密（Alt+K）。
     * 取消私密前笔记必然已解锁，因此 bodyMd 是明文，直接落盘即可。
     */
    private void togglePrivateNote() {
        if (current == null) {
            JOptionPane.showMessageDialog(this, "请先保存笔记再设置私密", "提示", JOptionPane.INFORMATION_MESSAGE);
            return;
        }

        if (current.encrypted) {
            int confirm = JOptionPane.showConfirmDialog(this,
                    "取消私密后，笔记「" + current.key + "」将以明文保存，确定吗？",
                    "取消私密", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
            if (confirm != JOptionPane.YES_OPTION) return;

            com.gt.crypto.NoteEncryptionService.disable(current);
            if (!saveUnified(true)) {
                return; // 没落盘时状态栏已经写了原因，别再盖一句「已取消私密」
            }
            statusLeft.setText("已取消私密");
            return;
        }

        AppConfig config = AppConfig.getInstance();
        if (!config.isMasterPasswordSet()) {
            JOptionPane.showMessageDialog(this,
                    "请先在设置中配置主密码。\n主密码是忘记笔记密码后唯一的恢复通道，未设置时不允许加密。",
                    "尚未设置主密码", JOptionPane.WARNING_MESSAGE);
            return;
        }

        char[] notePwd = promptNewPassword("为笔记「" + current.key + "」设置密码");
        if (notePwd == null) return;

        char[] masterPwd = promptPassword("请输入主密码以建立恢复通道");
        if (masterPwd == null) {
            com.gt.crypto.NoteCrypto.wipe(notePwd);
            return;
        }

        try {
            if (!config.verifyMasterPassword(masterPwd)) {
                JOptionPane.showMessageDialog(this, "主密码错误", "设置失败", JOptionPane.WARNING_MESSAGE);
                return;
            }
            com.gt.crypto.NoteEncryptionService.enable(current, notePwd, masterPwd);
            if (!saveUnified(true)) {
                return;
            }
            statusLeft.setText("已设为私密笔记");
            JOptionPane.showMessageDialog(this,
                    "笔记已加密。下次打开需要输入密码，忘记时可用主密码恢复。",
                    "已设为私密", JOptionPane.INFORMATION_MESSAGE);
        } catch (Exception e) {
            logger.error("设置私密笔记失败: {}", current.key, e);
            JOptionPane.showMessageDialog(this, "设置失败: " + e.getMessage(), "错误", JOptionPane.ERROR_MESSAGE);
        } finally {
            com.gt.crypto.NoteCrypto.wipe(notePwd);
            com.gt.crypto.NoteCrypto.wipe(masterPwd);
        }
    }

    /** 输入一次密码 */
    private char[] promptPassword(String message) {
        JPasswordField field = new JPasswordField(20);
        int result = JOptionPane.showConfirmDialog(this, new Object[]{message, field},
                "输入密码", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (result != JOptionPane.OK_OPTION) return null;
        char[] pwd = field.getPassword();
        return (pwd == null || pwd.length == 0) ? null : pwd;
    }

    /** 输入并确认新密码 */
    private char[] promptNewPassword(String message) {
        JPasswordField field = new JPasswordField(20);
        JPasswordField confirmField = new JPasswordField(20);
        int result = JOptionPane.showConfirmDialog(this,
                new Object[]{message, field, "再次输入以确认", confirmField},
                "设置密码", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
        if (result != JOptionPane.OK_OPTION) return null;

        char[] pwd = field.getPassword();
        char[] confirm = confirmField.getPassword();
        try {
            if (pwd == null || pwd.length == 0) {
                JOptionPane.showMessageDialog(this, "密码不能为空", "提示", JOptionPane.WARNING_MESSAGE);
                return null;
            }
            if (!java.util.Arrays.equals(pwd, confirm)) {
                JOptionPane.showMessageDialog(this, "两次输入的密码不一致", "提示", JOptionPane.WARNING_MESSAGE);
                return null;
            }
            return pwd;
        } finally {
            com.gt.crypto.NoteCrypto.wipe(confirm);
        }
    }

    /**
     * 弹出解锁框并尝试解密笔记正文。
     * 解锁成功后 note.bodyMd 变为明文，编辑器与预览无需感知加密。
     *
     * @return 是否解锁成功
     */
    private boolean unlockNote(NoteDto note) {
        // 能否走恢复通道，只看这篇笔记自己有没有主密码包裹的密钥，
        // 不看 config.properties 里的校验值。重装或重新打包会换掉配置文件，
        // 但笔记里的包裹密钥仍然有效，此时若以配置为准就会把恢复通道白白锁死。
        boolean masterAvailable = note.masterWrappedDek != null && !note.masterWrappedDek.isEmpty();
        
        while (true) {
            UnlockNoteDialog.Result input = UnlockNoteDialog.prompt(this, note.key, masterAvailable);
            if (input == null) {
                statusLeft.setText("已取消解锁");
                return false;
            }
            try {
                com.gt.crypto.NoteEncryptionService.unlock(note, input.password, input.useMaster);
                statusLeft.setText("已解锁");
                return true;
            } catch (com.gt.crypto.NoteCrypto.WrongPasswordException e) {
                JOptionPane.showMessageDialog(this, "密码错误", "解锁失败", JOptionPane.WARNING_MESSAGE);
            } catch (Exception e) {
                logger.error("解锁笔记失败: {}", note.key, e);
                JOptionPane.showMessageDialog(this, "解锁失败: " + e.getMessage(), "错误", JOptionPane.ERROR_MESSAGE);
                return false;
            } finally {
                input.wipe();
            }
        }
    }

    /**
     * 清理所有以绝对偏移量记录、且只对当前文档有效的编辑器状态。
     * 必须在 setText 切换文档内容之前调用：多光标与搜索/替换命中位置都存的是裸偏移，
     * 换文档后这些偏移会指向错误位置，导致静默插入到错处或跳转时抛异常。
     */
    private void resetEditorTransientState() {
        if (multiCursorManager != null) {
            multiCursorManager.exitMultiCursorMode();
        }
        clearSearchHighlights();
        searchMatchPositions.clear();
        currentSearchIndex = -1;
        clearReplaceHighlights();
        replaceMatchPositions.clear();
        replaceMatchLengths.clear();
        currentReplaceIndex = -1;
    }

    private void doSearchFromFirstLine() {
        String[] parsed = parseFirstLine(bodyArea.getText());
        String q = parsed[1].isEmpty()? parsed[2] : parsed[1];
        if (q==null) q="";
        List<NoteDto> list = repository.searchByKeyOrText(q.trim(), 1);
        if (!list.isEmpty()) {
            loadNote(list.get(0));
        }
    }

    /**
     * 清空编辑区内容
     */
    private void clearEditor() {
        current = null;
        resetEditorTransientState();
        bodyArea.setText("");
        undoManager.discardAllEdits();
        bodyArea.requestFocus();
        updateFirstLineHighlight();
        updateEditorStatus();
        markEditorSaved();
        statusLeft.setText("已清空");
    }

    /**
     * @return null 表示已经落盘；否则是没保存的原因，由 saveUnified 统一提示并留草稿
     */
    private String saveNew(boolean manual) {
        String[] parsed = splitFirstLineAndBody(bodyArea.getText());
        if (parsed[1].isEmpty()) { return "首行需要写成「快捷命令 描述」，新建笔记才有名字"; }
        if (com.gt.kb.KbDirectory.AGGREGATE_KEY.equals(parsed[1])) {
            return "「all」已退役为知识库目录，不能再用作快捷命令";
        }
        // 保存选区状态
        int selectionStart = bodyArea.getSelectionStart();
        int selectionEnd = bodyArea.getSelectionEnd();
        NoteDto n = new NoteDto();
        n.id = UUID.randomUUID().toString();
        n.key = parsed[1];
        n.desc = parsed[2];
        n.title = n.desc;
        n.tags = new java.util.ArrayList<>();
        n.bodyMd = parsed[3];
        n.frontMatter = null;
        long now = System.currentTimeMillis();
        n.createdAt = now;
        n.updatedAt = now;
        n.version = 1;
        // 词面猜测是纯字符串匹配，可以同步做；向量猜测慢，保存后再后台补
        TaxonomyGuesser.Guess guess = TaxonomyGuesser.matchKeyword(currentTaxonomy(), n.key, n.desc);
        if (guess != null) {
            n.domain = guess.domain();
            n.topic = guess.topic();
        }
        // 使用 NoteService 保存（同时写入文件和索引）
        BlockIdAssigner.Result ids = noteService.save(n);
        // 只更新 current，不重新加载文本
        current = n;
        updateEditorStatus();
        syncEditorAfterSave(ids, selectionStart, selectionEnd);
        refineClassificationAsync(n, bodyArea.getText());
        return null;
    }

    /**
     * @return null 表示已经落盘；否则是没保存的原因，由 saveUnified 统一提示并留草稿
     */
    private String updateCurrent(boolean manual) {
        if (current == null) {
            // 等价保存为新
            return saveNew(manual);
        }
        // 敲在「key desc」上方的字会顶掉首行，先把它收回正文，否则下面必然判成改 key
        String text = repairKeyLinePlacement(bodyArea.getText());
        String[] parsed = splitFirstLineAndBody(text);
        if (parsed[1].isEmpty()) { return "首行需要写成「快捷命令 描述」，否则认不出这篇笔记"; }
        // 保存选区状态
        int selectionStart = bodyArea.getSelectionStart();
        int selectionEnd = bodyArea.getSelectionEnd();
        String newKey = parsed[1];
        // 如果快捷命令已改变，则按"保存为新"处理；否则更新当前
        if (!newKey.equals(current.key)) {
            return "首行的快捷命令是 " + newKey + "，当前这篇笔记是 " + current.key
                    + "；要换命令请新建笔记后删除旧笔记";
        }
        current.key = newKey;
        current.desc = parsed[2];
        current.title = current.desc;
        current.bodyMd = parsed[3];
        current.updatedAt = System.currentTimeMillis();
        current.version = Math.max(1, current.version + 1);
        // 使用 NoteService 保存（同时写入文件和索引）
        BlockIdAssigner.Result ids = noteService.save(current);
        // 只更新状态，不重新加载文本
        updateEditorStatus();
        syncEditorAfterSave(ids, selectionStart, selectionEnd);
        return null;
    }

    /**
     * 把敲在首行上方的文字收回正文。
     *
     * 首行「key desc」是快捷命令和描述的唯一载体，用户习惯在最上面补内容，一敲回车
     * 首行就被顶到第 2 行往下：解析出来的 key 成了正文里的第一个词，保存会被 key 校验挡掉，
     * 而挡掉以前也当成成功，界面上照样显示「已保存」——内容就是这么丢的。
     *
     * @return 修正后的编辑区文本；首行本来就对、或窗口内找不到首行时原样返回
     */
    private String repairKeyLinePlacement(String text) {
        int idx = findMisplacedKeyLine(text);
        if (idx < 0) {
            return text;
        }
        String repaired = com.gt.kb.text.KeyLinePlacement.reorder(text, idx);
        int caret = com.gt.kb.text.KeyLinePlacement.mapCaret(text, idx, bodyArea.getCaretPosition());

        boolean loading = isLoading;
        isLoading = true; // 回收首行不是用户编辑，不该再触发一轮自动保存
        try {
            bodyArea.setText(repaired);
            bodyArea.setCaretPosition(Math.min(caret, repaired.length()));
            updateFirstLineHighlight();
        } finally {
            isLoading = loading;
        }
        logger.info("[保存] 已把敲在首行上方的 {} 行收回正文: key={}", idx, current.key);
        return repaired;
    }

    /** 首行不是当前笔记的「key desc」，但前 N 行里能找到它 —— 返回它所在的行号，否则 -1。 */
    private int findMisplacedKeyLine(String text) {
        if (current == null) {
            return -1;
        }
        return com.gt.kb.text.KeyLinePlacement.findMisplacedKeyLine(text, current.key,
                AppConfig.getInstance().getInt(ConfigKeys.EDITOR_KEY_LINE_WINDOW));
    }

    /**
     * 保存后对齐编辑区与落盘正文。
     *
     * 补了块 ID 就必须把新行插回去：编辑区留着没有 ID 的旧文本，下次保存会再分配一批新 ID。
     * 插入用 Document.insertString，光标和选区由 Swing 的 Position 自动顺延，
     * 不能再按保存前的裸偏移恢复——那些偏移已经被插入的行推偏了。
     */
    private void syncEditorAfterSave(BlockIdAssigner.Result ids, int selectionStart, int selectionEnd) {
        if (ids.changed()) {
            boolean loading = isLoading;
            isLoading = true; // 回填 ID 不是用户编辑，不该再触发一轮自动保存
            try {
                BlockIdEditorSync.apply(bodyArea, ids);
            } catch (Exception e) {
                logger.warn("[块ID] 编辑区回填失败: {}", e.getMessage());
            } finally {
                isLoading = loading;
            }
            markEditorSaved();
            return;
        }
        try {
            int textLength = bodyArea.getText().length();
            bodyArea.setSelectionStart(Math.min(selectionStart, textLength));
            bodyArea.setSelectionEnd(Math.min(selectionEnd, textLength));
        } catch (Exception ignored) {}
        markEditorSaved();
    }

    /** @return 这次是否真的落盘了；调用方据此决定还要不要写「已保存」之类的状态 */
    private boolean saveUnified(boolean manual) {
        // 锁定态一律不保存：此时编辑区里的内容不是这篇笔记的明文，
        // 存下去会把空内容或别的内容重新加密写回，直接毁掉原文
        if (current != null && current.encrypted && current.runtimeDek == null) {
            if (manual) {
                JOptionPane.showMessageDialog(this, "笔记处于锁定状态，无法保存", "提示", JOptionPane.WARNING_MESSAGE);
            }
            statusLeft.setText("已锁定，未保存");
            return false;
        }
        String reason;
        boolean isNew = (current == null);
        try{
            statusLeft.setText(manual? "保存中…" : "自动保存中…");
            reason = isNew ? saveNew(manual) : updateCurrent(manual);
        }catch(Exception ex){
            logger.error("[保存] 保存异常: key={}", current == null ? "-" : current.key, ex);
            reason = "保存出错：" + ex.getMessage();
        }
        if (reason != null) {
            reportSaveAbort(reason, manual);
            return false;
        }
        lastSavedAt = System.currentTimeMillis();
        statusLeft.setText(manual? "已保存" : "已自动保存");
        if (isNew && current != null) {
            statusLeft.setText(NoteDto.DEFAULT_DOMAIN.equals(current.domain)
                    ? "已保存到待分类"
                    : "已保存到 " + current.domain + " / " + current.topic);
        }
        updateEditorStatus();
        refreshKbTree();
        return true;
    }

    /**
     * 一个字都没落盘时不能说「已保存」。
     * 以前校验没过只是弹个框就返回，状态栏照样写已保存，用户带着没落盘的内容切走，
     * 下一次加载把编辑区整片换成磁盘上的旧正文，内容就这么没了。
     */
    private void reportSaveAbort(String reason, boolean manual) {
        String draft = draftService.snapshot(current == null ? "" : current.key,
                bodyArea.getText(), reason);
        statusLeft.setText(draft == null ? "未保存：" + reason : "未保存（已留草稿）：" + reason);
        logger.warn("[保存] 未保存: key={} 原因={}", current == null ? "-" : current.key, reason);
        if (manual) {
            JOptionPane.showMessageDialog(this,
                    reason + "\n\n编辑区内容没有落盘"
                            + (draft == null ? "，草稿也写不进去，请先复制出去。" : "，已抄一份草稿到：\n" + draft),
                    "未保存", JOptionPane.WARNING_MESSAGE);
        }
    }

    private com.gt.kb.Taxonomy currentTaxonomy() {
        return com.gt.kb.Taxonomy.loadOrDefault(noteService.getFileStorage().getNotesDir());
    }

    /** 点击状态栏分类标签：改分类并立即落盘。 */
    private void openClassifyDialog() {
        if (current == null) {
            JOptionPane.showMessageDialog(this, "请先保存笔记再设置分类", "提示", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        com.gt.kb.KbClassifyDialog.Result result =
                com.gt.kb.KbClassifyDialog.prompt(this, currentTaxonomy(), current);
        if (result == null) {
            return;
        }
        current.domain = result.domain();
        current.topic = result.topic();
        current.visibility = result.visibility();
        current.layer = result.layer();
        if (!saveUnified(true)) {
            return; // saveUnified 已经写了「未保存：原因」，分类标签保持原样
        }
        statusLeft.setText("分类已保存");
    }

    /**
     * 词面没命中时，用向量相似度再猜一次。
     * 推理耗时，放后台线程；结果只在仍是同一篇笔记时套用。
     */
    private void refineClassificationAsync(NoteDto note, String textAtSave) {
        if (!NoteDto.DEFAULT_DOMAIN.equals(note.domain)) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
                com.gt.vector.EmbeddingService embedding = com.gt.vector.EmbeddingService.getInstance();
                if (!embedding.isAvailable()) {
                    return;
                }
                TaxonomyGuesser guesser = new TaxonomyGuesser(currentTaxonomy(), embedding::embed,
                        AppConfig.getInstance().getDouble(ConfigKeys.KB_GUESS_MIN_SCORE));
                TaxonomyGuesser.Guess guess = guesser.guess(note.key, note.desc, note.bodyMd, repository.findAll());
                if (NoteDto.DEFAULT_DOMAIN.equals(guess.domain())) {
                    return;
                }
                SwingUtilities.invokeLater(() -> {
                    if (current != note) {
                        return;
                    }
                    note.domain = guess.domain();
                    note.topic = guess.topic();
                    updateClassifyLabel();
                    // 正文没被动过才顺手存一次；否则留给下一次保存，避免覆盖用户正在输入的内容
                    if (textAtSave.equals(bodyArea.getText()) && saveUnified(false)) {
                        statusLeft.setText("已保存到 " + guess.domain() + " / " + guess.topic());
                    }
                });
            } catch (Exception e) {
                logger.warn("[分类猜测] 失败: {}", e.getMessage());
            }
        }, "kb-classify-guess");
        worker.setDaemon(true);
        worker.start();
    }

    private void deleteCurrent() {
        if (current == null) {
            JOptionPane.showMessageDialog(this, "未选择条目", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        int opt = JOptionPane.showConfirmDialog(this, "确认删除（可恢复）?", "确认", JOptionPane.YES_NO_OPTION);
        if (opt == JOptionPane.YES_OPTION) {
            // 使用 NoteService 删除（同时更新文件和索引）
            noteService.delete(current.id);
            refreshKbTree();
            // 保存最近一次删除，用于撤销
            lastDeletedKey = current.key;
            lastDeletedExpireAt = System.currentTimeMillis() + 60000; // 60秒内可撤销
            clearEditor(); // 删除后不再自动加载下一条，保持界面空白
            startUndoCountdown(60);
        }
    }

    // 撤销删除（Alt+Z 在5秒内有效）
    private String lastDeletedKey;
    private long lastDeletedExpireAt = 0L;
    private javax.swing.Timer undoCountdownTimer;
    private int undoSecondsRemaining = 0;

    private void startUndoCountdown(int seconds){
        try{
            if (undoCountdownTimer != null) { undoCountdownTimer.stop(); }
            undoSecondsRemaining = Math.max(0, seconds);
            updateUndoStatusBar();
            undoCountdownTimer = new javax.swing.Timer(1000, e -> {
                undoSecondsRemaining--;
                if (undoSecondsRemaining <= 0) {
                    stopUndoCountdown();
                    // 撤销期结束
                    lastDeletedKey = null;
                    lastDeletedExpireAt = 0L;
                    statusLeft.setText("就绪");
                } else {
                    updateUndoStatusBar();
                }
            });
            undoCountdownTimer.setRepeats(true);
            undoCountdownTimer.start();
        }catch(Exception ignored){}
    }

    private void stopUndoCountdown(){
        if (undoCountdownTimer != null) {
            undoCountdownTimer.stop();
            undoCountdownTimer = null;
        }
        undoSecondsRemaining = 0;
    }

    private void updateUndoStatusBar(){
        statusLeft.setText("已删除，" + undoSecondsRemaining + "秒内按 Alt+Z 撤销");
    }

    private static String orDefault(String s, String d) { return (s==null||s.trim().isEmpty())?d:s; }
    private static String trimOrNull(String s) { return (s==null)?null:(s.trim().isEmpty()?null:s.trim()); }

    // 首行高亮更新：选中 0..首个换行（或全文长度）
    private void updateFirstLineHighlight(){
        try{
            Highlighter hl = bodyArea.getHighlighter();
            if (firstLineHighlightTag != null){
                hl.removeHighlight(firstLineHighlightTag);
                firstLineHighlightTag = null;
            }
            // 用首行 Element 取结束偏移，避免每次文档变更都拷贝一份全文
            javax.swing.text.Document doc = bodyArea.getDocument();
            javax.swing.text.Element root = doc.getDefaultRootElement();
            if (root.getElementCount() == 0) return;
            // 首行 Element 的 endOffset 含换行符；无换行时为 length+1，两种情况减 1 都正确
            int end = Math.min(root.getElement(0).getEndOffset() - 1, doc.getLength());
            if (end > 0){
                firstLineHighlightTag = hl.addHighlight(0, end, firstLinePainter);
            }
        }catch(Exception ignored){}
    }

    private static String configuredBlockIdMode() {
        String mode = AppConfig.getInstance().getString(ConfigKeys.EDITOR_BLOCKID_DISPLAY);
        String v = mode == null ? "" : mode.trim().toLowerCase();
        return switch (v) {
            case "off", "hidden" -> v;
            default -> "gray";
        };
    }

    /** 设置页切换显示模式后立即生效，无需重启。 */
    public void refreshBlockIdDisplay() {
        blockIdMode = configuredBlockIdMode();
        bodyArea.repaint();
    }

    private void undoSoftDelete(){
        long now = System.currentTimeMillis();
        if (lastDeletedKey == null || now > lastDeletedExpireAt){
            JOptionPane.showMessageDialog(this, "撤销已过期", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        try{
            repository.restoreByKey(lastDeletedKey);
            NoteDto n = repository.findByKey(lastDeletedKey);
            lastDeletedKey = null;
            lastDeletedExpireAt = 0L;
            stopUndoCountdown();
            statusLeft.setText("已恢复");
            refreshKbTree();
            if (n != null) loadNote(n);
        }catch(Exception ex){
            JOptionPane.showMessageDialog(this, "恢复失败: "+ex.getMessage(), "错误", JOptionPane.ERROR_MESSAGE);
        }
    }

    // 更新状态栏右侧：行:列、字数、更新时间
    private void updateEditorStatus(){
        try{
            int caret = bodyArea.getCaretPosition();
            // Element API 定位行列，O(log n)；原先是每次按键都逐字符扫到光标处
            int lineIdx = bodyArea.getLineOfOffset(caret);
            int line = lineIdx + 1;
            int col = caret - bodyArea.getLineStartOffset(lineIdx) + 1;
            int len = bodyArea.getDocument().getLength();
            String time = lastSavedAt == 0 ? "" : new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date(lastSavedAt));
            statusRight.setText("" + line + ":" + col + "  |  " + len + "字  " + (time.isEmpty()? "": (" |  更新时间 " + time)));
            updateClassifyLabel();
            scheduleBlockStatusUpdate();
        }catch(Exception ignored){}
    }

    private void updateClassifyLabel() {
        if (classifyLabel == null) {
            return;
        }
        classifyLabel.setText(current == null ? ""
                : "[" + NoteDto.orDefault(current.domain, NoteDto.DEFAULT_DOMAIN)
                  + " / " + NoteDto.orDefault(current.topic, NoteDto.DEFAULT_TOPIC) + "]");
    }

    // 解析首行：返回 [rawFirstLine, key, desc]
    private String[] parseFirstLine(String text){
        if (text == null) return new String[]{"","",""};
        int i = text.indexOf('\n');
        String first = i>=0? text.substring(0, i) : text;
        // 语法只有一处实现：KeyLinePlacement 按任意空白切，全角空格和制表符也算分隔
        return new String[]{first,
                com.gt.kb.text.KeyLinePlacement.keyOf(first),
                com.gt.kb.text.KeyLinePlacement.descOf(first)};
    }

    // 拆分首行+正文：返回 [firstLine, key, desc, body]
    private String[] splitFirstLineAndBody(String text){
        if (text == null) return new String[]{"","","",""};
        int i = text.indexOf('\n');
        String first = i>=0? text.substring(0, i) : text;
        String body = i>=0? text.substring(i+1) : "";
        String[] f = parseFirstLine(first);
        return new String[]{first, f[1], f[2], body};
    }

    // 判断首行是否为 "非空key + 空格 + 非空desc" 结构
    private boolean isFirstLineStructured(){
        String[] f = parseFirstLine(bodyArea.getText());
        return !f[1].isEmpty() && !f[2].isEmpty();
    }

    /**
     * 设置窗口图标
     */
    private void setWindowIcon() {
        try {
            // 从资源文件加载图标
            java.io.InputStream iconStream = getClass().getResourceAsStream("/icons/FastPig.png");
            if (iconStream != null) {
                BufferedImage iconImage = javax.imageio.ImageIO.read(iconStream);
                setIconImage(iconImage);
                logger.debug("[图标] 窗口图标加载成功");
            } else {
                logger.warn("[图标] 未找到图标文件: /icons/FastPig.png");
            }
        } catch (Exception e) {
            logger.error("[图标] 加载窗口图标失败: {}", e.getMessage(), e);
        }
    }

    /**
     * 初始化系统托盘
     */
    private void initSystemTray() {
        // 检查系统是否支持托盘
        if (!SystemTray.isSupported()) {
            logger.warn("[托盘] 系统不支持托盘功能");
            return;
        }

        try {
            SystemTray tray = SystemTray.getSystemTray();
            
            // 创建托盘图标（使用简单的图标）
            Image trayImage = createTrayIcon();
            
            // 创建弹出菜单
            PopupMenu popup = new PopupMenu();
            
            // 显示主窗口（使用英文避免乱码）
            MenuItem showItem = new MenuItem("Show Window");
            showItem.addActionListener(e -> showFromTray());
            popup.add(showItem);
            
            popup.addSeparator();
            
            // 退出程序（使用英文避免乱码）
            MenuItem exitItem = new MenuItem("Exit");
            exitItem.addActionListener(e -> exitApplication());
            popup.add(exitItem);
            
            // 创建托盘图标
            trayIcon = new TrayIcon(trayImage, "FastPig - 快捷命令助手", popup);
            trayIcon.setImageAutoSize(true);
            
            // 双击托盘图标显示窗口
            trayIcon.addActionListener(e -> showFromTray());
            
            // 添加到系统托盘
            tray.add(trayIcon);
            
            logger.debug("[托盘] 系统托盘初始化成功");
            
        } catch (Exception e) {
            logger.error("[托盘] 初始化失败: {}", e.getMessage(), e);
        }
    }

    /**
     * 创建托盘图标
     */
    private Image createTrayIcon() {
        try {
            // 尝试从资源文件加载用户的 logo
            java.io.InputStream iconStream = getClass().getResourceAsStream("/icons/FastPig.png");
            if (iconStream != null) {
                BufferedImage originalImage = javax.imageio.ImageIO.read(iconStream);
                // 缩放到 16x16 用于托盘
                BufferedImage scaledImage = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
                Graphics2D g = scaledImage.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.drawImage(originalImage, 0, 0, 16, 16, null);
                g.dispose();
                logger.debug("[托盘] 托盘图标加载成功");
                return scaledImage;
            }
        } catch (Exception e) {
            logger.warn("[托盘] 加载图标失败，使用默认图标: {}", e.getMessage());
        }
        
        // 后备方案：创建简单的默认图标
        int size = 16;
        BufferedImage image = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(0, 120, 215));
        g.fillOval(0, 0, size, size);
        g.setColor(Color.WHITE);
        g.setFont(new Font("Arial", Font.BOLD, 12));
        FontMetrics fm = g.getFontMetrics();
        String text = "F";
        int x = (size - fm.stringWidth(text)) / 2;
        int y = ((size - fm.getHeight()) / 2) + fm.getAscent();
        g.drawString(text, x, y);
        g.dispose();
        return image;
    }

    /**
     * 隐藏窗口到托盘
     */
    private void hideToTray() {
        if (trayIcon != null) {
            setVisible(false);
            // 可选：显示托盘提示
            trayIcon.displayMessage(
                "FastPig Minimized", 
                "Double-click tray icon or right-click [Show Window] to restore",
                TrayIcon.MessageType.INFO
            );
            logger.debug("[托盘] 窗口已隐藏到托盘");
        } else {
            // 如果托盘不可用，则最小化窗口
            setState(Frame.ICONIFIED);
        }
    }

    /**
     * 从托盘恢复窗口
     */
    private void showFromTray() {
        setVisible(true);
        setState(Frame.NORMAL);
        toFront();
        requestFocus();
        logger.debug("[托盘] 从托盘恢复窗口");
    }

    /**
     * 退出应用程序（同步数据后退出）
     */
    private void exitApplication() {
        // 块目录长期持有一条 SQLite 连接，先释放，免得挡住下面的 WAL checkpoint 和库文件上传
        noteService.close();

        logger.info("[退出] 正在同步数据库到云端（最多等待5秒）...");
        boolean synced = DbSyncService.getInstance().syncToCloudWithTimeout(5);
        if (synced) {
            logger.info("[退出] 同步完成，退出程序");
        } else {
            logger.info("[退出] 同步跳过或超时，直接退出程序");
        }
        
        // 移除托盘图标
        if (trayIcon != null) {
            SystemTray.getSystemTray().remove(trayIcon);
        }

        System.exit(0);
    }

    /**
     * 获取退出方法的引用（供外部调用）
     */
    public void performExit() {
        exitApplication();
    }

    /**
     * 更新状态栏左侧文本（供外部调用，如全局热键）
     */
    public void updateStatusLeft(String text) {
        SwingUtilities.invokeLater(() -> statusLeft.setText(text));
    }
    
    /**
     * 静态方法：更新启动进度状态（供启动流程中其他类调用）
     */
    public static void updateStartupStatus(String text) {
        if (instance != null) {
            instance.updateStatusLeft(text);
        }
    }
    
    /**
     * 显示 `/` 快捷命令菜单
     */
    private void showSlashCommandMenu() {
        JPopupMenu slashMenu = new JPopupMenu();
        slashMenu.setBorder(BorderFactory.createLineBorder(new Color(200, 200, 200)));
        
        // 代码块 - 通用
        addSlashMenuItem(slashMenu, "💻 代码块", () -> insertTemplate("```\n\n```", 4));
        
        slashMenu.addSeparator();
        
        // 图片
        addSlashMenuItem(slashMenu, "🖼 图片(网络)", () -> insertTemplate("![描述](https://example.com/image.png)", 3));
        
        slashMenu.addSeparator();
        
        // 表格
        addSlashMenuItem(slashMenu, "📊 表格", () -> insertTemplate(
            "| 列1 | 列2 | 列3 |\n" +
            "|-----|-----|-----|\n" +
            "| 内容 | 内容 | 内容 |", 2));
        
        slashMenu.addSeparator();
        
        // 数学公式
        addSlashMenuItem(slashMenu, "🔢 行内公式", () -> insertTemplate("$  $", 1));
        addSlashMenuItem(slashMenu, "🔢 块级公式", () -> insertTemplate("$$\n\n$$", 3));
        
        slashMenu.addSeparator();
        
        // 列表
        addSlashMenuItem(slashMenu, "📝 无序列表", () -> insertTemplate("- ", 2));
        addSlashMenuItem(slashMenu, "🔢 有序列表", () -> insertTemplate("1. ", 3));
        addSlashMenuItem(slashMenu, "☑️ 任务列表", () -> insertTemplate("- [ ] ", 6));
        
        slashMenu.addSeparator();
        
        // 引用和分隔
        addSlashMenuItem(slashMenu, "💬 引用", () -> insertTemplate("> ", 2));
        addSlashMenuItem(slashMenu, "➖ 分隔线", () -> insertTemplate("\n---\n", 0));
        
        slashMenu.addSeparator();
        
        // 文本格式
        addSlashMenuItem(slashMenu, "**加粗**", () -> insertTemplate("****", 2));
        addSlashMenuItem(slashMenu, "*斜体*", () -> insertTemplate("**", 1));
        addSlashMenuItem(slashMenu, "`代码`", () -> insertTemplate("``", 1));
        addSlashMenuItem(slashMenu, "[链接](url)", () -> insertTemplate("[]()", 1));
        
        slashMenu.addSeparator();
        
        // 文本绘图（Mermaid）
        addSlashMenuItem(slashMenu, "📊 流程图", () -> insertTemplate(
            "```mermaid\n" +
            "graph TD\n" +
            "    A[开始] --> B{判断条件}\n" +
            "    B -->|是| C[执行操作1]\n" +
            "    B -->|否| D[执行操作2]\n" +
            "    C --> E[结束]\n" +
            "    D --> E\n" +
            "```", 26));
        
        addSlashMenuItem(slashMenu, "⏱️ 时序图", () -> insertTemplate(
            "```mermaid\n" +
            "sequenceDiagram\n" +
            "    participant 用户\n" +
            "    participant 系统\n" +
            "    用户->>系统: 发送请求\n" +
            "    系统->>系统: 处理请求\n" +
            "    系统-->>用户: 返回结果\n" +
            "```", 26));
        
        addSlashMenuItem(slashMenu, "📅 甘特图", () -> insertTemplate(
            "```mermaid\n" +
            "gantt\n" +
            "    title 项目进度\n" +
            "    dateFormat YYYY-MM-DD\n" +
            "    section 阶段1\n" +
            "    任务1           :a1, 2024-01-01, 30d\n" +
            "    任务2           :after a1, 20d\n" +
            "    section 阶段2\n" +
            "    任务3           :2024-02-01, 12d\n" +
            "```", 26));
        
        addSlashMenuItem(slashMenu, "🥧 饼图", () -> insertTemplate(
            "```mermaid\n" +
            "pie title 数据分布\n" +
            "    \"类别A\" : 45\n" +
            "    \"类别B\" : 30\n" +
            "    \"类别C\" : 25\n" +
            "```", 26));
        
        addSlashMenuItem(slashMenu, "🌳 思维导图", () -> insertTemplate(
            "```mermaid\n" +
            "mindmap\n" +
            "  root((中心主题))\n" +
            "    分支1\n" +
            "      子分支1.1\n" +
            "      子分支1.2\n" +
            "    分支2\n" +
            "      子分支2.1\n" +
            "      子分支2.2\n" +
            "```", 26));
        
        addSlashMenuItem(slashMenu, "📈 类图", () -> insertTemplate(
            "```mermaid\n" +
            "classDiagram\n" +
            "    class Animal {\n" +
            "        +String name\n" +
            "        +int age\n" +
            "        +eat()\n" +
            "        +sleep()\n" +
            "    }\n" +
            "    class Dog {\n" +
            "        +bark()\n" +
            "    }\n" +
            "    Animal <|-- Dog\n" +
            "```", 26));
        
        // 显示菜单
        try {
            Point p = bodyArea.modelToView2D(bodyArea.getCaretPosition()).getBounds().getLocation();
            SwingUtilities.convertPointToScreen(p, bodyArea);
            SwingUtilities.convertPointFromScreen(p, bodyArea);
            slashMenu.show(bodyArea, p.x, p.y + 20);
        } catch (Exception e) {
            slashMenu.show(bodyArea, 100, 100);
        }
    }
    
    /**
     * 添加快捷命令菜单项
     */
    private void addSlashMenuItem(JPopupMenu menu, String label, Runnable action) {
        JMenuItem item = new JMenuItem(label);
        item.addActionListener(e -> {
            action.run();
            menu.setVisible(false);
        });
        menu.add(item);
    }
    
    /**
     * 插入模板文本
     * @param template 模板文本
     * @param cursorOffset 插入后光标相对于起始位置的偏移量
     */
    private void insertTemplate(String template, int cursorOffset) {
        try {
            int pos = bodyArea.getCaretPosition();
            bodyArea.insert(template, pos);
            // 将光标移到合适位置
            bodyArea.setCaretPosition(pos + cursorOffset);
            bodyArea.requestFocus();
        } catch (Exception ignored) {}
    }
    
    /**
     * 初始化页内搜索面板
     */
    private void initSearchPanel() {
        searchPanel = new JPanel(new BorderLayout(8, 0));
        searchPanel.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(1, 0, 0, 0, UIColors.BORDER_LIGHT),
            BorderFactory.createEmptyBorder(8, 10, 8, 10)
        ));
        searchPanel.setBackground(UIColors.BG_PANEL);
        
        JLabel searchLabel = new JLabel("查找:");
        searchLabel.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 13));
        searchLabel.setForeground(UIColors.TEXT_PRIMARY);
        searchField = UIComponents.createTextField(20);
        searchResultLabel = UIComponents.createBadgeLabel("");
        
        JButton prevBtn = UIComponents.createCompactButton("↑");
        JButton nextBtn = UIComponents.createCompactButton("↓");
        JButton closeBtn = UIComponents.createCloseButton();
        
        prevBtn.addActionListener(e -> findPrevious());
        nextBtn.addActionListener(e -> findNext());
        closeBtn.addActionListener(e -> toggleSearchPanel());
        
        // 搜索框输入时实时搜索
        searchField.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e) { performSearch(); }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { performSearch(); }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { performSearch(); }
        });
        
        // 搜索框回车时查找下一个
        searchField.addActionListener(e -> findNext());
        
        // ESC 关闭搜索面板
        searchField.getInputMap(JComponent.WHEN_FOCUSED).put(
            KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), "closeSearch");
        searchField.getActionMap().put("closeSearch", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { toggleSearchPanel(); }
        });
        
        JPanel leftPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        leftPanel.setOpaque(false);
        leftPanel.add(searchLabel);
        leftPanel.add(searchField);
        leftPanel.add(prevBtn);
        leftPanel.add(nextBtn);
        leftPanel.add(searchResultLabel);
        
        searchPanel.add(leftPanel, BorderLayout.WEST);
        searchPanel.add(closeBtn, BorderLayout.EAST);
        
        searchPanel.setVisible(false); // 默认隐藏
    }
    
    /**
     * 切换搜索面板的显示/隐藏
     */
    private void toggleSearchPanel() {
        if (searchPanel.isVisible()) {
            // 隐藏搜索面板
            searchPanel.setVisible(false);
            getContentPane().remove(searchPanel);
            clearSearchHighlights();
            bodyArea.requestFocusInWindow();
            getContentPane().revalidate();
            getContentPane().repaint();
        } else {
            // 显示搜索面板
            // 将搜索面板添加到顶部,无论是否在预览模式
            getContentPane().add(searchPanel, BorderLayout.NORTH);
            searchPanel.setVisible(true);
            searchField.requestFocusInWindow();
            searchField.selectAll();
            getContentPane().revalidate();
            getContentPane().repaint();
        }
    }
    
    /**
     * 执行搜索
     */
    private void performSearch() {
        String keyword = searchField.getText();
        clearSearchHighlights();
        searchMatchPositions.clear();
        currentSearchIndex = -1;
        
        if (keyword.isEmpty()) {
            searchResultLabel.setText("");
            return;
        }
        
        String text = bodyArea.getText().toLowerCase();
        String searchText = keyword.toLowerCase();
        int pos = 0;
        
        while ((pos = text.indexOf(searchText, pos)) >= 0) {
            searchMatchPositions.add(pos);
            try {
                Object tag = bodyArea.getHighlighter().addHighlight(
                    pos, pos + keyword.length(), searchHighlightPainter);
                searchHighlightTags.add(tag);
            } catch (Exception e) {
                e.printStackTrace();
            }
            pos += searchText.length();
        }
        
        if (searchMatchPositions.isEmpty()) {
            searchResultLabel.setText("未找到");
        } else {
            currentSearchIndex = 0;
            highlightCurrentMatch();
            searchResultLabel.setText("1/" + searchMatchPositions.size());
        }
    }
    
    /**
     * 查找下一个匹配项
     */
    private void findNext() {
        if (searchMatchPositions.isEmpty()) return;
        
        currentSearchIndex = (currentSearchIndex + 1) % searchMatchPositions.size();
        highlightCurrentMatch();
        searchResultLabel.setText((currentSearchIndex + 1) + "/" + searchMatchPositions.size());
    }
    
    /**
     * 查找上一个匹配项
     */
    private void findPrevious() {
        if (searchMatchPositions.isEmpty()) return;
        
        currentSearchIndex = (currentSearchIndex - 1 + searchMatchPositions.size()) % searchMatchPositions.size();
        highlightCurrentMatch();
        searchResultLabel.setText((currentSearchIndex + 1) + "/" + searchMatchPositions.size());
    }
    
    /**
     * 高亮显示当前匹配项
     */
    private void highlightCurrentMatch() {
        if (currentSearchIndex < 0 || currentSearchIndex >= searchMatchPositions.size()) return;
        
        // 钳制到当前文档长度：命中位置是在搜索那一刻记录的裸偏移，
        // 若文档此后被改短，setCaretPosition 会抛 IllegalArgumentException
        int pos = Math.max(0, Math.min(searchMatchPositions.get(currentSearchIndex),
                                       bodyArea.getDocument().getLength()));
        try {
            bodyArea.setCaretPosition(pos);
            bodyArea.scrollRectToVisible(bodyArea.modelToView2D(pos).getBounds());
        } catch (Exception e) {
            logger.debug("定位搜索命中位置失败: pos={}", pos, e);
        }
    }
    
    /**
     * 清除所有搜索高亮
     */
    private void clearSearchHighlights() {
        for (Object tag : searchHighlightTags) {
            bodyArea.getHighlighter().removeHighlight(tag);
        }
        searchHighlightTags.clear();
    }

    // ===== 批量替换功能 =====
    
    /**
     * 初始化批量替换面板
     */
    private void initReplacePanel() {
        replacePanel = new JPanel(new BorderLayout(8, 0));
        replacePanel.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(1, 0, 0, 0, UIColors.BORDER_LIGHT),
            BorderFactory.createEmptyBorder(10, 10, 10, 10)
        ));
        replacePanel.setBackground(UIColors.BG_PANEL);
        
        // 左侧面板：输入框和按钮
        JPanel leftPanel = new JPanel();
        leftPanel.setLayout(new BoxLayout(leftPanel, BoxLayout.Y_AXIS));
        leftPanel.setOpaque(false);
        
        // 第一行：查找
        JPanel findRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        findRow.setOpaque(false);
        JLabel findLabel = new JLabel("查找:");
        findLabel.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 13));
        findLabel.setForeground(UIColors.TEXT_PRIMARY);
        replaceFindField = UIComponents.createTextField(25);
        JButton findPrevBtn = UIComponents.createCompactButton("上一个");
        JButton findNextBtn = UIComponents.createCompactButton("下一个");
        
        findPrevBtn.addActionListener(e -> replaceFindPrevious());
        findNextBtn.addActionListener(e -> replaceFindNext());
        
        findRow.add(findLabel);
        findRow.add(replaceFindField);
        findRow.add(findPrevBtn);
        findRow.add(findNextBtn);
        
        // 第二行：替换
        JPanel replaceRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        replaceRow.setOpaque(false);
        JLabel replaceLabel = new JLabel("替换:");
        replaceLabel.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 13));
        replaceLabel.setForeground(UIColors.TEXT_PRIMARY);
        replaceWithField = UIComponents.createTextField(25);
        JButton replaceBtn = UIComponents.createPrimaryButton("替换");
        JButton replaceAllBtn = UIComponents.createPrimaryButton("全部替换");
        
        replaceBtn.addActionListener(e -> replaceCurrentMatch());
        replaceAllBtn.addActionListener(e -> replaceAllMatches());
        
        replaceRow.add(replaceLabel);
        replaceRow.add(replaceWithField);
        replaceRow.add(replaceBtn);
        replaceRow.add(replaceAllBtn);
        
        // 第三行：选项
        JPanel optionsRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 20, 4));
        optionsRow.setOpaque(false);
        replaceCaseSensitive = UIComponents.createCheckBox("区分大小写");
        replaceUseRegex = UIComponents.createCheckBox("正则表达式");
        replaceResultLabel = UIComponents.createBadgeLabel("");
        
        optionsRow.add(replaceCaseSensitive);
        optionsRow.add(replaceUseRegex);
        optionsRow.add(replaceResultLabel);
        
        leftPanel.add(findRow);
        leftPanel.add(replaceRow);
        leftPanel.add(optionsRow);
        
        // 右侧：关闭按钮
        JButton closeBtn = UIComponents.createCloseButton();
        closeBtn.addActionListener(e -> toggleReplacePanel());
        
        replacePanel.add(leftPanel, BorderLayout.CENTER);
        replacePanel.add(closeBtn, BorderLayout.EAST);
        
        // 查找框输入时实时搜索
        replaceFindField.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e) { performReplaceSearch(); }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { performReplaceSearch(); }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { performReplaceSearch(); }
        });
        
        // 查找框回车时查找下一个
        replaceFindField.addActionListener(e -> replaceFindNext());
        
        // 替换框回车时执行替换
        replaceWithField.addActionListener(e -> replaceCurrentMatch());
        
        // ESC 关闭替换面板
        replaceFindField.getInputMap(JComponent.WHEN_FOCUSED).put(
            KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), "closeReplace");
        replaceFindField.getActionMap().put("closeReplace", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { toggleReplacePanel(); }
        });
        
        replaceWithField.getInputMap(JComponent.WHEN_FOCUSED).put(
            KeyStroke.getKeyStroke(java.awt.event.KeyEvent.VK_ESCAPE, 0), "closeReplace");
        replaceWithField.getActionMap().put("closeReplace", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { toggleReplacePanel(); }
        });
        
        // 选项变化时重新搜索
        replaceCaseSensitive.addActionListener(e -> performReplaceSearch());
        replaceUseRegex.addActionListener(e -> performReplaceSearch());
        
        replacePanel.setVisible(false); // 默认隐藏
    }
    
    /**
     * 切换替换面板的显示/隐藏
     */
    private void toggleReplacePanel() {
        if (replacePanel.isVisible()) {
            // 隐藏替换面板
            replacePanel.setVisible(false);
            getContentPane().remove(replacePanel);
            clearReplaceHighlights();
            bodyArea.requestFocusInWindow();
            getContentPane().revalidate();
            getContentPane().repaint();
        } else {
            // 隐藏搜索面板（如果显示）
            if (searchPanel.isVisible()) {
                searchPanel.setVisible(false);
                getContentPane().remove(searchPanel);
                clearSearchHighlights();
            }
            
            // 显示替换面板
            getContentPane().add(replacePanel, BorderLayout.NORTH);
            replacePanel.setVisible(true);
            
            // 如果有选中的文本，自动填充到查找框
            String selectedText = bodyArea.getSelectedText();
            if (selectedText != null && !selectedText.isEmpty() && !selectedText.contains("\n")) {
                replaceFindField.setText(selectedText);
            }
            
            replaceFindField.requestFocusInWindow();
            replaceFindField.selectAll();
            getContentPane().revalidate();
            getContentPane().repaint();
        }
    }
    
    /**
     * 执行替换搜索
     */
    private void performReplaceSearch() {
        String keyword = replaceFindField.getText();
        clearReplaceHighlights();
        replaceMatchPositions.clear();
        replaceMatchLengths.clear();
        currentReplaceIndex = -1;
        
        if (keyword.isEmpty()) {
            replaceResultLabel.setText("");
            return;
        }
        
        try {
            if (replaceUseRegex.isSelected()) {
                // 正则表达式搜索
                java.util.regex.Pattern pattern;
                if (replaceCaseSensitive.isSelected()) {
                    pattern = java.util.regex.Pattern.compile(keyword);
                } else {
                    pattern = java.util.regex.Pattern.compile(keyword, java.util.regex.Pattern.CASE_INSENSITIVE);
                }
                java.util.regex.Matcher matcher = pattern.matcher(bodyArea.getText());
                
                while (matcher.find()) {
                    int start = matcher.start();
                    int end = matcher.end();
                    replaceMatchPositions.add(start);
                    replaceMatchLengths.add(end - start);
                    
                    Object tag = bodyArea.getHighlighter().addHighlight(
                        start, end, searchHighlightPainter);
                    replaceHighlightTags.add(tag);
                }
            } else {
                // 普通文本搜索
                String text = bodyArea.getText();
                String searchText = keyword;
                
                if (!replaceCaseSensitive.isSelected()) {
                    text = text.toLowerCase();
                    searchText = searchText.toLowerCase();
                }
                
                int pos = 0;
                while ((pos = text.indexOf(searchText, pos)) >= 0) {
                    replaceMatchPositions.add(pos);
                    replaceMatchLengths.add(keyword.length());
                    
                    Object tag = bodyArea.getHighlighter().addHighlight(
                        pos, pos + keyword.length(), searchHighlightPainter);
                    replaceHighlightTags.add(tag);
                    
                    pos += searchText.length();
                }
            }
            
            if (replaceMatchPositions.isEmpty()) {
                replaceResultLabel.setText("未找到");
            } else {
                currentReplaceIndex = 0;
                highlightCurrentReplaceMatch();
                replaceResultLabel.setText((currentReplaceIndex + 1) + "/" + replaceMatchPositions.size());
            }
        } catch (Exception e) {
            replaceResultLabel.setText("搜索错误: " + e.getMessage());
            e.printStackTrace();
        }
    }
    
    /**
     * 查找下一个匹配项
     */
    private void replaceFindNext() {
        if (replaceMatchPositions.isEmpty()) return;
        
        currentReplaceIndex = (currentReplaceIndex + 1) % replaceMatchPositions.size();
        highlightCurrentReplaceMatch();
        replaceResultLabel.setText((currentReplaceIndex + 1) + "/" + replaceMatchPositions.size());
    }
    
    /**
     * 查找上一个匹配项
     */
    private void replaceFindPrevious() {
        if (replaceMatchPositions.isEmpty()) return;
        
        currentReplaceIndex = (currentReplaceIndex - 1 + replaceMatchPositions.size()) % replaceMatchPositions.size();
        highlightCurrentReplaceMatch();
        replaceResultLabel.setText((currentReplaceIndex + 1) + "/" + replaceMatchPositions.size());
    }
    
    /**
     * 高亮显示当前替换匹配项
     */
    private void highlightCurrentReplaceMatch() {
        if (currentReplaceIndex < 0 || currentReplaceIndex >= replaceMatchPositions.size()) return;
        
        int pos = replaceMatchPositions.get(currentReplaceIndex);
        int length = replaceMatchLengths.get(currentReplaceIndex);
        
        bodyArea.setSelectionStart(pos);
        bodyArea.setSelectionEnd(pos + length);
        bodyArea.setCaretPosition(pos + length);
        
        try {
            bodyArea.scrollRectToVisible(bodyArea.modelToView2D(pos).getBounds());
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
    
    /**
     * 替换当前匹配项
     */
    private void replaceCurrentMatch() {
        if (replaceMatchPositions.isEmpty() || currentReplaceIndex < 0 || currentReplaceIndex >= replaceMatchPositions.size()) {
            return;
        }
        
        String replaceText = replaceWithField.getText();
        int pos = replaceMatchPositions.get(currentReplaceIndex);
        int length = replaceMatchLengths.get(currentReplaceIndex);
        
        try {
            // 执行替换
            bodyArea.replaceRange(replaceText, pos, pos + length);
            
            // 重新搜索（替换后位置会变化）
            performReplaceSearch();
            
            // 如果还有匹配项，移到下一个
            if (!replaceMatchPositions.isEmpty()) {
                if (currentReplaceIndex >= replaceMatchPositions.size()) {
                    currentReplaceIndex = replaceMatchPositions.size() - 1;
                }
                highlightCurrentReplaceMatch();
                replaceResultLabel.setText((currentReplaceIndex + 1) + "/" + replaceMatchPositions.size());
            }
        } catch (Exception e) {
            replaceResultLabel.setText("替换错误: " + e.getMessage());
            e.printStackTrace();
        }
    }
    
    /**
     * 批量替换所有匹配项
     */
    private void replaceAllMatches() {
        if (replaceMatchPositions.isEmpty()) {
            return;
        }
        
        String keyword = replaceFindField.getText();
        String replaceText = replaceWithField.getText();
        
        if (keyword.isEmpty()) {
            return;
        }
        
        // 确认对话框
        int count = replaceMatchPositions.size();
        int confirm = JOptionPane.showConfirmDialog(
            this,
            "确定要替换全部 " + count + " 处匹配项吗？",
            "确认批量替换",
            JOptionPane.YES_NO_OPTION,
            JOptionPane.QUESTION_MESSAGE
        );
        
        if (confirm != JOptionPane.YES_OPTION) {
            return;
        }
        
        try {
            String text = bodyArea.getText();
            String newText;
            
            if (replaceUseRegex.isSelected()) {
                // 正则表达式替换
                java.util.regex.Pattern pattern;
                if (replaceCaseSensitive.isSelected()) {
                    pattern = java.util.regex.Pattern.compile(keyword);
                } else {
                    pattern = java.util.regex.Pattern.compile(keyword, java.util.regex.Pattern.CASE_INSENSITIVE);
                }
                newText = pattern.matcher(text).replaceAll(replaceText);
            } else {
                // 普通文本替换
                if (replaceCaseSensitive.isSelected()) {
                    newText = text.replace(keyword, replaceText);
                } else {
                    // 不区分大小写的替换
                    newText = text.replaceAll("(?i)" + java.util.regex.Pattern.quote(keyword), 
                        java.util.regex.Matcher.quoteReplacement(replaceText));
                }
            }
            
            bodyArea.setText(newText);
            
            // 显示结果
            replaceResultLabel.setText("已替换 " + count + " 处");
            
            // 重新搜索以更新状态
            performReplaceSearch();
            
        } catch (Exception e) {
            replaceResultLabel.setText("批量替换错误: " + e.getMessage());
            JOptionPane.showMessageDialog(
                this,
                "批量替换时发生错误: " + e.getMessage(),
                "错误",
                JOptionPane.ERROR_MESSAGE
            );
            e.printStackTrace();
        }
    }
    
    /**
     * 清除所有替换高亮
     */
    private void clearReplaceHighlights() {
        for (Object tag : replaceHighlightTags) {
            bodyArea.getHighlighter().removeHighlight(tag);
        }
        replaceHighlightTags.clear();
    }

    // ===== 选区悬浮工具条 =====
    private void initSelectionToolbar(){
        if (selectionToolbarInitialized) return;
        selectionToolbar = new JPopupMenu();
        // 美化边框：使用圆角和阴影效果
        selectionToolbar.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(UIColors.BORDER_LIGHT, 1),
            BorderFactory.createEmptyBorder(4, 4, 4, 4)
        ));
        selectionToolbar.setBackground(UIColors.BG_PRIMARY);
        // 关键：工具条不抢焦点，避免打断 Shift+方向键的连续选择
        selectionToolbar.setFocusable(false);

        addSelItem(selectionToolbar, "复制", () -> bodyArea.copy());
        selectionToolbar.addSeparator();
        addSelItem(selectionToolbar, "加粗", () -> wrapSelection("**", "**"));
        addSelItem(selectionToolbar, "斜体", () -> wrapSelection("*", "*"));
        addSelItem(selectionToolbar, "删除线", () -> wrapSelection("~~", "~~"));
        selectionToolbar.addSeparator();
        addSelItem(selectionToolbar, "H1", () -> prefixLineSelection("# "));
        addSelItem(selectionToolbar, "H2", () -> prefixLineSelection("## "));
        addSelItem(selectionToolbar, "H3", () -> prefixLineSelection("### "));
        selectionToolbar.addSeparator();
        addSelItem(selectionToolbar, "无序列表", () -> prefixLineSelection("- "));
        addSelItem(selectionToolbar, "有序列表", () -> prefixLineSelection("1. "));
        selectionToolbar.addSeparator();
        addSelItem(selectionToolbar, "行内代码", () -> wrapSelection("`", "`"));
        addSelItem(selectionToolbar, "代码块", () -> wrapSelection("```\n", "\n```"));
        selectionToolbar.addSeparator();
        addSelItem(selectionToolbar, "链接", () -> wrapSelection("[", "](url)"));
        addSelItem(selectionToolbar, "图片", () -> wrapSelection("![", "](url)"));
        selectionToolbar.addSeparator();
        // 颜色预设
        addSelItem(selectionToolbar, "红字", () -> wrapSelection("<span style=\"color:#e53935\">", "</span>"));
        addSelItem(selectionToolbar, "黄底", () -> wrapSelection("<span style=\"background:yellow\">", "</span>"));
        addSelItem(selectionToolbar, "蓝字", () -> wrapSelection("<span style=\"color:#1890ff\">", "</span>"));

        selectionToolbar.addSeparator();
        // 不按层级隐藏：提炼层笔记里点它要给出「为什么这里不能提炼」，藏起来等于点了没反应
        addSelItem(selectionToolbar, "提炼为知识…", this::distillSelection);

        selectionToolbarInitialized = true;
    }

    private void addSelItem(JPopupMenu menu, String text, Runnable action){
        JMenuItem item = new JMenuItem(text);
        item.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 13));
        item.setForeground(UIColors.TEXT_PRIMARY);
        item.setBorder(BorderFactory.createEmptyBorder(4, 12, 4, 12));
        item.setOpaque(true);
        item.setBackground(UIColors.BG_PRIMARY);
        // 添加悬停效果
        item.addMouseListener(new java.awt.event.MouseAdapter() {
            @Override
            public void mouseEntered(java.awt.event.MouseEvent e) {
                item.setBackground(UIColors.BG_HOVER);
            }
            @Override
            public void mouseExited(java.awt.event.MouseEvent e) {
                item.setBackground(UIColors.BG_PRIMARY);
            }
        });
        item.addActionListener(e -> { action.run(); bodyArea.requestFocusInWindow(); });
        menu.add(item);
    }

    // ===== 提炼：原始层日志 → 目标笔记的新块 =====
    private static final String RESERVED_ALL_KEY = "all";

    /**
     * 把日志里选中的一段提炼成目标笔记中的新块。
     *
     * 顺序有讲究：先落盘编辑区（来源块 ID 必须已经在文件里），再定位块、弹框选目标，
     * 最后写入新块并回链。新块自带 ID 行且写了 src=，落盘时补 ID 的那一遍不会换掉它。
     */
    private void distillSelection() {
        if (current == null) {
            return;
        }
        if (!NoteDto.LAYER_RAW.equals(NoteDto.normalizeLayer(current.layer))) {
            JOptionPane.showMessageDialog(this,
                    "「提炼为知识」从原始层笔记出发（日志、工作记录）。\n这篇属于提炼层，直接写正文即可。",
                    "提炼为知识", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        // 新块的 src 指向选中的块：这个块 ID 必须先落盘，否则提炼出来的是悬空引用
        if (isEditorDirty() && !saveUnified(true)) {
            return;
        }
        int selStart = bodyArea.getSelectionStart();
        int selEnd = bodyArea.getSelectionEnd();
        String selection = selStart < selEnd ? bodyArea.getSelectedText() : null;
        if (selection == null || selection.isBlank()) {
            JOptionPane.showMessageDialog(this, "先选中要提炼的文字，再点「提炼为知识…」。",
                    "提炼为知识", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        String text = bodyArea.getText();
        int bodyStart = text.indexOf('\n') + 1;
        if (bodyStart <= 0 || selStart < bodyStart) {
            JOptionPane.showMessageDialog(this, "首行是快捷命令，提炼要选中正文里的内容。",
                    "提炼为知识", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        int bodyLine = 1;
        for (int i = bodyStart; i < selStart; i++) {
            if (text.charAt(i) == '\n') {
                bodyLine++;
            }
        }
        var sourceOpt = DistillWorkflow.blockAt(current, bodyLine);
        if (sourceOpt.isEmpty()) {
            JOptionPane.showMessageDialog(this, "选中的位置不在任何知识块里，无法确定来源块。",
                    "提炼为知识", JOptionPane.WARNING_MESSAGE);
            return;
        }
        KnowledgeBlock source = sourceOpt.get();

        List<String> targetKeys = new ArrayList<>();
        for (NoteDto n : repository.findAllMetadata()) {
            if (n.key == null || n.key.isBlank() || n.encrypted) {
                continue;
            }
            // 提炼的终点是提炼层；落到另一篇原始日志里会被整篇合并，新块 ID 也成不了独立块
            if (!NoteDto.LAYER_CURATED.equals(NoteDto.normalizeLayer(n.layer))) {
                continue;
            }
            if (RESERVED_ALL_KEY.equals(n.key) || n.key.equals(current.key)) {
                continue;
            }
            targetKeys.add(n.key);
        }
        KbDistillDialog.Target target = KbDistillDialog.prompt(this, source, selection, targetKeys);
        if (target == null) {
            return;
        }
        NoteDto dest = noteService.loadByKey(target.noteKey());
        if (dest == null) {
            JOptionPane.showMessageDialog(this, "目标笔记不存在：" + target.noteKey(),
                    "提炼为知识", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (dest.deleted || dest.key.equals(current.key)) {
            JOptionPane.showMessageDialog(this, "不能提炼回这篇日志本身，请选另一篇笔记。",
                    "提炼为知识", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (dest.encrypted) {
            JOptionPane.showMessageDialog(this, "目标笔记是私密笔记，正文需要解锁才能追加内容。",
                    "提炼为知识", JOptionPane.WARNING_MESSAGE);
            return;
        }
        if (!NoteDto.LAYER_CURATED.equals(NoteDto.normalizeLayer(dest.layer))) {
            JOptionPane.showMessageDialog(this, "目标笔记属于原始层，提炼要落到提炼层笔记。\n"
                            + "可在状态栏分类面板里改这篇笔记的 layer。",
                    "提炼为知识", JOptionPane.WARNING_MESSAGE);
            return;
        }

        boolean sourceHasId = BlockIdCodec.isValidId(source.id())
                && BlockAttributes.hasIdLine(current.bodyMd, source.id());
        String newId = freshBlockId(dest);
        Map<String, String> attrs = new LinkedHashMap<>();
        if (sourceHasId) {
            attrs.put(BlockIdCodec.ATTR_SOURCES, source.id());
        }
        String idLine = BlockIdCodec.format(new BlockIdCodec.IdLine(newId, attrs));
        String section = DistillWorkflow.render(target.title(), selection, idLine, DistillWorkflow.template());
        String trimmed = dest.bodyMd == null ? "" : dest.bodyMd.stripTrailing();
        dest.bodyMd = (trimmed.isEmpty() ? "" : trimmed + "\n\n") + section.strip() + "\n";
        dest.updatedAt = System.currentTimeMillis();
        try {
            noteService.save(dest);
        } catch (RuntimeException e) {
            logger.error("[提炼] 写入目标笔记失败: key={}", dest.key, e);
            JOptionPane.showMessageDialog(this, "写入目标笔记失败：" + e.getMessage(),
                    "提炼为知识", JOptionPane.ERROR_MESSAGE);
            return;
        }

        boolean linked = false;
        if (sourceHasId && AppConfig.getInstance().getBoolean(ConfigKeys.KB_DISTILL_BACKLINK)) {
            String next = BlockAttributes.withBacklink(current.bodyMd, source.id(), newId);
            if (!next.equals(current.bodyMd)) {
                current.bodyMd = next;
                current.updatedAt = System.currentTimeMillis();
                try {
                    noteService.save(current);
                    linked = true;
                } catch (RuntimeException e) {
                    logger.warn("[提炼] 回链写入失败: key={} - {}", current.key, e.getMessage());
                }
            }
        }

        refreshKbTree();
        if (linked) {
            loadNote(current); // 回链改的是原块 ID 行，重载编辑区才看得到
        }
        statusLeft.setText("已提炼到 " + dest.key + " · " + newId
                + (linked ? "（原块已加回链）" : sourceHasId ? "" : "（原块还没有块 ID，未写 src/回链）"));
        logger.info("[提炼] {} 块 {} → {} 新块 {} src={} 回链={}",
                current.key, source.id(), dest.key, newId, sourceHasId, linked);
    }

    /** 新块 ID：避开目标笔记已有的和全局块目录占用的，落盘补 ID 的那一遍才不会把它换掉。 */
    private String freshBlockId(NoteDto target) {
        Set<String> used = new HashSet<>();
        for (KnowledgeBlock b : noteService.blockRepository().listBlocks(target.key)) {
            used.add(b.id());
        }
        return BlockIdGenerator.next(id -> used.contains(id)
                || noteService.blockRepository().isIdTakenByOtherNote(id, target.key));
    }

    private void toggleSelectionToolbar(){
        if (!selectionToolbarInitialized) initSelectionToolbar();
        if (selectionToolbar.isVisible()) selectionToolbar.setVisible(false);
        else showSelectionToolbarAtSelection();
    }

    private void showSelectionToolbarAtSelection(){
        try{
            int pos = Math.max(0, Math.min(bodyArea.getSelectionEnd(), bodyArea.getDocument().getLength()));
            Rectangle r = bodyArea.modelToView(pos);
            if (r == null) return;
            int x = r.x + 4;
            int y = r.y + r.height + 2;
            selectionToolbar.show(bodyArea, x, y);
            // 关键：展示后把焦点立即还给编辑器，保证后续 Shift+方向键可继续扩展选区
            javax.swing.SwingUtilities.invokeLater(() -> bodyArea.requestFocusInWindow());
        }catch(Exception ignored){}
    }

    private void wrapSelection(String left, String right){
        try{
            int start = bodyArea.getSelectionStart();
            int end = bodyArea.getSelectionEnd();
            if (start == end) return;
            String sel = bodyArea.getSelectedText();
            bodyArea.replaceRange(left + sel + right, start, end);
            bodyArea.select(start + left.length(), start + left.length() + sel.length());
        }catch(Exception ignored){}
    }
    
    /**
     * 将选中文本包裹为代码块
     * 单行：使用行内代码 `code`
     * 多行：使用代码块 ```\ncode\n```
     */
    private void wrapCodeBlock(){
        try{
            int start = bodyArea.getSelectionStart();
            int end = bodyArea.getSelectionEnd();
            if (start == end) return; // 没有选中内容
            
            String selected = bodyArea.getSelectedText();
            
            // 判断是单行还是多行
            if (selected.contains("\n")) {
                // 多行：使用代码块 ```
                String wrapped = "```\n" + selected + "\n```";
                bodyArea.replaceRange(wrapped, start, end);
                // 保持选中代码内容（不包括```标记）
                bodyArea.select(start + 4, start + 4 + selected.length());
            } else {
                // 单行：使用行内代码 `
                String wrapped = "`" + selected + "`";
                bodyArea.replaceRange(wrapped, start, end);
                // 保持选中代码内容（不包括反引号）
                bodyArea.select(start + 1, start + 1 + selected.length());
            }
        }catch(Exception ignored){}
    }

    private void prefixLineSelection(String prefix){
        try{
            int start = bodyArea.getSelectionStart();
            int end = bodyArea.getSelectionEnd();
            int lineStart = bodyArea.getText().lastIndexOf('\n', Math.max(0, start-1)) + 1;
            int lineEnd = bodyArea.getText().indexOf('\n', end);
            if (lineEnd < 0) lineEnd = bodyArea.getText().length();
            String before = bodyArea.getText().substring(0, lineStart);
            String lines = bodyArea.getText().substring(lineStart, lineEnd);
            String after = bodyArea.getText().substring(lineEnd);
            String[] arr = lines.split("\n", -1);
            StringBuilder sb = new StringBuilder();
            for (int i=0;i<arr.length;i++){
                String l = arr[i];
                // 去掉已有的 # 前缀再加，避免重复
                String t = l.replaceFirst("^#{1,6}\\s+", "");
                sb.append(prefix).append(t);
                if (i < arr.length-1) sb.append('\n');
            }
            bodyArea.setText(before + sb.toString() + after);
            bodyArea.select(lineStart, lineStart + sb.length());
        }catch(Exception ignored){}
    }

    // ===== 列表缩进/续项 =====
    private static final String INDENT = "  "; // 每层两个空格

    private boolean isListLine(String s){
        // 支持："- ", "+ ", "* ", "1. ", 以及后续带内容的情形
        return s.matches("^\\s{0,100}(([-+*])|(\\d+\\.))(?:\\s*$|\\s+.*$)");
    }

    private void indentSelection(boolean indent){
        try{
            int start = bodyArea.getSelectionStart();
            int end = bodyArea.getSelectionEnd();
            int lineStart = bodyArea.getText().lastIndexOf('\n', Math.max(0, start-1)) + 1;
            int lineEnd = bodyArea.getText().indexOf('\n', end);
            if (lineEnd < 0) lineEnd = bodyArea.getText().length();
            String before = bodyArea.getText().substring(0, lineStart);
            String lines = bodyArea.getText().substring(lineStart, lineEnd);
            String after = bodyArea.getText().substring(lineEnd);

            String[] arr = lines.split("\n", -1);
            StringBuilder sb = new StringBuilder();
            int deltaFirst = 0; // 第一行光标偏移
            int deltaTotal = 0; // 全部选区长度变化
            boolean hasListLine = false;
            for (int i=0;i<arr.length;i++){
                String l = arr[i];
                if (isListLine(l)){
                    hasListLine = true;
                    if (indent) {
                        l = INDENT + l;
                        deltaTotal += INDENT.length();
                        if (i==0) deltaFirst += INDENT.length();
                    } else {
                        if (l.startsWith(INDENT)) {
                            l = l.substring(INDENT.length());
                            deltaTotal -= INDENT.length();
                            if (i==0) deltaFirst -= INDENT.length();
                        } else {
                            int beforeLen = l.length();
                            l = l.replaceFirst("^\\s{1,2}", "");
                            int removed = beforeLen - l.length();
                            deltaTotal -= removed;
                            if (i==0) deltaFirst -= removed;
                        }
                    }
                }
                sb.append(l);
                if (i < arr.length-1) sb.append('\n');
            }
            if (!hasListLine){
                // 非列表行：保持默认体验，Tab 插入制表符（Shift+Tab 不做任何事）
                if (indent){
                    bodyArea.replaceSelection("\t");
                } // outdent on non-list lines: 忽略，避免破坏普通文本
                return;
            }
            bodyArea.replaceRange(sb.toString(), lineStart, lineEnd);
            if (start != end) {
                bodyArea.select(lineStart, lineStart + sb.length());
            } else {
                bodyArea.setCaretPosition(start + deltaFirst);
            }
        }catch(Exception ignored){}
    }

    private void continueListWithEnter(){
        try{
            int caret = bodyArea.getCaretPosition();
            int lineStart = bodyArea.getText().lastIndexOf('\n', Math.max(0, caret-1)) + 1;
            int lineEnd = bodyArea.getText().indexOf('\n', caret);
            if (lineEnd < 0) lineEnd = bodyArea.getText().length();
            String line = bodyArea.getText().substring(lineStart, lineEnd);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\s*)([-+*]|(\\d+)\\.)\\s*$").matcher(line);
            // 若当前行只有标记与空格，回车则删除标记并换行（退出列表）
            if (m.find()){
                String indent = m.group(1)==null?"":m.group(1);
                bodyArea.replaceRange("\n", lineStart, lineEnd);
                bodyArea.setCaretPosition(lineStart + 1);
                return;
            }
            // 正常续项：复制前导空白与标记
            m = java.util.regex.Pattern.compile("^(\\s*)([-+*]|(\\d+)\\.)\\s+.*$").matcher(line);
            if (m.find()){
                String indent = m.group(1)==null?"":m.group(1);
                String bullet = m.group(2);
                String num = m.group(3);
                String next;
                if (num != null){
                    int n = Integer.parseInt(num);
                    next = indent + (n+1) + ". ";
                } else {
                    next = indent + bullet + " ";
                }
                // 避免触发任何弹出菜单：仅插入文本并恢复焦点
                bodyArea.replaceSelection("\n" + next);
                bodyArea.requestFocusInWindow();
            } else {
                // 非列表行，执行默认换行
                bodyArea.replaceSelection("\n");
                bodyArea.requestFocusInWindow();
            }
        }catch(Exception ignored){}
    }

    // ===== 粘贴处理 =====
    private void installPasteHandlers(JRootPane root){
        // Ctrl+V：拦截并弹出选择（在 bodyArea 上绑定以覆盖默认粘贴）
        KeyStroke ksPaste = KeyStroke.getKeyStroke('V', java.awt.event.InputEvent.CTRL_DOWN_MASK);
        bodyArea.getInputMap(JComponent.WHEN_FOCUSED).put(ksPaste, "pasteWithChoice");
        bodyArea.getActionMap().put("pasteWithChoice", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){ doPasteWithChoice(false); }
        });
        // Ctrl+Shift+V：直接纯文本（同样绑定在 bodyArea）
        KeyStroke ksPastePlain = KeyStroke.getKeyStroke('V', java.awt.event.InputEvent.CTRL_DOWN_MASK | java.awt.event.InputEvent.SHIFT_DOWN_MASK);
        bodyArea.getInputMap(JComponent.WHEN_FOCUSED).put(ksPastePlain, "pastePlain");
        bodyArea.getActionMap().put("pastePlain", new AbstractAction(){
            @Override public void actionPerformed(ActionEvent e){ doPasteWithChoice(true); }
        });
        // 同时设置 TransferHandler 作为兜底（支持鼠标粘贴）
        originalTransferHandler = bodyArea.getTransferHandler();
        bodyArea.setTransferHandler(new TransferHandler(){
            @Override public void exportToClipboard(JComponent c, java.awt.datatransfer.Clipboard clip, int action){
                if (originalTransferHandler != null) originalTransferHandler.exportToClipboard(c, clip, action);
                else super.exportToClipboard(c, clip, action);
            }
            @Override public int getSourceActions(JComponent c){
                if (originalTransferHandler != null) return originalTransferHandler.getSourceActions(c);
                return COPY_OR_MOVE;
            }
            @Override public boolean importData(JComponent comp, Transferable t){
                try{
                    String plain = t.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.stringFlavor)
                            ? (String) t.getTransferData(java.awt.datatransfer.DataFlavor.stringFlavor) : null;
                    String html = extractClipboardHtml(t);
                    if (html != null){
                        // 鼠标粘贴：与键盘一致，弹出选择
                        doPasteWithChoice(false);
                        return true;
                    } else if (plain != null){
                        bodyArea.replaceSelection(plain);
                        return true;
                    }
                }catch(Exception ignored){}
                return false;
            }
            @Override public boolean canImport(JComponent comp, java.awt.datatransfer.DataFlavor[] flavors){
                return true;
            }
        });
    }

    private void doPasteWithChoice(boolean forcePlain){
        try{
            // 首先尝试粘贴图片（截图或从文件管理器复制的图片）
            if (!forcePlain && tryPasteImage()) {
                return; // 已成功粘贴图片
            }
            
            java.awt.datatransfer.Clipboard cb = Toolkit.getDefaultToolkit().getSystemClipboard();
            Transferable t = cb.getContents(null);
            if (t == null){ bodyArea.paste(); return; }
            String html = extractClipboardHtml(t);
            String plain = t.isDataFlavorSupported(java.awt.datatransfer.DataFlavor.stringFlavor)
                    ? (String) t.getTransferData(java.awt.datatransfer.DataFlavor.stringFlavor) : null;

            if (forcePlain || html == null){
                if (plain != null) bodyArea.replaceSelection(plain);
                else bodyArea.paste();
                return;
            }

            // 弹窗选择 - 支持键盘方向键导航
            String[] options = {"保留样式(转为Markdown)", "仅粘贴纯文本", "保留原始HTML(完整样式)", "取消"};
            int defaultIdx = 0; // 默认"保留样式(转为Markdown)"
            int opt = PasteOptionDialog.showOptionDialog(this, "检测到富文本，如何粘贴？", "粘贴选项",
                    options, defaultIdx);
            if (opt == 3 || opt == -1) return; // 取消
            if (opt == 1){ // 纯文本
                if (plain != null) bodyArea.replaceSelection(plain); else bodyArea.paste();
                return;
            }
            if (opt == 2){ // 原始HTML（保留完整样式）
                // 将 HTML 包裹为 <span style> 等内联内容不一定合理，这里直接降级为 Markdown 中的行内 HTML
                bodyArea.replaceSelection(html);
                return;
            }
            // 默认：HTML->Markdown
            doPasteFromHtml(html, true);
        }catch(Exception ex){ bodyArea.paste(); }
    }

    private boolean looksLikeMarkdown(String s){
        if (s == null) return false;
        String sample = s.length() > 4000 ? s.substring(0, 4000) : s;
        int nl = 0; for (int i=0;i<sample.length();i++){ if (sample.charAt(i)=='\n') nl++; }
        int score = 0;
        if (sample.contains("```")) score += 2;
        if (sample.matches("(?s).*(^|\n)#{1,6}\\s+.*")) score += 2;
        if (sample.matches("(?s).*(^|\n)(-|\\*|\\+)\\s+.*")) score += 1;
        if (sample.matches("(?s).*(^|\n)\\d+\\.\\s+.*")) score += 1;
        if (sample.contains("**") || sample.contains("_")) score += 1;
        if (sample.contains("|")) score += 1; // 可能是表格
        if (nl >= 2) score += 1; // 多行文本
        return score >= 3;
    }

    private boolean doPasteFromHtml(String html, boolean fromDialog){
        try{
            // HTML -> Markdown
            String md = FlexmarkHtmlConverter.builder().build().convert(html);
            // 简单规整：将 <img> 标签转换为 Markdown（html2md 已处理大多数情况）
            md = md.replaceAll("!\\[\\]\\((data:[^)]+)\\)", ""); // 丢弃 data URI 大图
            bodyArea.replaceSelection(md);
            return true;
        }catch(Exception ex){
            if (fromDialog){ JOptionPane.showMessageDialog(this, "转换失败，已退回纯文本", "提示", JOptionPane.WARNING_MESSAGE); }
            try{
                bodyArea.paste();
            }catch(Exception ignored){}
            return false;
        }
    }

    private static String readAll(Reader r) throws java.io.IOException{
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[4096];
        int n;
        while((n = r.read(buf)) != -1){ sb.append(buf, 0, n); }
        return sb.toString();
    }

    private String extractClipboardHtml(Transferable t){
        try{
            for (java.awt.datatransfer.DataFlavor f : t.getTransferDataFlavors()){
                String mime = f.getMimeType();
                if (mime == null) continue;
                String base = mime.split(";",2)[0].trim().toLowerCase();
                if (!"text/html".equals(base)) continue;
                Object data = t.getTransferData(f);
                if (data == null) continue;
                if (data instanceof String) return (String) data;
                if (data instanceof Reader) return readAll((Reader) data);
                if (data instanceof InputStream) return readAll(new InputStreamReader((InputStream) data, StandardCharsets.UTF_8));
                // 其它类型不支持，继续尝试下一个 flavor
            }
        }catch(Exception ignored){}
        return null;
    }

    // ==================== 图片粘贴功能 ====================

    /**
     * 设置图片粘贴处理器
     * 支持：截图粘贴、从文件管理器复制图片文件粘贴
     */
    private void setupImagePasteHandler() {
        // 保存原来的 TransferHandler，用于处理非图片粘贴
        final TransferHandler originalHandler = bodyArea.getTransferHandler();
        
        bodyArea.setTransferHandler(new TransferHandler() {
            @Override
            public boolean canImport(TransferSupport support) {
                // 支持图片和文件
                if (support.isDataFlavorSupported(DataFlavor.imageFlavor)) {
                    return true;
                }
                if (support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    return true;
                }
                // 其他类型交给原处理器
                return originalHandler != null && originalHandler.canImport(support);
            }

            @Override
            public boolean importData(TransferSupport support) {
                try {
                    Transferable t = support.getTransferable();
                    
                    // 尝试处理图片数据（截图）
                    if (t.isDataFlavorSupported(DataFlavor.imageFlavor)) {
                        BufferedImage image = (BufferedImage) t.getTransferData(DataFlavor.imageFlavor);
                        if (image != null) {
                            return handleImagePaste(image, "png");
                        }
                    }
                    
                    // 尝试处理文件列表（从文件管理器复制的图片）
                    if (t.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                        @SuppressWarnings("unchecked")
                        java.util.List<File> files = (java.util.List<File>) t.getTransferData(DataFlavor.javaFileListFlavor);
                        for (File file : files) {
                            if (isImageFile(file)) {
                                return handleImageFilePaste(file);
                            }
                        }
                    }
                } catch (Exception e) {
                    logger.error("[ImagePaste] 粘贴失败: {}", e.getMessage(), e);
                }
                
                // 非图片粘贴，交给原处理器
                return originalHandler != null && originalHandler.importData(support);
            }
        });
        
        // 注意：Ctrl+V 快捷键由 installPasteHandlers 处理
        // 图片粘贴逻辑已整合到 doPasteWithChoice 方法中
    }

    /**
     * 尝试从剪贴板粘贴图片
     * @return true 如果成功粘贴了图片，false 如果剪贴板中不是图片
     */
    private boolean tryPasteImage() {
        try {
            Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
            Transferable t = clipboard.getContents(null);
            
            if (t == null) return false;
            
            // 尝试获取图片数据（截图）
            if (t.isDataFlavorSupported(DataFlavor.imageFlavor)) {
                BufferedImage image = (BufferedImage) t.getTransferData(DataFlavor.imageFlavor);
                if (image != null) {
                    return handleImagePaste(image, "png");
                }
            }
            
            // 尝试获取文件列表（从文件管理器复制的图片）
            if (t.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                @SuppressWarnings("unchecked")
                java.util.List<File> files = (java.util.List<File>) t.getTransferData(DataFlavor.javaFileListFlavor);
                for (File file : files) {
                    if (isImageFile(file)) {
                        return handleImageFilePaste(file);
                    }
                }
            }
        } catch (Exception e) {
            logger.error("[ImagePaste] 检测剪贴板失败: {}", e.getMessage(), e);
        }
        return false;
    }

    /**
     * 处理图片数据粘贴（截图）
     */
    private boolean handleImagePaste(BufferedImage image, String format) {
        try {
            // 确保笔记已保存（需要 folderPath）
            if (current == null || current.folderPath == null || current.folderPath.isEmpty()) {
                // 先提示用户保存笔记
                int opt = JOptionPane.showConfirmDialog(this, 
                    "粘贴图片前需要先保存笔记。\n是否立即保存？", 
                    "保存笔记", JOptionPane.YES_NO_OPTION);
                if (opt != JOptionPane.YES_OPTION) {
                    return false;
                }
                saveUnified(true);
                // 保存后再次检查
                if (current == null || current.folderPath == null || current.folderPath.isEmpty()) {
                    JOptionPane.showMessageDialog(this, "保存失败，无法粘贴图片", "错误", JOptionPane.ERROR_MESSAGE);
                    return false;
                }
            }
            
            // 创建 assets 目录
            Path assetsDir = Paths.get(current.folderPath, "assets");
            if (!Files.exists(assetsDir)) {
                Files.createDirectories(assetsDir);
            }
            
            // 生成唯一文件名
            String fileName = "img_" + System.currentTimeMillis() + "." + format;
            Path imagePath = assetsDir.resolve(fileName);
            
            // 保存图片
            ImageIO.write(image, format, imagePath.toFile());
            logger.debug("[ImagePaste] 图片已保存: {}", imagePath);
            
            // 在光标位置插入 Markdown 图片引用
            String markdownRef = "![](assets/" + fileName + ")";
            bodyArea.replaceSelection(markdownRef);
            
            statusLeft.setText("已粘贴图片: " + fileName);
            return true;
            
        } catch (Exception e) {
            logger.error("[ImagePaste] 保存图片失败: {}", e.getMessage(), e);
            JOptionPane.showMessageDialog(this, "保存图片失败: " + e.getMessage(), "错误", JOptionPane.ERROR_MESSAGE);
            return false;
        }
    }

    /**
     * 处理图片文件粘贴（从文件管理器复制）
     */
    private boolean handleImageFilePaste(File sourceFile) {
        try {
            // 确保笔记已保存
            if (current == null || current.folderPath == null || current.folderPath.isEmpty()) {
                int opt = JOptionPane.showConfirmDialog(this, 
                    "粘贴图片前需要先保存笔记。\n是否立即保存？", 
                    "保存笔记", JOptionPane.YES_NO_OPTION);
                if (opt != JOptionPane.YES_OPTION) {
                    return false;
                }
                saveUnified(true);
                if (current == null || current.folderPath == null || current.folderPath.isEmpty()) {
                    JOptionPane.showMessageDialog(this, "保存失败，无法粘贴图片", "错误", JOptionPane.ERROR_MESSAGE);
                    return false;
                }
            }
            
            // 创建 assets 目录
            Path assetsDir = Paths.get(current.folderPath, "assets");
            if (!Files.exists(assetsDir)) {
                Files.createDirectories(assetsDir);
            }
            
            // 获取文件扩展名
            String originalName = sourceFile.getName();
            String ext = originalName.contains(".") ? 
                originalName.substring(originalName.lastIndexOf(".") + 1).toLowerCase() : "png";
            
            // 生成唯一文件名（保留原始文件名作为参考）
            String baseName = originalName.contains(".") ? 
                originalName.substring(0, originalName.lastIndexOf(".")) : originalName;
            // 清理文件名中的特殊字符
            baseName = baseName.replaceAll("[^a-zA-Z0-9_\\-]", "_");
            String fileName = baseName + "_" + System.currentTimeMillis() + "." + ext;
            Path targetPath = assetsDir.resolve(fileName);
            
            // 复制文件
            Files.copy(sourceFile.toPath(), targetPath, StandardCopyOption.REPLACE_EXISTING);
            logger.debug("[ImagePaste] 图片已复制: {}", targetPath);
            
            // 在光标位置插入 Markdown 图片引用
            String markdownRef = "![](assets/" + fileName + ")";
            bodyArea.replaceSelection(markdownRef);
            
            statusLeft.setText("已粘贴图片: " + fileName);
            return true;
            
        } catch (Exception e) {
            logger.error("[ImagePaste] 复制图片失败: {}", e.getMessage(), e);
            JOptionPane.showMessageDialog(this, "复制图片失败: " + e.getMessage(), "错误", JOptionPane.ERROR_MESSAGE);
            return false;
        }
    }

    /**
     * 判断文件是否为图片
     */
    private boolean isImageFile(File file) {
        if (file == null || !file.isFile()) return false;
        String name = file.getName().toLowerCase();
        return name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".jpeg") ||
               name.endsWith(".gif") || name.endsWith(".bmp") || name.endsWith(".webp");
    }

    /**
     * 获取当前笔记的文件夹路径
     * 用于预览时将相对路径转换为绝对路径
     */
    private String getCurrentNoteFolderPath() {
        if (current != null && current.folderPath != null && !current.folderPath.isEmpty()) {
            return current.folderPath;
        }
        return null;
    }

    /**
     * 将 HTML 中的相对图片路径转换为绝对路径
     * 这样 JEditorPane 才能正确加载本地图片
     */
    private String convertImagePathsToAbsolute(String html) {
        String folderPath = getCurrentNoteFolderPath();
        if (folderPath == null || html == null) {
            return html;
        }
        
        try {
            // 将 Windows 路径转换为 file:// URI 格式
            Path folder = Paths.get(folderPath);
            String fileUri = folder.toUri().toString();
            // 确保 URI 以 / 结尾
            if (!fileUri.endsWith("/")) {
                fileUri = fileUri + "/";
            }
            
            // 替换相对路径 src="assets/xxx" 为绝对路径
            // 匹配 <img src="assets/..."> 或 <img src='assets/...'>
            html = html.replaceAll(
                "(<img[^>]*\\ssrc=[\"'])assets/([^\"']+)([\"'][^>]*>)",
                "$1" + fileUri + "assets/$2$3"
            );
            
            // 也处理不带引号的情况（虽然不标准，但以防万一）
            html = html.replaceAll(
                "(<img[^>]*\\ssrc=)assets/([^\\s>]+)",
                "$1" + fileUri + "assets/$2"
            );
            
            logger.debug("[预览] 图片路径已转换，基础路径: {}", fileUri);
            
        } catch (Exception e) {
            logger.error("[预览] 图片路径转换失败: {}", e.getMessage(), e);
        }
        
        return html;
    }
    
    /**
     * 切换设置对话框（打开/关闭）
     */
    private void toggleSettings() {
        if (settingsDialog != null && settingsDialog.isVisible()) {
            // 设置对话框已打开，关闭它
            settingsDialog.dispose();
            settingsDialog = null;
        } else {
            // 设置对话框未打开，创建并显示
            settingsDialog = new SettingsDialog(this);
            
            // 添加窗口关闭监听器，关闭时清理引用
            settingsDialog.addWindowListener(new java.awt.event.WindowAdapter() {
                @Override
                public void windowClosed(java.awt.event.WindowEvent e) {
                    settingsDialog = null;
                }
            });
            
            settingsDialog.setVisible(true);
        }
    }
    
    /**
     * 绘制快捷键指南（编辑区为空时显示）- 简洁网格风格
     */
    private void drawShortcutGuide(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        
        int width = bodyArea.getWidth();
        int height = bodyArea.getHeight();
        
        // 获取快捷键数据
        java.util.List<ShortcutData.ShortcutCategory> categories = ShortcutData.getCategories();
        
        // 2x2网格布局
        int cols = 2;
        int rows = 2;
        int gapX = 120; // 水平间距
        int gapY = 90;  // 垂直间距
        
        int areaWidth = 350; // 固定区域宽度
        int areaHeight = 220; // 调整区域高度以更好居中
        
        // 计算整体宽度和高度，实现居中
        int totalWidth = areaWidth * cols + gapX;
        int totalHeight = areaHeight * rows + gapY * (rows - 1);
        
        int startX = (width - totalWidth) / 2;  // 水平居中
        int startY = (height - totalHeight) / 2 + 20; // 垂直居中，略微下移
        
        // 绘制4个分类区域
        for (int i = 0; i < Math.min(4, categories.size()); i++) {
            int col = i % 2;
            int row = i / 2;
            int x = startX + col * (areaWidth + gapX);
            int y = startY + row * (areaHeight + gapY);
            
            drawSimpleCategory(g2, x, y, areaWidth, categories.get(i));
        }
        
        g2.dispose();
    }
    
    /**
     * 绘制简洁风格的分类区域（无背景，仅分隔线）
     */
    private void drawSimpleCategory(Graphics2D g2, int x, int y, int width, 
                                    ShortcutData.ShortcutCategory category) {
        int currentY = y;
        
        // 分类标题文字 - 使用主题主色
        g2.setFont(new Font("Microsoft YaHei UI", Font.BOLD, 15));
        g2.setColor(UIColors.TEXT_PRIMARY);
        g2.drawString(category.name, x, currentY);
        
        currentY += 8;
        
        // 绘制分隔线 - 使用主题边框色
        g2.setColor(UIColors.BORDER_BASE);
        g2.setStroke(new java.awt.BasicStroke(1.0f));
        g2.drawLine(x, currentY, x + width, currentY);
        
        currentY += 30;
        
        // 快捷键固定宽度
        int keyColumnWidth = 130;
        
        // 快捷键列表 - 固定宽度对齐
        for (ShortcutData.Shortcut shortcut : category.shortcuts) {
            // 快捷键 - Consolas字体，使用主题强调色
            g2.setFont(new Font("Consolas", Font.PLAIN, 13));
            g2.setColor(UIColors.PRIMARY);
            g2.drawString(shortcut.keys, x, currentY);
            
            // 描述 - 微软雅黑，使用主题次要文字色，从固定位置开始
            g2.setFont(new Font("Microsoft YaHei UI", Font.PLAIN, 13));
            g2.setColor(UIColors.TEXT_SECONDARY);
            int descX = x + keyColumnWidth; // 固定列宽
            g2.drawString(shortcut.description, descX, currentY);
            
            currentY += 28;
        }
    }
    
    /**
     * 应用当前主题到所有组件
     */
    public void applyTheme() {
        ThemeManager themeManager = ThemeManager.getInstance();
        
        // 统一设置根容器背景与边框，避免顶部出现浅色边缘
        JRootPane rootPane = getRootPane();
        if (rootPane != null) {
            rootPane.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 0, UIColors.BG_PRIMARY));
            rootPane.setBackground(UIColors.BG_PRIMARY);
            Container content = rootPane.getContentPane();
            if (content != null) {
                content.setBackground(UIColors.BG_PRIMARY);
            }
        }
        
        // 应用编辑器主题
        bodyArea.setBackground(themeManager.getColor("editor.background"));
        bodyArea.setForeground(themeManager.getColor("editor.foreground"));
        bodyArea.setCaretColor(themeManager.getColor("editor.caret"));
        bodyArea.setSelectionColor(themeManager.getColor("editor.selection"));
        
        // 应用行号区域主题
        if (lineNumberComponent != null) {
            lineNumberComponent.setBackground(UIColors.LINE_NUMBER_BG);
            lineNumberComponent.setForeground(UIColors.LINE_NUMBER_TEXT);
        }
        
        // 应用状态栏主题
        if (statusBar != null) {
            statusBar.setBackground(UIColors.BG_PRIMARY);
        }
        if (statusLeft != null) {
            statusLeft.setForeground(UIColors.TEXT_PRIMARY);
        }
        if (statusRight != null) {
            statusRight.setForeground(UIColors.TEXT_SECONDARY);
        }
        if (classifyLabel != null) {
            classifyLabel.setForeground(UIColors.TEXT_SECONDARY);
        }
        
        // 应用主编辑器滚动面板主题
        if (bodyScrollPane != null) {
            applyScrollPaneTheme(bodyScrollPane);
        }
        
        // 应用搜索面板主题
        if (searchPanel != null) {
            searchPanel.setBackground(UIColors.BG_PANEL);
            searchPanel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, UIColors.BORDER_BASE),
                BorderFactory.createEmptyBorder(8, 10, 8, 10)
            ));
            themeManager.applyTheme(searchPanel);
        }
        
        // 应用替换面板主题
        if (replacePanel != null) {
            replacePanel.setBackground(UIColors.BG_PANEL);
            replacePanel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, UIColors.BORDER_BASE),
                BorderFactory.createEmptyBorder(10, 10, 10, 10)
            ));
            themeManager.applyTheme(replacePanel);
        }
        
        // 应用建议弹层主题
        if (suggestPopup != null) {
            suggestPopup.setBackground(UIColors.BG_PRIMARY);
            suggestPopup.setBorder(BorderFactory.createLineBorder(UIColors.BORDER_BASE));
        }
        if (suggestList != null) {
            suggestList.setBackground(UIColors.BG_PRIMARY);
            suggestList.setForeground(UIColors.TEXT_PRIMARY);
            suggestList.setSelectionBackground(UIColors.LIST_SELECTION_BG);
            suggestList.setSelectionForeground(UIColors.LIST_SELECTION_FG);
        }
        if (suggestScrollPane != null) {
            suggestScrollPane.setBackground(UIColors.BG_PRIMARY);
            suggestScrollPane.getViewport().setBackground(UIColors.BG_PRIMARY);
            applyScrollPaneTheme(suggestScrollPane);
        }
        
        // 应用编辑器面板主题
        if (editorPanel != null) {
            editorPanel.setBackground(UIColors.BG_PRIMARY);
        }
        
        // 应用预览区域主题（如果存在）
        if (htmlPane != null) {
            htmlPane.setBackground(themeManager.getColor("editor.background"));
            htmlPane.setForeground(themeManager.getColor("editor.foreground"));
        }
        if (htmlScrollPane != null) {
            applyScrollPaneTheme(htmlScrollPane);
        }
        
        // 应用目录面板主题（如果存在）
        if (tocPanel != null) {
            tocPanel.setBackground(UIColors.BG_PRIMARY);

            // 更新目录列表
            if (tocList != null) {
                tocList.setBackground(UIColors.BG_PRIMARY);
                tocList.setForeground(UIColors.TEXT_PRIMARY);
            }
            if (tocScrollPane != null) {
                tocScrollPane.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 0, 1, UIColors.BORDER_BASE),
                    BorderFactory.createEmptyBorder(5, 5, 5, 5)
                ));
                applyScrollPaneTheme(tocScrollPane);
            }
            if (sidebarTabs != null) {
                sidebarTabs.setBackground(UIColors.BG_SECONDARY);
                sidebarTabs.setForeground(UIColors.TEXT_PRIMARY);
                sidebarTabs.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, UIColors.BORDER_BASE));
            }
            if (kbTreePanel != null) {
                kbTreePanel.applyTheme();
            }
        }
        
        // 刷新窗口内容区域
        getContentPane().setBackground(UIColors.BG_PRIMARY);
        
        // 应用向量检索面板主题
        VectorSearchManager.getInstance().applyTheme(
            themeManager.getCurrentTheme() == ThemeManager.Theme.DARK
        );
        
        // 重绘所有组件
        repaint();
        revalidate();
    }
    
    /**
     * 应用主题到滚动面板（包括滚动条和边框）
     */
    private void applyScrollPaneTheme(JScrollPane scrollPane) {
        ThemeManager themeManager = ThemeManager.getInstance();
        
        // 设置视口背景
        scrollPane.getViewport().setBackground(themeManager.getColor("editor.background"));
        
        // 移除边框，避免在深色主题下出现白色边框
        scrollPane.setBorder(null);
        
        // 获取垂直和水平滚动条
        JScrollBar vScrollBar = scrollPane.getVerticalScrollBar();
        JScrollBar hScrollBar = scrollPane.getHorizontalScrollBar();
        
        // 应用滚动条主题
        if (vScrollBar != null) {
            applyScrollBarTheme(vScrollBar);
        }
        if (hScrollBar != null) {
            applyScrollBarTheme(hScrollBar);
        }
    }
    
    /**
     * 应用主题到单个滚动条
     */
    private void applyScrollBarTheme(JScrollBar scrollBar) {
        ThemeManager themeManager = ThemeManager.getInstance();
        
        // 设置滚动条背景（轨道颜色）
        scrollBar.setBackground(themeManager.getColor("bg.secondary"));
        
        // 使用 UIManager 设置滚动条颜色
        scrollBar.setUI(new javax.swing.plaf.basic.BasicScrollBarUI() {
            @Override
            protected void configureScrollBarColors() {
                this.thumbColor = UIColors.BORDER_DARK;
                this.thumbDarkShadowColor = UIColors.BORDER_BASE;
                this.thumbHighlightColor = UIColors.BORDER_LIGHT;
                this.thumbLightShadowColor = UIColors.BORDER_BASE;
                this.trackColor = themeManager.getColor("bg.secondary");
                this.trackHighlightColor = themeManager.getColor("bg.secondary");
            }
            
            @Override
            protected JButton createDecreaseButton(int orientation) {
                JButton button = super.createDecreaseButton(orientation);
                button.setBackground(themeManager.getColor("bg.secondary"));
                button.setForeground(UIColors.TEXT_SECONDARY);
                return button;
            }
            
            @Override
            protected JButton createIncreaseButton(int orientation) {
                JButton button = super.createIncreaseButton(orientation);
                button.setBackground(themeManager.getColor("bg.secondary"));
                button.setForeground(UIColors.TEXT_SECONDARY);
                return button;
            }
        });
    }
}



