package com.gt.web;

import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import com.gt.kb.repo.SearchLog;
import com.gt.mcp.McpServer;
import com.gt.web.WebDtos.AiAppendRequest;
import com.gt.web.WebDtos.AiGrantRequest;
import com.gt.web.WebDtos.AiUpdateRequest;
import com.gt.web.WebDtos.BlockAttrsRequest;
import com.gt.web.WebDtos.BlockRollbackRequest;
import com.gt.web.WebDtos.ConfigRequest;
import com.gt.web.WebDtos.LoginRequest;
import com.gt.web.WebDtos.MasterVerifyRequest;
import com.gt.web.WebDtos.OkResponse;
import com.gt.web.WebDtos.PasswordChangeRequest;
import com.gt.web.WebDtos.PickRequest;
import com.gt.web.WebDtos.SaveRequest;
import com.gt.web.WebDtos.WebException;
import com.sun.net.httpserver.HttpExchange;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 接口注册与鉴权。除登录/首次设置外，全部接口都要会话 cookie。
 * 私密笔记的加解密不在这些接口里：它们只搬运密文与包裹字段。
 */
public final class WebRoutes {

    private static final Logger logger = LogManager.getLogger(WebRoutes.class);

    private final WebContext ctx;
    private final WebHttp.Router router = new WebHttp.Router();
    /** 内嵌 MCP 的服务端：客户端名在 initialize 时记下，后续请求共用，actor 才连得起来。 */
    private final McpServer mcp;

    public WebRoutes(WebContext ctx) {
        this.ctx = ctx;
        this.mcp = new McpServer(ctx);
        register();
    }

    public boolean dispatch(HttpExchange ex) throws Exception {
        return router.dispatch(ex);
    }

    private void register() {
        // ===== 认证 =====
        router.get("/api/auth/status", (ex, p) -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("authenticated", ctx.auth().isAuthenticated(ex));
            out.put("setupRequired", ctx.auth().setupRequired());
            out.put("loopback", ctx.auth().isLoopback(ex));
            out.put("masterPasswordSet", AppConfig.getInstance().isMasterPasswordSet());
            out.put("passwordMinLength", WebAuth.minPasswordLength());
            WebHttp.json(ex, 200, out);
        });

        router.post("/api/auth/setup", (ex, p) -> {
            LoginRequest req = WebHttp.bodyAs(ex, LoginRequest.class);
            ctx.auth().setupPassword(ex, WebAuth.charsOf(req.password));
            String token = ctx.auth().login(ex, WebAuth.charsOf(req.password));
            ex.getResponseHeaders().add("Set-Cookie",
                    ctx.auth().cookieHeader(ex, token, ttlSeconds()));
            WebHttp.json(ex, 200, new OkResponse(true, "登录口令已设置"));
        });

        router.post("/api/auth/login", (ex, p) -> {
            LoginRequest req = WebHttp.bodyAs(ex, LoginRequest.class);
            String token = ctx.auth().login(ex, WebAuth.charsOf(req.password));
            ex.getResponseHeaders().add("Set-Cookie", ctx.auth().cookieHeader(ex, token, ttlSeconds()));
            WebHttp.json(ex, 200, new OkResponse(true, "登录成功"));
        });

        router.post("/api/auth/logout", (ex, p) -> {
            ctx.auth().logout(WebHttp.cookies(ex).get(WebAuth.COOKIE));
            ex.getResponseHeaders().add("Set-Cookie", ctx.auth().expiredCookieHeader(ex));
            WebHttp.json(ex, 200, new OkResponse(true, "已退出"));
        });

        // ===== 笔记 =====
        router.get("/api/notes", (ex, p) -> {
            boolean deleted = "true".equalsIgnoreCase(WebHttp.param(ex, "deleted", "false"));
            WebHttp.json(ex, 200, ctx.listNotes(deleted));
        });

        router.post("/api/notes", (ex, p) -> {
            SaveRequest req = WebHttp.bodyAs(ex, SaveRequest.class);
            WebHttp.json(ex, 201, ctx.createNote(req));
        });

        router.get("/api/notes/{key}", (ex, p) -> WebHttp.json(ex, 200, ctx.getNote(p.get("key"))));

        router.put("/api/notes/{key}", (ex, p) -> {
            SaveRequest req = WebHttp.bodyAs(ex, SaveRequest.class);
            WebHttp.json(ex, 200, ctx.saveNote(p.get("key"), req));
        });

        router.delete("/api/notes/{key}", (ex, p) -> WebHttp.json(ex, 200, ctx.deleteNote(p.get("key"))));

        router.post("/api/notes/{key}/restore", (ex, p) -> WebHttp.json(ex, 200, ctx.restoreNote(p.get("key"))));

