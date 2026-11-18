package com.gt.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import com.gt.web.WebContext;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * MCP 的 JSON-RPC 最小子集：initialize / ping / tools/list / tools/call，通知一律不回。
 *
 * 不引官方 SDK：它带来的依赖与传输抽象远超这里需要的四个方法，而 stdio 与内嵌 HTTP
 * 两种入口共用同一个 handle(String) 就够了。协议版本固定 2024-11-05（Cursor 等客户端
 * 都支持），客户端报别的版本时按自己的版本回，工具形状在这几版之间没有变化。
 */
public final class McpServer {

    private static final Logger logger = LogManager.getLogger(McpServer.class);
    // serializeNulls：解析失败时拿不到请求 id，JSON-RPC 要求这时响应里必须有 "id": null，
    // 而 Gson 默认会把 null 成员整个丢掉，客户端就没法把这条错误对上自己发的请求。
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    public static final String PROTOCOL_VERSION = "2024-11-05";
    public static final String SERVER_NAME = "fastpig-kb";

    private final WebContext ctx;
    private final McpTools tools;
    /** 客户端自报的名字，进检索日志的 actor；initialize 之前算 unknown。 */
    private volatile String clientName = "unknown";

    public McpServer(WebContext ctx) {
        this(ctx, null);
    }

    /** @param initialClientName 命令行给的客户端名，initialize 自报的名字会覆盖它 */
    public McpServer(WebContext ctx, String initialClientName) {
        this.ctx = ctx;
        if (initialClientName != null && !initialClientName.isBlank()) {
            this.clientName = initialClientName.strip();
        }
        this.tools = new McpTools(ctx, this::actor);
    }

    public String actor() {
        return com.gt.kb.repo.SearchLog.ACTOR_AI_PREFIX + clientName;
    }

    public String clientName() {
        return clientName;
    }

    /**
     * 处理一条请求，返回要写回去的 JSON；通知（无需回应）返回 null。
     *
     * 任何内部异常都转成 JSON-RPC error 而不是往外抛：stdio 下抛出去就是进程退出，
     * 客户端只会看到连接断了，不知道哪一步出的问题。
     */
    public String handle(String requestJson) {
        JsonElement id = null;
        try {
            JsonElement parsed = JsonParser.parseString(requestJson);
            if (!parsed.isJsonObject()) {
                return GSON.toJson(error(null, -32600, "只接受单个 JSON-RPC 对象"));
            }
            JsonObject req = parsed.getAsJsonObject();
            id = req.get("id");
            String method = req.has("method") && req.get("method").isJsonPrimitive()
                    ? req.get("method").getAsString() : null;
            if (method == null) {
                return GSON.toJson(error(id, -32600, "缺少 method"));
            }
            if (method.startsWith("notifications/")) {
                return null;
            }
            if (id == null || id.isJsonNull()) {
                // 带 method 却没有 id 的是通知，同样不回
                return null;
            }
            JsonObject params = req.has("params") && req.get("params").isJsonObject()
                    ? req.getAsJsonObject("params") : new JsonObject();
            Object result = switch (method) {
                case "initialize" -> initialize(params);
                case "ping" -> new LinkedHashMap<String, Object>();
                case "tools/list" -> Map.of("tools", tools.list());
                case "tools/call" -> {
                    awaitIndex();
                    yield tools.call(str(params, "name"),
                            params.has("arguments") && params.get("arguments").isJsonObject()
                                    ? params.getAsJsonObject("arguments") : new JsonObject());
                }
                default -> null;
            };
            if (result == null) {
                return GSON.toJson(error(id, -32601, "不支持的方法: " + method));
            }
            return GSON.toJson(response(id, result));
        } catch (JsonSyntaxException e) {
            return GSON.toJson(error(id, -32700, "JSON 解析失败: " + e.getMessage()));
        } catch (Exception e) {
            logger.error("[MCP] 处理请求失败: {}", e.getMessage(), e);
            return GSON.toJson(error(id, -32603, "内部错误: " + e.getClass().getSimpleName()));
        }
    }

    /**
     * 第一次 tools/call 可能早于模型加载完成，等一小会儿再答。
     *
     * 不等的话 agent 拿到的是一个 available=false 的空结果，多半就据此认为「知识库里没有」，
     * 而实际上只是这一进程还没热起来。上限由 {@code mcp.index.wait.seconds} 决定（默认 20 秒，0=不等），
     * 超了照样答，把状态原样告诉对方。
     */
    private void awaitIndex() {
        long waitMs = AppConfig.getInstance().getInt(ConfigKeys.MCP_INDEX_WAIT_SECONDS) * 1000L;
        long deadline = System.currentTimeMillis() + waitMs;
        while (System.currentTimeMillis() < deadline) {
            if (!"loading".equals(String.valueOf(ctx.indexer().status().get("state")))) {
                return;
            }
            try {
                Thread.sleep(200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private Map<String, Object> initialize(JsonObject params) {
        JsonObject info = params.has("clientInfo") && params.get("clientInfo").isJsonObject()
                ? params.getAsJsonObject("clientInfo") : null;
        String name = info == null ? null : str(info, "name");
        if (name != null && !name.isBlank()) {
            clientName = name.strip();
        }
        logger.info("[MCP] 客户端接入: {}，actor={}", clientName, actor());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("protocolVersion", PROTOCOL_VERSION);
        out.put("capabilities", Map.of("tools", Map.of()));
        out.put("serverInfo", Map.of("name", SERVER_NAME, "version", "1.0.0"));
        out.put("instructions", "FastPig 个人知识库。只返回主人明确开放给 AI 的块（visibility=ai），"
                + "敏感块与已废弃块一律不可见。回答涉及本机环境、内部约定、历史踩坑时先 kb_search，"
                + "引用结论附 cite（ku: 开头的块 ID）。中文查不到换英文关键词再试。"
                + "要沉淀新知识用 kb_propose_block 提议，由人审核采纳；不要提议口令与密钥。");
        return out;
    }

    private static Map<String, Object> response(JsonElement id, Object result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("result", result);
        return out;
    }

    private static Map<String, Object> error(JsonElement id, int code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("error", Map.of("code", code, "message", message == null ? "未知错误" : message));
        return out;
    }

    private static String str(JsonObject obj, String name) {
        JsonElement e = obj.get(name);
        return e == null || !e.isJsonPrimitive() ? null : e.getAsString();
    }
}