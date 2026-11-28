package com.gt.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.repo.AiInbox;
import com.gt.web.WebContext;
import com.gt.web.WebDtos.AiBlock;
import com.gt.web.WebDtos.AiBlockRef;
import com.gt.web.WebDtos.SearchHit;
import com.gt.web.WebDtos.SearchResponse;
import com.gt.web.WebDtos.WebException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * MCP 工具清单与实现：只读四件 + 权限自述一件 + 写入四件（写入默认关闭）。
 *
 * 全部转调 {@link WebContext} 的 AI 作用域方法，与 {@code /api/ai/*} 同一套判定，
 * 因此「检索搜不到的块，按 ID 也取不到」这条性质对两条入口同时成立。
 * 写权限按归属分：AI 自己沉淀的块（author=ai）它能直接改；人写的块默认只读，
 * 要么人点名授权，要么走 kb_propose_block 让人采纳。删除块不给工具——那属于人的决定。
 */
public final class McpTools {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final WebContext ctx;
    /** actor 取客户端自报的名字，initialize 之后才定，所以按调用时取值。 */
    private final Supplier<String> actor;

    public McpTools(WebContext ctx, Supplier<String> actor) {
        this.ctx = ctx;
        this.actor = actor;
    }

    /** 工具清单。写入类只在 mcp.write.enabled=true 时露出，免得 agent 反复试一个必败的调用。 */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(tool("kb_search",
                "检索 FastPig 知识库（精确/关键词/语义三路融合，只返回明确开放给 AI 的块）。"
                        + "遇到本机运维环境、内部约定、踩过的坑这类外部资料答不准的问题时先查这里。"
                        + "hits[].source 标出来源：local=本机知识库，其余是另外挂载的只读知识源（别的项目的快照），"
                        + "引用外部块时同样附 cite，并说明来自哪个 source。"
                        + "中文查不到时换英文关键词再试一次。引用结论时附上返回的 cite（形如 ku:7f3ka2mb）。",
                props(prop("query", "string", "查询串，中英文均可"),
                        prop("topK", "integer", "最多返回几条，缺省用服务端 AI 档位配置"),
                        prop("domain", "string", "按一级分类收窄，如 运维"),
                        prop("topic", "string", "按二级分类收窄，如 MySQL"),
                        prop("type", "string", "按笔记类型收窄：知识/速查/约定/日志/随笔"),
                        prop("layer", "string", "按层收窄：curated 提炼层 / raw 原始层")),
                List.of("query")));
        out.add(tool("kb_get_block",
                "按块 ID 取完整正文与元数据。ID 用 kb_search 返回的 blockId 或 cite，两种写法都认。"
                        + "挂载的只读知识源里的块也能按 ID 取回，source 会标出别名，这类块永远不可写。"
                        + "不可见的块一律返回「不存在」。",
                props(prop("id", "string", "块 ID，ku_7f3ka2mb 或 ku:7f3ka2mb")),
                List.of("id")));
        out.add(tool("kb_list_topics",
                "列出分类词表，以及每个主题下 AI 可见的笔记数与块数。用来判断某个方向有没有沉淀。",
                props(), List.of()));
        out.add(tool("kb_list_blocks",
                "列出一篇笔记里 AI 可见的块标题清单（不含正文），再用 kb_get_block 取需要的那块。"
                        + "每项的 writable 表示你能否直接改这一块。",
                props(prop("noteKey", "string", "笔记的快捷命令，如 mysql")),
                List.of("noteKey")));
        out.add(tool("kb_write_policy",
                "查自己当前的写入权限：总开关、能否改自己创建的块、能否改人工块、能否直接追加，"
                        + "以及人点名授权的笔记与块清单。改之前先查这个，不要靠试错摸边界。",
                props(), List.of()));
        if (writeEnabled()) {
            out.add(tool("kb_propose_block",
                    "提议沉淀一块新知识：进人工审核队列，不会直接写进笔记。"
                            + "只在结论已被本次会话验证、且值得长期留下时提议；不要提议口令、密钥、"
                            + "账号等敏感内容。人采纳后块以 draft + author=ai 落盘。"
                            + "人工创建的笔记默认只读，往那里沉淀知识就用这个工具。",
                    props(prop("title", "string", "块标题，会成为笔记里的一个新块（标题级别随这篇笔记的主切分级）"),
                            prop("body", "string", "块正文，Markdown"),
                            prop("noteKey", "string", "目标笔记的快捷命令；留空则按 domain/topic 找落点"),
                            prop("domain", "string", "一级分类"),
                            prop("topic", "string", "二级分类"),
                            prop("scope", "string", "适用范围，如 生产 MySQL 8.0"),
                            prop("sources", "array", "来源清单（文档链接、命令输出、会话结论）")),
                    List.of("title", "body")));
            out.add(tool("kb_update_block",
                    "直接改写一个已有块的正文（可选一并改标题）。只对你自己创建的块（author=ai）"
                            + "或人点名授权过的块/笔记有效；人工块未授权会返回 403，那时改用 kb_propose_block。"
                            + "块 ID、状态、敏感标记都原样保留，不要把它们写进正文。",
                    props(prop("id", "string", "块 ID，ku_7f3ka2mb 或 ku:7f3ka2mb"),
                            prop("body", "string", "新的块正文，Markdown（整块替换，不是追加）"),
                            prop("title", "string", "可选：新标题，标题级别保持不变")),
                    List.of("id", "body")));
            out.add(tool("kb_append_block",
                    "直接追加一个新块（author=ai、draft），不进审核队列。"
                            + "只在目标笔记被授权、或服务端开了 kb.ai.append.direct 时可用；"
                            + "否则返回 403，改用 kb_propose_block。",
                    props(prop("title", "string", "块标题"),
                            prop("body", "string", "块正文，Markdown"),
                            prop("noteKey", "string", "目标笔记的快捷命令；留空则按 domain/topic 找落点"),
                            prop("domain", "string", "一级分类"),
                            prop("topic", "string", "二级分类"),
                            prop("scope", "string", "适用范围"),
                            prop("sources", "array", "来源清单")),
                    List.of("title", "body")));
            out.add(tool("kb_feedback",
                    "对某个块反馈：useful 有用 / wrong 内容是错的 / outdated 已过时。"
                            + "wrong 与 outdated 会进人的待处理清单，不会自动改笔记。",
                    props(prop("blockId", "string", "块 ID"),
                            prop("verdict", "string", "useful / wrong / outdated"),
                            prop("comment", "string", "说明：错在哪、过时在哪、正确的应该是什么")),
                    List.of("blockId", "verdict")));
        }
        return out;
    }

    /** 调一个工具，返回 MCP 的 result 形状（content 数组 + isError）。 */
    public Map<String, Object> call(String name, JsonObject args) {
        try {
            return text(switch (name == null ? "" : name) {
                case "kb_search" -> search(args);
                case "kb_get_block" -> getBlock(args);
                case "kb_list_topics" -> GSON.toJson(ctx.aiTopics());
                case "kb_list_blocks" -> listBlocks(args);
                case "kb_write_policy" -> GSON.toJson(ctx.aiWritePolicy());
                case "kb_propose_block" -> propose(args);
                case "kb_update_block" -> updateBlock(args);
                case "kb_append_block" -> appendBlock(args);
                case "kb_feedback" -> feedback(args);
                default -> throw new WebException(404, "未知工具: " + name);
            });
        } catch (WebException e) {
            return error(e.getMessage());
        } catch (IllegalArgumentException | IllegalStateException e) {
            return error(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    // ==================== 各工具 ====================

    private String search(JsonObject args) {
        Map<String, String> params = new LinkedHashMap<>();
        for (String k : new String[]{"domain", "topic", "type", "layer", "visibility"}) {
            String v = str(args, k);
            if (v != null) {
                params.put(k, v);
            }
        }
        SearchResponse resp = ctx.aiSearch(str(args, "query"), params, actor.get());
        int limit = intArg(args, "topK", resp.hits().size());
        List<Map<String, Object>> hits = new ArrayList<>();
        for (SearchHit h : resp.hits()) {
            if (hits.size() >= limit) {
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("blockId", h.blockId());
            m.put("cite", citeOf(h.blockId()));
            m.put("docId", h.docId());
            // local=本机知识库，其余是挂载的只读知识源别名（kb.sources）
            m.put("source", h.source());
            m.put("noteKey", h.noteKey());
            m.put("noteDesc", h.noteDesc());
            m.put("title", h.sectionTitle() == null || h.sectionTitle().isBlank() ? h.h1Title() : h.sectionTitle());
            m.put("path", h.path());
            m.put("status", h.status());
            m.put("score", h.score());
            m.put("updatedAt", h.updatedAt());
            m.put("content", h.content());
            hits.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", resp.query());
        out.put("total", hits.size());
        out.put("available", resp.available());
        out.put("message", resp.message());
        out.put("hits", hits);
        return GSON.toJson(out);
    }

    private String getBlock(JsonObject args) {
        AiBlock b = ctx.aiBlock(normalizeId(str(args, "id")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("blockId", b.blockId());
        out.put("cite", citeOf(b.blockId()));
        out.put("noteKey", b.noteKey());
        out.put("noteDesc", b.noteDesc());
        out.put("source", b.source());
        out.put("title", b.title());
        out.put("path", b.path());
        out.put("status", b.status());
        out.put("author", b.author());
        out.put("writable", b.writable());
        out.put("domain", b.domain());
        out.put("topic", b.topic());
        out.put("updatedAt", b.updatedAt());
        out.put("startLine", b.startLine());
        out.put("endLine", b.endLine());
        out.put("body", b.body());
        return GSON.toJson(out);
    }

    private String listBlocks(JsonObject args) {
        List<AiBlockRef> blocks = ctx.aiBlocks(str(args, "noteKey"));
        List<Map<String, Object>> out = new ArrayList<>(blocks.size());
        for (AiBlockRef b : blocks) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("blockId", b.blockId());
            m.put("cite", citeOf(b.blockId()));
            m.put("title", b.title());
            m.put("path", b.path());
            m.put("status", b.status());
            m.put("author", b.author());
            m.put("writable", b.writable());
            m.put("startLine", b.startLine());
            m.put("endLine", b.endLine());
            out.add(m);
        }
        return GSON.toJson(Map.of("noteKey", str(args, "noteKey"), "total", out.size(), "blocks", out));
    }

    private String propose(JsonObject args) {
        AiInbox.Proposal p = ctx.aiPropose(actor.get(), str(args, "noteKey"), str(args, "domain"), str(args, "topic"),
                str(args, "title"), str(args, "body"), str(args, "scope"), strings(args, "sources"));
        return GSON.toJson(Map.of("proposalId", p.id(), "state", "pending",
                "message", "已进人工审核队列，人采纳后才会写进笔记"));
    }

    private String updateBlock(JsonObject args) {
        return GSON.toJson(ctx.aiUpdateBlock(actor.get(), normalizeId(str(args, "id")),
                str(args, "title"), str(args, "body")));
    }

    private String appendBlock(JsonObject args) {
        return GSON.toJson(ctx.aiAppendBlock(actor.get(), str(args, "noteKey"), str(args, "domain"), str(args, "topic"),
                str(args, "title"), str(args, "body"), str(args, "scope"), strings(args, "sources")));
    }

    private String feedback(JsonObject args) {
        String blockId = normalizeId(str(args, "blockId"));
        ctx.aiFeedback(actor.get(), blockId, str(args, "verdict"), str(args, "comment"));
        return GSON.toJson(Map.of("ok", true, "blockId", blockId));
    }

    // ==================== 内部 ====================

    private static boolean writeEnabled() {
        return AppConfig.getInstance().getBoolean(ConfigKeys.MCP_WRITE_ENABLED);
    }

    /**
     * 文件形态 ku:xxx 与模型形态 ku_xxx 都认，裸 8 位后缀也补全。
     *
     * 二次切分段的 {@code #pN} 原样带着：块仓库会把它归回所属知识块，
     * 这里只校验前半截，免得 MCP 与 /api/ai/* 对同一个 ID 给出不同答案。
     */
    static String normalizeId(String id) {
        try {
            return BlockIdCodec.normalize(id);
        } catch (IllegalArgumentException e) {
            throw new WebException(400, e.getMessage());
        }
    }

    static String citeOf(String blockId) {
        return blockId != null && blockId.startsWith(BlockIdCodec.MODEL_PREFIX)
                ? BlockIdCodec.FILE_PREFIX + blockId.substring(BlockIdCodec.MODEL_PREFIX.length())
                : blockId;
    }

    private static Map<String, Object> text(String json) {
        return result(json, false);
    }

    private static Map<String, Object> error(String message) {
        return result(message == null ? "调用失败" : message, true);
    }

    private static Map<String, Object> result(String text, boolean isError) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("content", List.of(Map.of("type", "text", "text", text)));
        if (isError) {
            out.put("isError", true);
        }
        return out;
    }

    private static Map<String, Object> tool(String name, String description,
                                            Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("description", description);
        out.put("inputSchema", schema);
        return out;
    }

    @SafeVarargs
    private static Map<String, Object> props(Map.Entry<String, Object>... entries) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : entries) {
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    private static Map.Entry<String, Object> prop(String name, String type, String description) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", type);
        p.put("description", description);
        if ("array".equals(type)) {
            p.put("items", Map.of("type", "string"));
        }
        return Map.entry(name, p);
    }

    private static String str(JsonObject args, String name) {
        JsonElement e = args == null ? null : args.get(name);
        if (e == null || e.isJsonNull()) {
            return null;
        }
        String v = e.isJsonPrimitive() ? e.getAsString() : e.toString();
        return v.isBlank() ? null : v;
    }

    private static int intArg(JsonObject args, String name, int fallback) {
        JsonElement e = args == null ? null : args.get(name);
        if (e == null || e.isJsonNull()) {
            return fallback;
        }
        try {
            int v = e.getAsInt();
            return v > 0 ? v : fallback;
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    private static List<String> strings(JsonObject args, String name) {
        JsonElement e = args == null ? null : args.get(name);
        if (e == null || !e.isJsonArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonElement item : (JsonArray) e) {
            if (item.isJsonPrimitive()) {
                String v = item.getAsString();
                if (!v.isBlank()) {
                    out.add(v.strip());
                }
            }
        }
        return out;
    }
}