package com.gt.mcp;

import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import com.gt.web.WebContext;
import com.gt.web.WebEvents;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * 独立 MCP 进程（stdio）：Cursor 等客户端按命令行拉起，只读打开笔记与索引。
 *
 * 启动：java -cp FastPig.jar com.gt.mcp.McpMain --base=数据目录 --client=cursor
 * 与桌面端/网页端同时运行也不抢写锁：索引只读接入，读对端最近一次提交的那一份。
 *
 * stdout 是 JSON-RPC 协议通道，混进任何一行日志都会让客户端解析失败并断开。
 * 因此这里做两件事：日志配置换成 log4j2-mcp.xml（Console 走 SYSTEM_ERR），
 * 并把 System.out 整体改指到 stderr——第三方库里的 println 也一并挡住。
 */
public final class McpMain {

    static {
        // 必须在任何 LogManager.getLogger 之前生效，所以放在静态块的第一条
        System.setProperty("log4j2.configurationFile", "log4j2-mcp.xml");
        System.setProperty("java.awt.headless", "true");
    }

    public static void main(String[] args) throws Exception {
        PrintStream protocol = System.out;
        System.setOut(System.err);

        Options opts = Options.parse(args);
        if (opts.baseDir != null) {
            System.setProperty("user.dir", opts.baseDir.toAbsolutePath().toString());
        }
        Path baseDir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        if (!AppConfig.getInstance().getBoolean(ConfigKeys.MCP_ENABLED)) {
            System.err.println("[MCP] mcp.enabled=false，先在设置页「AI 接口」里启用，再重启本进程");
            System.exit(2);
        }

        WebEvents events = new WebEvents();
        WebContext ctx = new WebContext(baseDir, events);
        ctx.bootReadOnly();
        McpServer server = new McpServer(ctx, opts.client);
        System.err.println("[MCP] 启动，数据目录=" + baseDir + "，actor=" + server.actor());

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            events.close();
            ctx.close();
        }, "MCP-Shutdown"));

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        PrintWriter out = new PrintWriter(new OutputStreamWriter(protocol, StandardCharsets.UTF_8), true);
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }
            String response = server.handle(line);
            if (response != null) {
                out.println(response);
                out.flush();
            }
        }
        events.close();
        ctx.close();
    }

    private static final class Options {
        Path baseDir;
        String client;

        static Options parse(String[] args) {
            Options o = new Options();
            for (String arg : args) {
                if (arg.startsWith("--base=")) {
                    o.baseDir = Path.of(arg.substring(7));
                } else if (arg.startsWith("--client=")) {
                    o.client = arg.substring(9);
                } else if (arg.equals("--help") || arg.equals("-h")) {
                    System.err.println("用法: java -cp FastPig.jar com.gt.mcp.McpMain [--base=数据目录] [--client=名字]");
                    System.exit(0);
                }
            }
            return o;
        }
    }

    private McpMain() {
    }
}