        router.get("/api/notes/{key}/blocks", (ex, p) -> WebHttp.json(ex, 200, ctx.blocks(p.get("key"))));

        router.post("/api/notes/{key}/guess", (ex, p) -> WebHttp.json(ex, 200, ctx.guess(p.get("key"))));

        router.post("/api/notes/{key}/assets", (ex, p) -> {
            String name = WebHttp.param(ex, "name", "");
            byte[] data = WebHttp.bodyBytes(ex, WebHttp.MAX_ASSET);
            if (data.length == 0) {
                throw new WebException(400, "上传内容为空");
            }
            WebHttp.json(ex, 200, ctx.saveAsset(p.get("key"), name, data));
        });

        router.get("/api/notes/{key}/assets/{name}", (ex, p) -> {
            byte[] data = ctx.readAsset(p.get("key"), p.get("name"));
            String name = p.get("name").toLowerCase(java.util.Locale.ROOT);
            String type = name.endsWith(".png") ? "image/png"
                    : name.endsWith(".jpg") || name.endsWith(".jpeg") ? "image/jpeg"
                    : name.endsWith(".gif") ? "image/gif"
                    : name.endsWith(".webp") ? "image/webp"
                    : name.endsWith(".svg") ? "image/svg+xml" : "application/octet-stream";
            WebHttp.bytes(ex, 200, type, data, "private, max-age=86400");
        });

        // ===== 块 / 目录 / 分类 =====
        router.get("/api/blocks/{blockId}", (ex, p) -> WebHttp.json(ex, 200, ctx.block(p.get("blockId"))));
        router.post("/api/blocks/{blockId}/sensitivity", (ex, p) -> {
            String level = WebHttp.param(ex, "level", "");
            WebHttp.json(ex, 200, level.isEmpty()
                    ? ctx.setBlockSensitivity(p.get("blockId"),
                            !"false".equalsIgnoreCase(WebHttp.param(ex, "secret", "true")))
                    : ctx.setBlockSensitivityLevel(p.get("blockId"), level));
        });
        router.get("/api/notes/{key}/sensitive-scan", (ex, p) -> WebHttp.json(ex, 200,
                ctx.scanSensitive(p.get("key"))));
        router.post("/api/blocks/{blockId}/status", (ex, p) -> WebHttp.json(ex, 200,
                ctx.setBlockStatus(p.get("blockId"), WebHttp.param(ex, "status", ""))));
        router.post("/api/blocks/{blockId}/attrs", (ex, p) -> {
            BlockAttrsRequest req = WebHttp.bodyAs(ex, BlockAttrsRequest.class);
            WebHttp.json(ex, 200, ctx.setBlockAttributes(p.get("blockId"), req));
        });
        router.get("/api/blocks/{blockId}/history", (ex, p) ->
                WebHttp.json(ex, 200, ctx.blockHistory(p.get("blockId"))));
        router.post("/api/blocks/{blockId}/rollback", (ex, p) -> {
            BlockRollbackRequest req = WebHttp.bodyAs(ex, BlockRollbackRequest.class);
            WebHttp.json(ex, 200, ctx.rollbackBlock(p.get("blockId"), req.historyId));
        });
        router.get("/api/tree", (ex, p) -> WebHttp.json(ex, 200, ctx.tree()));
        router.get("/api/taxonomy", (ex, p) -> WebHttp.json(ex, 200, ctx.taxonomyDto()));

        // ===== 知识库体检 =====
        // 报告带全库块标题与分布，只给登录会话；agent 令牌进不了 /api/kb/。
        router.get("/api/kb/health", (ex, p) -> WebHttp.json(ex, 200, ctx.kbHealth()));
        router.post("/api/kb/health", (ex, p) -> WebHttp.json(ex, 200, ctx.generateKbHealth()));

        // ===== AI 写入授权（只给登录会话：agent 不能给自己发权限，所以刻意不放在 /api/ai/ 下） =====
        router.get("/api/kb/ai-grants", (ex, p) -> WebHttp.json(ex, 200, ctx.aiGrants()));
        router.post("/api/kb/ai-grants", (ex, p) -> {
            AiGrantRequest req = WebHttp.bodyAs(ex, AiGrantRequest.class);
            WebHttp.json(ex, 200, ctx.grantAiWrite(req.kind(), req.target(), req.reason(), req.days()));
        });
        router.delete("/api/kb/ai-grants", (ex, p) -> WebHttp.json(ex, 200,
                ctx.revokeAiWrite(WebHttp.param(ex, "kind", "note"), WebHttp.param(ex, "target", ""))));

