package com.gt.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.web.WebContext;
import com.gt.web.WebDtos.SaveRequest;
import com.gt.web.WebEvents;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MCP 的 JSON-RPC 外壳：握手、通知不回、错误码分层、写入工具的露出条件。
 *
 * 工具本身的语义在 {@link McpToolsTest}，这里只管协议形状——stdio 下抛异常就是进程退出，
 * 所以「任何失败都要变成一条能写回去的 JSON」是这层最要紧的性质。
 */
class McpServerTest {

    @TempDir
    Path tempDir;

    private WebEvents events;
    private WebContext ctx;
    private McpServer server;
    private String writeSnapshot;

    @BeforeEach
    void setUp() {
        events = new WebEvents();
        ctx = new WebContext(tempDir, events);
        server = new McpServer(ctx, "cursor");
        writeSnapshot = AppConfig.getInstance().getString(ConfigKeys.MCP_WRITE_ENABLED.key);
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, null);

        SaveRequest req = new SaveRequest();
        req.key = "mysql";
        req.desc = "MySQL 笔记";
        req.bodyMd = "# 部署\n\n先装包，再核对依赖与端口。\n";
        req.visibility = NoteDto.VISIBILITY_AI;
        req.domain = "数据库";
        req.topic = "MySQL";
        req.layer = NoteDto.LAYER_CURATED;
        ctx.createNote(req);
    }

    @AfterEach
    void tearDown() {
        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, writeSnapshot);
        ctx.close();
        events.close();
    }

    private JsonObject call(String method, String paramsJson) {
        String req = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"" + method + "\""
                + (paramsJson == null ? "" : ",\"params\":" + paramsJson) + "}";
        String out = server.handle(req);
        return JsonParser.parseString(out).getAsJsonObject();
    }

    private static List<String> toolNames(JsonObject toolsListResult) {
        return toolsListResult.getAsJsonArray("tools").asList().stream()
                .map(e -> e.getAsJsonObject().get("name").getAsString()).toList();
    }

    @Test
    @DisplayName("握手回固定协议版本与服务名，客户端自报的名字覆盖命令行给的 actor")
    void initializeReportsProtocolAndTakesClientName() {
        assertEquals("ai:cursor", server.actor(), "initialize 之前用命令行给的客户端名");

        JsonObject resp = call("initialize", "{\"protocolVersion\":\"2025-06-18\","
                + "\"clientInfo\":{\"name\":\"claude-code\",\"version\":\"1.2\"}}");

        assertEquals("2.0", resp.get("jsonrpc").getAsString());
        assertEquals(7, resp.get("id").getAsInt());
        JsonObject result = resp.getAsJsonObject("result");
        assertEquals(McpServer.PROTOCOL_VERSION, result.get("protocolVersion").getAsString(),
                "客户端报别的版本也按自己的回，工具形状在这几版之间没变");
        assertEquals(McpServer.SERVER_NAME, result.getAsJsonObject("serverInfo").get("name").getAsString());
        assertTrue(result.has("capabilities"));
        assertTrue(result.get("instructions").getAsString().contains("kb_search"));
        assertEquals("claude-code", server.clientName());
        assertEquals("ai:claude-code", server.actor());
    }

    @Test
    @DisplayName("没给客户端名时 actor 是 ai:unknown，检索日志里仍分得清人和 agent")
    void actorFallsBackToUnknown() {
        McpServer bare = new McpServer(ctx);
        assertEquals("ai:unknown", bare.actor());

        bare.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");
        assertEquals("ai:unknown", bare.actor(), "clientInfo 缺失时不该把名字清空");
    }

    @Test
    @DisplayName("通知一律不回：notifications/* 与没有 id 的请求都返回 null")
    void notificationsAreNeverAnswered() {
        assertNull(server.handle("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"));
        assertNull(server.handle("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{}}"));
        assertNull(server.handle("{\"jsonrpc\":\"2.0\",\"method\":\"ping\"}"), "没有 id 就是通知");
        assertNull(server.handle("{\"jsonrpc\":\"2.0\",\"id\":null,\"method\":\"ping\"}"));
    }

    @Test
    @DisplayName("ping 回空结果，id 原样带回去（字符串 id 也认）")
    void pingEchoesId() {
        JsonObject resp = call("ping", null);
        assertTrue(resp.has("result"));
        assertFalse(resp.has("error"));
        assertEquals(7, resp.get("id").getAsInt());

        JsonObject str = JsonParser.parseString(
                server.handle("{\"jsonrpc\":\"2.0\",\"id\":\"abc\",\"method\":\"ping\"}")).getAsJsonObject();
        assertEquals("abc", str.get("id").getAsString());
    }

    @Test
    @DisplayName("写入开关关着时只露四件只读工具加一件权限自述，开了才多出写入四件")
    void writeToolsAppearOnlyWhenEnabled() {
        List<String> readOnly = toolNames(call("tools/list", null).getAsJsonObject("result"));
        assertEquals(List.of("kb_search", "kb_get_block", "kb_list_topics", "kb_list_blocks", "kb_write_policy"),
                readOnly);

        AppConfig.getInstance().set(ConfigKeys.MCP_WRITE_ENABLED, "true");
        List<String> writable = toolNames(call("tools/list", null).getAsJsonObject("result"));
        assertEquals(readOnly.size() + 4, writable.size(), writable.toString());
        assertTrue(writable.contains("kb_propose_block"));
        assertTrue(writable.contains("kb_feedback"));
        assertTrue(writable.contains("kb_update_block"));
        assertTrue(writable.contains("kb_append_block"));
    }

    @Test
    @DisplayName("工具清单每一项都带 inputSchema，required 与描述齐全")
    void toolSchemasAreWellFormed() {
        for (var e : call("tools/list", null).getAsJsonObject("result").getAsJsonArray("tools")) {
            JsonObject tool = e.getAsJsonObject();
            String name = tool.get("name").getAsString();
            assertFalse(tool.get("description").getAsString().isBlank(), name);
            JsonObject schema = tool.getAsJsonObject("inputSchema");
            assertEquals("object", schema.get("type").getAsString(), name);
            assertTrue(schema.has("properties"), name);
            assertTrue(schema.has("required"), name);
        }
    }

    @Test
    @DisplayName("不支持的方法回 -32601，缺 method 回 -32600，都不是进程崩溃")
    void protocolErrorsUseStandardCodes() {
        assertEquals(-32601, call("resources/list", null).getAsJsonObject("error").get("code").getAsInt());
        assertEquals(-32600, JsonParser.parseString(
                server.handle("{\"jsonrpc\":\"2.0\",\"id\":1}")).getAsJsonObject()
                .getAsJsonObject("error").get("code").getAsInt());
        assertEquals(-32600, JsonParser.parseString(server.handle("[1,2,3]")).getAsJsonObject()
                .getAsJsonObject("error").get("code").getAsInt(), "批量数组不是单个对象");
    }

    @Test
    @DisplayName("坏 JSON 回 -32700，一行写坏不该让 stdio 连接断掉")
    void malformedJsonIsParseError() {
        JsonObject resp = JsonParser.parseString(server.handle("{\"method\":")).getAsJsonObject();
        assertEquals(-32700, resp.getAsJsonObject("error").get("code").getAsInt());
        assertTrue(resp.get("id").isJsonNull());
    }

    @Test
    @DisplayName("工具调用失败是 result.isError，不是协议错误——agent 才看得到失败原因")
    void toolFailureIsResultNotProtocolError() {
        JsonObject resp = call("tools/call", "{\"name\":\"kb_get_block\",\"arguments\":{\"id\":\"ku:aaaa2222\"}}");

        assertFalse(resp.has("error"), resp.toString());
        JsonObject result = resp.getAsJsonObject("result");
        assertTrue(result.get("isError").getAsBoolean(), result.toString());
        String text = result.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
        assertTrue(text.contains("不存在"), text);
    }

    @Test
    @DisplayName("未知工具名同样走 isError，参数缺省按空对象处理")
    void unknownToolAndMissingArguments() {
        JsonObject unknown = call("tools/call", "{\"name\":\"kb_delete_note\"}").getAsJsonObject("result");
        assertTrue(unknown.get("isError").getAsBoolean());
        assertTrue(unknown.getAsJsonArray("content").get(0).getAsJsonObject().get("text")
                .getAsString().contains("未知工具"));

        JsonObject topics = call("tools/call", "{\"name\":\"kb_list_topics\"}").getAsJsonObject("result");
        assertFalse(topics.has("isError"), topics.toString());
        JsonObject payload = JsonParser.parseString(
                topics.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString()).getAsJsonObject();
        assertEquals(1, payload.get("noteCount").getAsInt());
    }
}