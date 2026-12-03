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
    // 被云端限流时每篇失败都要空转一次重试等待；连续失败到阈值就中止本轮，
    // 留给下个周期（额度重置后）重试，而不是把剩下的笔记挨个撞墙。
    SYNC_ABORT_AFTER_FAILURES("sync.abort.after.failures", 3L, 1L, 100L, Category.CLOUD, false, "连续上传失败多少篇后中止本轮"),
    // 进程中途被退出时，轮末才落盘的基线会丢，下一轮把已传过的笔记全部重传、白烧额度。
    // 每成功这么多篇就把上传基线与同步元数据落盘一次；0 = 只在轮末保存。
    SYNC_PROGRESS_SAVE_EVERY("sync.progress.save.every", 10L, 0L, 1000L, Category.CLOUD, false, "每成功多少篇落盘一次上传进度（0=轮末）"),
    SYNC_COOLDOWN_MS("sync.cooldown.ms", 3000L, 0L, 60000L, Category.CLOUD, false, "手动同步冷却（毫秒）"),
    SYNC_FILE_COMPARE_ENABLED("sync.file.compare.enabled", true, null, null, Category.CLOUD, false, "按文件比较，只传变化文件"),
    SYNC_META_SKIP_UNCHANGED("sync.meta.skip.unchanged", true, null, null, Category.CLOUD, false, "同步元数据未变化时不重复上传"),
    // 块级合并的败者落到 <分片>.conflict-<设备名>-<时间>.md，设备名留空则取主机名
    SYNC_DEVICE_NAME("sync.device.name", "", null, null, Category.CLOUD, false, "设备名（冲突副本用，空=主机名）"),

    // ===== 编辑器 =====
    EDITOR_FONT_NAME("editor.font.name", "Consolas", null, null, Category.EDITOR, false, "字体"),
    EDITOR_FONT_SIZE("editor.font.size", 14, 8, 48, Category.EDITOR, false, "字号"),
    EDITOR_LINE_HEIGHT("editor.line.height", 1.6, 1.0, 3.0, Category.EDITOR, false, "行高倍数"),
    EDITOR_TAB_SIZE("editor.tab.size", 4, 1, 16, Category.EDITOR, false, "Tab 宽度"),
    EDITOR_AUTOSAVE_INTERVAL("editor.autosave.interval", 10, 1, 3600, Category.EDITOR, false, "自动保存间隔（秒）"),
    // 保存被挡下（首行 key 对不上、加密未解锁、写盘异常）时，编辑区里的字必须留一份，
    // 否则下一次重载会把没落盘的内容直接冲掉。
    EDITOR_DRAFT_KEEP("editor.draft.keep", true, null, null, Category.EDITOR, false, "保存失败时留草稿"),
    EDITOR_DRAFT_MAX("editor.draft.max", 50, 1, 500, Category.EDITOR, false, "草稿保留份数"),
    // 首行被敲到「key desc」上方时，在前 N 行里找回真正的首行；0 = 关闭回收。
    EDITOR_KEY_LINE_WINDOW("editor.keyline.repair.window", 5, 0, 50, Category.EDITOR, false, "首行回收查找行数（0=关闭）"),
    // 块 ID 是给索引用的注释，正文里留着但灰显，免得和知识内容抢注意力；off 则按普通正文显示。
    EDITOR_BLOCKID_DISPLAY("editor.blockid.display", "gray", null, null, Category.EDITOR, false, "块 ID 注释显示（gray=浅灰/off=普通/hidden=隐藏）"),
    EDITOR_RELOAD_CONFIRM("editor.reload.confirm.unsaved", true, null, null, Category.EDITOR, false, "有未保存内容时切换笔记先问"),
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
    // 原始层（工作日志）人档位仍要搜得到，但结论应在提炼层之后；只降权不排除，AI 档位直接过滤
    SEARCH_RAW_PENALTY("search.raw.penalty", 0.7, 0.0, 1.0, Category.SEARCH, false, "原始层块降权系数"),
    SEARCH_MIN_QUERY_CHARS("search.min.query.chars", 2, 1, 10, Category.SEARCH, false, "触发检索最少字数"),
    SEARCH_DEBOUNCE_MS("search.debounce.ms", 300, 0, 5000, Category.SEARCH, false, "输入防抖（毫秒）"),
    // 查询侧缩写归一：pg 这类缩写与笔记里的全称字面不匹配，精确与 BM25 都会漏。
    // 格式 abbr=全称，逗号分隔；同一缩写可写多次补充不同拼法，留空关闭。只追加不改写用户原词。
    SEARCH_QUERY_ALIASES("search.query.aliases", "pg=postgresql,pg=postgressql", null, null,
            Category.SEARCH, false, "查询缩写归一（pg=postgresql，逗号分隔）"),

    // ===== 索引 =====
    INDEX_ANALYZER("index.analyzer", "standard", null, null, Category.INDEX, true, "分词器（standard/smartcn）"),
    INDEX_CONTENT_MAX_CHARS("index.content.max.chars", 300, 50, 4000, Category.INDEX, true, "块索引正文最大字数"),
    INDEX_SNIPPET_MAX_CHARS("index.snippet.max.chars", 200, 50, 2000, Category.INDEX, true, "结果摘要最大字数"),
    INDEX_SAVE_DELAY_MS("index.save.delay.ms", 2000L, 0L, 60000L, Category.INDEX, false, "保存后建索引延迟（毫秒）"),
    INDEX_READONLY_REFRESH_MS("index.readonly.refresh.ms", 2000, 0, 60000, Category.INDEX, false, "只读索引刷新间隔（毫秒）"),
    // 桌面端保存时写锁常在网页端手里，桌面只读跳过差量索引；持锁端定期按磁盘对账补上。
    // 目录监听负责秒级增量，这个间隔是兜底全量核对（0=关闭，仅保留目录监听）。
    INDEX_RECONCILE_SECONDS("index.reconcile.interval.seconds", 300, 0, 86400, Category.INDEX, false, "索引对账间隔（秒，0=只靠目录监听）"),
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
    // 只按 ATX 标题切块，且级别不超过这个上限；1 = 只按一级标题切，H2 及更深标题留在上级块正文里。
    // 编号行（1. / 2.1、）不再算边界——它们经常是正文列举，不是知识单元。
    KB_CHUNK_HEADING_MAX_LEVEL("kb.chunk.heading.max.level", 1, 1, 6, Category.KB, true, "切块标题最大级别（1=只按一级标题切）"),
    KB_CHUNK_LOG_WHOLE_DOC("kb.chunk.log.whole.doc", true, null, null, Category.KB, true, "日志/原始层整篇算一个知识块"),
    KB_BLOCK_CACHE_MAX_NOTES("kb.block.cache.max.notes", 64, 1, 1000, Category.KB, false, "块缓存笔记数上限"),
    // 坚果云 WebDAV 实测：64KB 的 PUT 能过，80KB 就被中途断开连接。分片必须留在安全线内，
    // 上限压到 64 而不是让人调大后同步悄悄失败。
    KB_SHARD_MAX_KB("kb.shard.max.kb", 60, 8, 64, Category.KB, true, "分片大小上限（KB，坚果云 PUT 实测 ≤64）"),
    KB_SHARD_MAX_BLOCKS("kb.shard.max.blocks", 200, 10, 5000, Category.KB, true, "每个分片最多知识块数"),
    KB_SHARD_LOG_MAX_KB("kb.shard.log.max.kb", 60, 8, 64, Category.KB, true, "日志/年分片大小上限（KB）"),
    // 块墓碑参与跨设备块级合并：保留太短会把另一端离线期间的删除误判成新增
    KB_TOMBSTONE_DAYS("kb.tombstone.days", 90, 1, 3650, Category.KB, false, "块删除墓碑保留天数"),
    // 与 kb.id.auto.assign 同一性质：保存时顺手把治理标记补齐，只升级不降级，人工标的不会被自动撤掉
    KB_SENSITIVE_SCAN_ON_SAVE("kb.sensitive.scan.on.save", true, null, null, Category.KB, false, "保存时扫描敏感内容并补标记"),
    // 内容哈希变了才写 upd=当天；块没变就不动，健康报告的「长期未验证」靠它
    KB_BLOCK_AUTO_UPD("kb.block.auto.upd", true, null, null, Category.KB, false, "保存时自动维护块更新日期 upd"),
    // 块内容变化前的旧版本留几代；0 表示不留历史（回滚入口随之不可用）
    KB_BLOCK_HISTORY_MAX("kb.block.history.max", 20, 0, 500, Category.KB, false, "块级历史保留代数（0=不记录）"),
    // 光标所在块打开属性面板；写法同其他快捷键（如 ctrl alt V）
    KB_BLOCK_PROPS_HOTKEY("kb.block.props.hotkey", "ctrl alt V", null, null, Category.HOTKEY, false, "块属性面板快捷键"),
    // 提炼：原始块 ID 行写 ref=ku:<新块ID>，从日志能跳到结论；关掉则只在新块上留 src
    KB_DISTILL_BACKLINK("kb.distill.backlink", true, null, null, Category.KB, false, "提炼后回链原始块"),

    // 跨项目联查：把别的项目导出的知识快照挂进来当只读源，AI 档位检索时一并查、结果标来源别名。
    KB_SOURCES("kb.sources", "", null, null, Category.KB, false, "只读知识源挂载（别名=快照目录，分号分隔）"),
    KB_SOURCE_PER_SOURCE_TOPK("kb.source.per.source.topk", 2, 0, 50, Category.KB, false, "每个外部知识源补充条数（0=关闭）"),
    // 占位符 {title} / {id_line} / {body}；{body} 是选中的原文，{id_line} 是带属性的块 ID 注释
    KB_BLOCK_TEMPLATE("kb.block.template",
            "# {title}\n{id_line}\n\n**适用**：\n**做法**：\n{body}\n\n**坑**：",
            null, null, Category.KB, false, "提炼新块模板"),
    KB_AI_MASK_MEDIUM("kb.ai.mask.medium", true, null, null, Category.KB, false, "AI 出口对 medium 敏感内容打码"),
    // 检索日志默认开：调参时唯一能看见「用户到底问了什么、回来几条」的就是它
    KB_SEARCHLOG_ENABLED("kb.searchlog.enabled", true, null, null, Category.KB, false, "记录检索日志到 searchlog.db"),
    KB_SEARCHLOG_RETENTION_DAYS("kb.searchlog.retention.days", 180, 1, 3650, Category.KB, false, "检索日志保留天数"),
    // ===== 健康报告与近重复检查 =====
    // verified 块超过这个天数没有更新，就提示回头复核；upd 没写时用目录里首次见到它的时间
    KB_STALE_DAYS("kb.stale.days", 365, 1, 3650, Category.KB, false, "健康报告：已验证块多少天未更新算陈旧"),
    KB_HEALTH_POPULAR_DAYS("kb.health.popular.days", 30, 1, 3650, Category.KB, false, "健康报告：热门块统计窗口（天）"),
    KB_HEALTH_POPULAR_MIN("kb.health.popular.min", 3, 1, 1000, Category.KB, false, "健康报告：热门但未验证的最少点开次数"),
    // 0.92 起是人眼几乎认为「同一份知识」的相似度；0.80 只有配合相近标题才值得人工确认
    KB_DUP_THRESHOLD("kb.dup.threshold", 0.92, 0.5, 1.0, Category.KB, false, "近重复判定相似度"),
    KB_DUP_CONFLICT_THRESHOLD("kb.dup.conflict.threshold", 0.80, 0.0, 1.0, Category.KB, false, "疑似冲突相似度下限"),
    KB_DUP_TITLE_SIMILARITY("kb.dup.title.similarity", 0.6, 0.0, 1.0, Category.KB, false, "疑似冲突标题相似度下限"),
    // 两两比对是 O(n²)：块数超过上限就跳过这项检查，避免报告把界面卡住
    KB_DUP_MAX_BLOCKS("kb.dup.max.blocks", 8000, 100, 100000, Category.KB, false, "近重复检查最多块数（超出跳过）"),

    // ===== 网页端 =====
    WEB_ENABLED("web.enabled", false, null, null, Category.WEB, false, "启用网页端"),
    // 默认只监听回环：服务本身是明文 HTTP，直接对外等于把口令和会话 cookie 交给链路。
    // 要局域网/外网访问必须显式改这里，外网请由反向代理终止 TLS 后转发到回环。
    WEB_BIND("web.bind", "127.0.0.1", null, null, Category.WEB, false, "监听地址（默认仅本机；0.0.0.0=局域网可访问）"),
    WEB_PORT("web.port", 8787, 1024, 65535, Category.WEB, false, "端口"),
    // 会话有效期从 12 小时收紧到 4 小时：外网暴露后，一枚被偷走的 cookie 能作恶的时间窗就是这个数。
    WEB_SESSION_TTL("web.session.ttl", 240, 5, 10080, Category.WEB, false, "登录会话有效期（分钟）"),
    // 会话绑定登录时的客户端地址：cookie 被复制到别处直接用不上了。
    // 代价是移动网络换 IP（4G↔WiFi、NAT 池轮换）会被要求重新登录，接受不了可以关掉。
    WEB_SESSION_BIND_IP("web.session.bind.ip", true, null, null, Category.WEB, false, "会话绑定客户端地址（换网络需重新登录）"),
    // 自动模式经 X-Forwarded-Proto 判定；直连明文 HTTP 时若强行置 true，浏览器不会再回传 cookie，等于自我封禁。
    WEB_COOKIE_SECURE("web.cookie.secure", "auto", null, null, Category.WEB, false, "会话 cookie 的 Secure 标志（auto=经代理 TLS 时自动加）"),
    // 口令门槛：6 位口令在公网上是离线可爆破的量级，12 位配合弱口令字典才有意义。
    WEB_PASSWORD_MIN_LENGTH("web.password.min.length", 12, 8, 64, Category.WEB, false, "登录口令最少位数"),
    WEB_PASSWORD_BLOCKLIST("web.password.blocklist", true, null, null, Category.WEB, false, "登录口令禁用弱口令（常见口令/全同字符/连续序列）"),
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