package com.gt.config;

/**
 * 全部可调配置项的集中定义：键名、默认值、取值范围、所属设置分类、是否需重建索引。
 *
 * 业务类不再各自写 private static final 常量，一律经此枚举 + AppConfig 读取，
 * 这样设置页可以按分类自动生成表单，新增一项无需手写 UI。
 */
public enum ConfigKeys {

    // ===== 云同步 =====
    CLOUD_PROVIDER("cloud.provider", "nutstore", null, null, Category.CLOUD, false, "云服务商"),
    NUTSTORE_WEBDAV_BASE("nutstore.webdav.base", "https://dav.jianguoyun.com/dav/", null, null, Category.CLOUD, false, "WebDAV 地址"),
    NUTSTORE_SYNC_PATH("nutstore.sync.path", "FastPig/notes", null, null, Category.CLOUD, false, "云端同步路径"),
    BEHAVIOR_SYNC_ON_START("behavior.sync.on.start", true, null, null, Category.CLOUD, false, "启动时同步"),
    BEHAVIOR_SYNC_ON_EXIT("behavior.sync.on.exit", true, null, null, Category.CLOUD, false, "退出时同步"),
    SYNC_AUTO_UPLOAD_INTERVAL("sync.auto.upload.interval", 30, 0, 1440, Category.CLOUD, false, "自动上传间隔（分钟，0=禁用）"),
    SYNC_REQUEST_INTERVAL_MS("sync.request.interval.ms", 1000L, 0L, 60000L, Category.CLOUD, false, "请求间隔（毫秒）"),
    SYNC_RATELIMIT_WAIT_MS("sync.ratelimit.wait.ms", 30000L, 1000L, 300000L, Category.CLOUD, false, "限流后等待（毫秒）"),
    SYNC_COOLDOWN_MS("sync.cooldown.ms", 3000L, 0L, 60000L, Category.CLOUD, false, "手动同步冷却（毫秒）"),

    // ===== 编辑器 =====
    EDITOR_FONT_NAME("editor.font.name", "Consolas", null, null, Category.EDITOR, false, "字体"),
    EDITOR_FONT_SIZE("editor.font.size", 14, 8, 48, Category.EDITOR, false, "字号"),
    EDITOR_LINE_HEIGHT("editor.line.height", 1.6, 1.0, 3.0, Category.EDITOR, false, "行高倍数"),
    EDITOR_TAB_SIZE("editor.tab.size", 4, 1, 16, Category.EDITOR, false, "Tab 宽度"),
    EDITOR_AUTOSAVE_INTERVAL("editor.autosave.interval", 10, 1, 3600, Category.EDITOR, false, "自动保存间隔（秒）"),
    PREVIEW_SECTION_ON_KB("preview.section.on.kb", 50, 10, 1024, Category.EDITOR, false, "预览分节阈值（KB）"),
    PREVIEW_SECTION_OFF_KB("preview.section.off.kb", 45, 5, 1024, Category.EDITOR, false, "预览回落阈值（KB）"),

    // ===== 界面 =====
    UI_THEME("ui.theme", "light", null, null, Category.UI, false, "主题"),
    UI_WINDOW_WIDTH("ui.window.width", 1100, 400, 7680, Category.UI, false, "窗口宽度"),
    UI_WINDOW_HEIGHT("ui.window.height", 720, 300, 4320, Category.UI, false, "窗口高度"),
    UI_START_MAXIMIZED("ui.start.maximized", false, null, null, Category.UI, false, "启动即最大化"),
    UI_TOAST_DURATION_MS("ui.toast.duration.ms", 2800, 500, 20000, Category.UI, false, "提示停留时长（毫秒）"),