        // ===== 检索 =====
        router.get("/api/search", (ex, p) -> {
            Map<String, String> q = WebHttp.query(ex);
            WebHttp.json(ex, 200, ctx.search(q.get("q"), q.getOrDefault("tier", "human"), q));
        });
        router.post("/api/search/pick", (ex, p) -> {
            PickRequest req = WebHttp.bodyAs(ex, PickRequest.class);
            WebHttp.json(ex, 200, ctx.recordPick(req));
        });
        router.get("/api/suggest", (ex, p) -> WebHttp.json(ex, 200, ctx.suggest(WebHttp.param(ex, "prefix", ""))));
        router.get("/api/suggest-blocks", (ex, p) ->
                WebHttp.json(ex, 200, ctx.suggestBlocks(WebHttp.param(ex, "q", ""))));

        // ===== 配置 / 同步 / 索引 =====
        router.get("/api/config", (ex, p) -> WebHttp.json(ex, 200, ctx.config()));
        // 机密项在 /api/config 里只剩掩码，真值单独取；agent 令牌进不了这条（不在 WebMain 白名单里）。
        router.get("/api/config/secret", (ex, p) -> WebHttp.json(ex, 200,
                ctx.revealSecret(WebHttp.param(ex, "key", ""))));
        router.put("/api/config", (ex, p) -> {
            ConfigRequest req = WebHttp.bodyAs(ex, ConfigRequest.class);
            WebHttp.json(ex, 200, Map.of("ok", true, "needsReindex", ctx.updateConfig(req)));
        });

        // ===== 主密码 =====
        // 盐值与「派生出的校验值对不对」各走一条：/api/config 不再带出校验值，
        // 免得任何一个已登录的标签页都能顺手拉走一份离线爆破的判据。
        router.get("/api/master/params", (ex, p) -> WebHttp.json(ex, 200, ctx.masterParams()));
        router.post("/api/master/verify", (ex, p) -> {
            MasterVerifyRequest req = WebHttp.bodyAs(ex, MasterVerifyRequest.class);
            WebHttp.json(ex, 200, ctx.masterVerify(req.verifier));
        });

        router.post("/api/auth/password", (ex, p) -> {
            PasswordChangeRequest req = WebHttp.bodyAs(ex, PasswordChangeRequest.class);
            ctx.auth().changePassword(ex, WebAuth.charsOf(req.currentPassword), WebAuth.charsOf(req.newPassword));
            ex.getResponseHeaders().add("Set-Cookie", ctx.auth().expiredCookieHeader(ex));
            WebHttp.json(ex, 200, new OkResponse(true, "登录口令已修改，请用新口令重新登录"));
        });

        router.get("/api/sync/status", (ex, p) -> WebHttp.json(ex, 200, ctx.syncStatus()));
        router.post("/api/sync/upload", (ex, p) -> WebHttp.json(ex, 200, ctx.syncUpload()));
        router.post("/api/sync/pull", (ex, p) -> WebHttp.json(ex, 200, ctx.syncPull()));

        router.get("/api/index/status", (ex, p) -> WebHttp.json(ex, 200, ctx.indexer().status()));
        router.post("/api/index/reconnect", (ex, p) -> {
            boolean ok = ctx.indexer().reconnect();
            WebHttp.json(ex, 200, new OkResponse(ok,
                    ok ? "索引已接上，混合检索恢复" : "还是没接上：" + ctx.indexer().status().get("message")));
        });
        router.post("/api/index/rebuild", (ex, p) -> {
            boolean started = ctx.indexer().rebuild(ctx.noteService().getFileStorage().getNotesDir());
            Map<String, Object> st = ctx.indexer().status();
            String why = started ? "已开始重建索引"
                    : Boolean.TRUE.equals(st.get("rebuilding")) ? "已有一次重建在跑，等它结束"
                    : "没能开始重建：" + st.get("message");
            WebHttp.json(ex, 202, new OkResponse(started, why));
        });

        router.get("/api/system", (ex, p) -> WebHttp.json(ex, 200, ctx.system()));
        router.get("/api/events", (ex, p) -> ctx.events().attach(ex, ctx.hello()));

        // ===== AI 作用域只读（agent 令牌与登录会话都能用，判定同一套） =====
        router.get("/api/ai/search", (ex, p) -> {
            Map<String, String> q = WebHttp.query(ex);
            WebHttp.json(ex, 200, ctx.aiSearch(q.get("q"), q, actorOf(ex)));
        });
        router.get("/api/ai/blocks/{blockId}", (ex, p) -> WebHttp.json(ex, 200, ctx.aiBlock(p.get("blockId"))));
        router.get("/api/ai/topics", (ex, p) -> WebHttp.json(ex, 200, ctx.aiTopics()));
        router.get("/api/ai/notes/{key}/blocks", (ex, p) -> WebHttp.json(ex, 200, ctx.aiBlocks(p.get("key"))));
        router.get("/api/ai/write-policy", (ex, p) -> WebHttp.json(ex, 200, ctx.aiWritePolicy()));