    // ===== 检索 =====
    SEARCH_HUMAN_TOPK("search.human.topk", 20, 1, 200, Category.SEARCH, false, "联想结果条数"),
    SEARCH_HUMAN_PER_NOTE("search.human.per.note", 3, 1, 50, Category.SEARCH, false, "每篇笔记结果配额"),
    SEARCH_HUMAN_CANDIDATES("search.human.candidates", 40, 5, 500, Category.SEARCH, false, "人档位每通道候选数"),
    SEARCH_AI_TOPK("search.ai.topk", 10, 1, 200, Category.SEARCH, false, "AI 返回条数"),
    // 不限配额时，一篇几百块的长日志能独占全部返回条数，agent 拿到的是一篇的碎片而非多个来源。
    SEARCH_AI_PER_NOTE("search.ai.per.note", 3, 0, 50, Category.SEARCH, false, "AI 每篇配额（0=不限）"),
    SEARCH_AI_CANDIDATES("search.ai.candidates", 40, 5, 1000, Category.SEARCH, false, "AI 每通道候选数"),
    SEARCH_RRF_K("search.rrf.k", 60, 1, 1000, Category.SEARCH, false, "RRF 平滑常数 k"),
    // 首行写「key/前缀」直达该笔记的知识块；分隔符留空即关掉这条通道，回到只按笔记联想。
    SEARCH_BLOCK_SEPARATOR("search.block.separator", "/", null, null, Category.SEARCH, false, "块前缀直达分隔符（留空关闭）"),
    SEARCH_BLOCK_PREFIX_LIMIT("search.block.prefix.limit", 20, 1, 200, Category.SEARCH, false, "块前缀直达候选条数"),
    // 精确通道 minShouldMatch=1，查询里任一 ASCII 串命中即入榜；口语化查询中的
    // commit/starrocks 这类普通词会拉进大量弱相关文档，权重必须低于 BM25 与向量。
    SEARCH_RRF_WEIGHT_EXACT("search.rrf.weight.exact", 0.75, 0.0, 10.0, Category.SEARCH, false, "精确通道权重"),
    SEARCH_RRF_WEIGHT_BM25("search.rrf.weight.bm25", 1.0, 0.0, 10.0, Category.SEARCH, false, "BM25 通道权重"),
    SEARCH_RRF_WEIGHT_VECTOR("search.rrf.weight.vector", 1.0, 0.0, 10.0, Category.SEARCH, false, "向量通道权重"),
    SEARCH_EXACT_BOOST("search.exact.boost", 2.0, 1.0, 10.0, Category.SEARCH, false, "命令/报错串精确加权"),
    SEARCH_TITLE_BOOST("search.title.boost", 2.0, 0.0, 10.0, Category.SEARCH, false, "BM25 标题字段加权"),
    SEARCH_DEPRECATED_PENALTY("search.deprecated.penalty", 0.5, 0.0, 1.0, Category.SEARCH, false, "已废弃块降权系数"),
    SEARCH_MIN_QUERY_CHARS("search.min.query.chars", 2, 1, 10, Category.SEARCH, false, "触发检索最少字数"),
    SEARCH_DEBOUNCE_MS("search.debounce.ms", 300, 0, 5000, Category.SEARCH, false, "输入防抖（毫秒）"),

    // ===== 索引 =====
    INDEX_ANALYZER("index.analyzer", "standard", null, null, Category.INDEX, true, "分词器（standard/smartcn）"),
    INDEX_CONTENT_MAX_CHARS("index.content.max.chars", 300, 50, 4000, Category.INDEX, true, "块索引正文最大字数"),
    INDEX_SNIPPET_MAX_CHARS("index.snippet.max.chars", 200, 50, 2000, Category.INDEX, true, "结果摘要最大字数"),
    INDEX_SAVE_DELAY_MS("index.save.delay.ms", 2000L, 0L, 60000L, Category.INDEX, false, "保存后建索引延迟（毫秒）"),
    INDEX_READONLY_REFRESH_MS("index.readonly.refresh.ms", 2000, 0, 60000, Category.INDEX, false, "只读索引刷新间隔（毫秒）"),
    MODEL_FILE("model.file", "bge-small-zh-v1.5.onnx", null, null, Category.INDEX, true, "模型文件名"),
    MODEL_URL("model.url", "https://huggingface.co/Xenova/bge-small-zh-v1.5/resolve/main/onnx/model.onnx", null, null, Category.INDEX, false, "模型下载地址"),
    MODEL_VOCAB_URL("model.vocab.url", "https://huggingface.co/Xenova/bge-small-zh-v1.5/resolve/main/vocab.txt", null, null, Category.INDEX, false, "词表下载地址"),
    // bge-small-zh-v1.5 的位置编码上限是 512，超出会让 ONNX 推理直接报错，故不允许调大
    MODEL_MAX_TOKENS("model.max.tokens", 512, 32, 512, Category.INDEX, true, "模型最大 token 数"),

    // ===== 快捷键 =====
    HOTKEY_SHOW("hotkey.show", "Alt+N", null, null, Category.HOTKEY, false, "显示/恢复窗口"),
    HOTKEY_MAX("hotkey.max", "Alt+M", null, null, Category.HOTKEY, false, "最大化窗口"),
    HOTKEY_MIN("hotkey.min", "Alt+L", null, null, Category.HOTKEY, false, "最小化窗口"),
    HOTKEY_EXIT("hotkey.exit", "Alt+Q", null, null, Category.HOTKEY, false, "退出程序"),
    HOTKEY_SYNC("hotkey.sync", "Alt+S", null, null, Category.HOTKEY, false, "上传到云端"),
    HOTKEY_PULL("hotkey.pull", "Alt+U", null, null, Category.HOTKEY, false, "从云端下载"),

    // ===== 知识库 =====
    KB_GUESS_MIN_SCORE("kb.guess.min.score", 0.55, 0.0, 1.0, Category.KB, false, "分类猜测最低相似度"),
    KB_ID_AUTO_ASSIGN("kb.id.auto.assign", true, null, null, Category.KB, false, "保存时自动补块 ID"),
    KB_CHUNK_MAX_CHARS("kb.chunk.max.chars", 1500, 200, 20000, Category.KB, true, "知识块最大字数（超出再切）"),
    KB_CHUNK_TARGET_CHARS("kb.chunk.target.chars", 800, 100, 8000, Category.KB, true, "索引块目标字数"),
    KB_CHUNK_OVERLAP_CHARS("kb.chunk.overlap.chars", 100, 0, 1000, Category.KB, true, "索引块段间重叠字数"),
    KB_CHUNK_MIN_CHARS("kb.chunk.min.chars", 30, 0, 500, Category.KB, true, "无标题短块合并阈值"),
    KB_BLOCK_CACHE_MAX_NOTES("kb.block.cache.max.notes", 64, 1, 1000, Category.KB, false, "块缓存笔记数上限"),
    // 检索日志默认开：调参时唯一能看见「用户到底问了什么、回来几条」的就是它
    KB_SEARCHLOG_ENABLED("kb.searchlog.enabled", true, null, null, Category.KB, false, "记录检索日志到 searchlog.db"),
    KB_SEARCHLOG_RETENTION_DAYS("kb.searchlog.retention.days", 180, 1, 3650, Category.KB, false, "检索日志保留天数"),

    // ===== 网页端 =====
    WEB_ENABLED("web.enabled", false, null, null, Category.WEB, false, "启用网页端"),
    // 默认只监听回环：服务本身是明文 HTTP，直接对外等于把口令和会话 cookie 交给链路。
    // 要局域网/外网访问必须显式改这里，外网请由反向代理终止 TLS 后转发到回环。
    WEB_BIND("web.bind", "127.0.0.1", null, null, Category.WEB, false, "监听地址（默认仅本机；0.0.0.0=局域网可访问）"),
    WEB_PORT("web.port", 8787, 1024, 65535, Category.WEB, false, "端口"),
    WEB_SESSION_TTL("web.session.ttl", 720, 5, 10080, Category.WEB, false, "登录会话有效期（分钟）"),
    // 默认关闭：桌面端与网页端同时上传会互相抢版本，需要谁同步由用户显式指定
    WEB_SYNC_ENABLED("web.sync.enabled", false, null, null, Category.WEB, false, "网页端参与云同步"),