        // ===== AI 直接写入（agent 令牌可用；能不能写由归属与授权判定，不是由令牌判定） =====
        router.post("/api/ai/blocks/{blockId}/body", (ex, p) -> {
            AiUpdateRequest req = WebHttp.bodyAs(ex, AiUpdateRequest.class);
            WebHttp.json(ex, 200, ctx.aiUpdateBlock(actorOf(ex), p.get("blockId"), req.title(), req.body()));
        });
        router.post("/api/ai/notes/{key}/blocks", (ex, p) -> {
            AiAppendRequest req = WebHttp.bodyAs(ex, AiAppendRequest.class);
            WebHttp.json(ex, 200, ctx.aiAppendBlock(actorOf(ex), p.get("key"), req.domain(), req.topic(),
                    req.title(), req.body(), req.scope(), req.sources()));
        });

        // ===== AI 提议与反馈的人工审核（只给登录会话，agent 令牌进不来） =====
        router.get("/api/ai/overview", (ex, p) -> WebHttp.json(ex, 200, ctx.aiOverview()));
        router.get("/api/ai/proposals", (ex, p) -> WebHttp.json(ex, 200, ctx.proposals()));
        router.post("/api/ai/proposals/{id}/accept", (ex, p) -> WebHttp.json(ex, 200,
                ctx.acceptProposal(p.get("id"), WebHttp.param(ex, "noteKey", ""))));
        router.post("/api/ai/proposals/{id}/reject", (ex, p) -> WebHttp.json(ex, 200, ctx.rejectProposal(p.get("id"))));
        router.get("/api/ai/feedback", (ex, p) -> WebHttp.json(ex, 200,
                ctx.feedback(limitParam(ex), WebHttp.param(ex, "verdict", ""))));
    }

    private static int limitParam(HttpExchange ex) {
        try {
            return Math.max(1, Math.min(1000, Integer.parseInt(WebHttp.param(ex, "limit", "100"))));
        } catch (NumberFormatException e) {
            return 100;
        }
    }

    /**
     * 内嵌 MCP 端点：POST /mcp，一条 JSON-RPC 请求一条回应，通知回 202 空体。
     *
     * 与独立 stdio 进程共用 {@link McpServer}，工具与判定完全一致；区别只是这一端
     * 与网页端共享索引（可能是可写的），而 stdio 端永远只读。
     * 写入类工具在这里同样受 mcp.write.enabled 管，agent 令牌本身只放开 /api/ai/ 的 GET。
     */
    public void dispatchMcp(HttpExchange ex) throws Exception {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            WebHttp.error(ex, 405, "MCP 端点只接受 POST（一条 JSON-RPC 请求一条回应）");
            return;
        }
        String response = mcp.handle(WebHttp.body(ex));
        if (response == null) {
            WebHttp.empty(ex, 202);
        } else {
            WebHttp.text(ex, 200, "application/json; charset=utf-8", response);
        }
    }

    /** 检索日志里的 actor：登录会话是人，agent 令牌按 client 参数分辨是哪个脚本/客户端。 */
    private String actorOf(HttpExchange ex) {
        if (!ctx.auth().isAgent(ex)) {
            return SearchLog.ACTOR_HUMAN;
        }
        String client = WebHttp.param(ex, "client", "rest").replaceAll("[^A-Za-z0-9._-]", "");
        return SearchLog.ACTOR_AI_PREFIX + (client.isEmpty() ? "rest" : client);
    }

    private static long ttlSeconds() {
        return AppConfig.getInstance().getInt(ConfigKeys.WEB_SESSION_TTL) * 60L;
    }

    /** 统一异常出口：业务异常带状态码，其余按类型归并，堆栈只进日志不进响应。 */
    public void handleFailure(HttpExchange ex, Exception e) {
        try {
            if (e instanceof WebException we) {
                WebHttp.error(ex, we.status, we.getMessage());
            } else if (e instanceof IllegalArgumentException) {
                WebHttp.error(ex, 400, e.getMessage());
            } else if (e instanceof IllegalStateException) {
                WebHttp.error(ex, 409, e.getMessage());
            } else if (e instanceof IOException) {
                WebHttp.error(ex, 400, e.getMessage());
            } else {
                logger.error("[Web] 接口异常 {} {}: {}", ex.getRequestMethod(), ex.getRequestURI(), e.getMessage(), e);
                WebHttp.error(ex, 500, "服务器内部错误: " + e.getClass().getSimpleName());
            }
        } catch (IOException ignored) {
            // 客户端已断开
        }
    }
}