    // ===== AI 接口 =====
    // 默认关闭：开启即等于把知识库交给本机 agent，令牌与写入都要用户显式决定
    MCP_ENABLED("mcp.enabled", false, null, null, Category.MCP, false, "启用 AI 接口（/mcp 与只读令牌）"),
    MCP_TOKEN("mcp.token", "", null, null, Category.MCP, false, "agent 令牌（留空则首次启用时生成）"),
    MCP_WRITE_ENABLED("mcp.write.enabled", false, null, null, Category.MCP, false, "允许 AI 写入（提议/反馈/直接改，仍受下面几项约束）"),
    // 归属决定写权限：人写的知识默认只读，AI 自己沉淀的块它可以自己维护。
    // 放开人工块要么逐篇/逐块授权（ai-grants.yaml），要么显式打开下面这个总开关。
    KB_AI_WRITE_AI_OWN("kb.ai.write.ai.own", true, null, null, Category.MCP, false, "AI 可直接改自己创建的块（author=ai）"),
    KB_AI_WRITE_HUMAN("kb.ai.write.human", false, null, null, Category.MCP, false, "AI 可直接改人工创建的块（默认只读，需单独授权）"),
    KB_AI_APPEND_DIRECT("kb.ai.append.direct", false, null, null, Category.MCP, false, "AI 可直接追加新块（默认进收件箱人工采纳）"),
    KB_AI_GRANTS_ENABLED("kb.ai.grants.enabled", true, null, null, Category.MCP, false, "启用逐篇/逐块写入授权（notes/_kb/ai-grants.yaml）"),
    KB_AI_GRANT_TTL_DAYS("kb.ai.grant.ttl.days", 0, 0, 3650, Category.MCP, false, "授权默认有效天数（0=永久）"),
    KB_AI_WRITE_MAX_CHARS("kb.ai.write.max.chars", 20000, 200, 200000, Category.MCP, false, "AI 单次直接写入正文字数上限"),
    // 收件箱上限：agent 循环提议时不该把磁盘写满，也不该让人面对几千条待审
    KB_AI_INBOX_MAX_PENDING("kb.ai.inbox.max.pending", 200, 1, 10000, Category.MCP, false, "待审提议条数上限"),
    KB_AI_INBOX_MAX_TITLE("kb.ai.inbox.max.title", 200, 20, 2000, Category.MCP, false, "提议标题字数上限"),
    KB_AI_INBOX_MAX_BODY("kb.ai.inbox.max.body", 20000, 200, 200000, Category.MCP, false, "提议正文字数上限"),
    MCP_INDEX_WAIT_SECONDS("mcp.index.wait.seconds", 20, 0, 300, Category.MCP, false, "stdio 首次调用等索引就绪的秒数（0=不等）"),
    ;

    /** 设置页分类。ABOUT 无配置项，仅用于导航。 */
    public enum Category {
        CLOUD("云同步"),
        EDITOR("编辑器"),
        UI("界面"),
        SECURITY("安全"),
        HOTKEY("快捷键"),
        SEARCH("检索"),
        INDEX("索引"),
        KB("知识库"),
        WEB("网页端"),
        MCP("AI 接口"),
        ABOUT("关于");

        public final String label;

        Category(String label) {
            this.label = label;
        }
    }

    public final String key;
    public final Object def;
    public final Number min;
    public final Number max;
    public final Category category;
    public final boolean needsReindex;
    public final String label;

    ConfigKeys(String key, Object def, Number min, Number max, Category category,
               boolean needsReindex, String label) {
        this.key = key;
        this.def = def;
        this.min = min;
        this.max = max;
        this.category = category;
        this.needsReindex = needsReindex;
        this.label = label;
    }

    public boolean isNumeric() {
        return def instanceof Number;
    }

    public boolean isBoolean() {
        return def instanceof Boolean;
    }

    /** 数值越界时回退默认值，避免非法配置把检索或同步打挂。 */
    public boolean inRange(double value) {
        if (min != null && value < min.doubleValue()) {
            return false;
        }
        return max == null || !(value > max.doubleValue());
    }

    public static ConfigKeys byKey(String key) {
        for (ConfigKeys k : values()) {
            if (k.key.equals(key)) {
                return k;
            }
        }
        return null;
    }
}