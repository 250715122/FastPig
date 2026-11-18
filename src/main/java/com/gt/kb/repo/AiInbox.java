package com.gt.kb.repo;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import com.gt.kb.id.BlockIdCodec;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/**
 * AI 提议收件箱：{@code <数据目录>/ai-inbox.jsonl}，一行一条待人工审核的新知识。
 *
 * 人工创建的知识默认只给 AI 读，往那里沉淀就走这里：提议不碰笔记，人在网页端点「采纳」时才落盘。
 * （AI 自己创建的块、或人点名授权过的笔记/块，另有直接改写与追加的通道，见 {@code WebContext.canWrite}。）
 * 放文件而不是直接写笔记，是因为独立 MCP 进程可能只读打开了索引（写锁在桌面端），
 * 那时笔记能落盘但差量索引会被跳过；收件箱与索引无关，采纳时才走正常的保存与差量索引路径。
 *
 * 采纳或驳回都会把这一行从文件里摘掉：队列里只留还没决定的，决定本身留在日志与笔记里
 * （被采纳的块带 {@code author=ai}，那就是它的出处）。
 */
public final class AiInbox {

    private static final Logger logger = LogManager.getLogger(AiInbox.class);
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final SecureRandom RANDOM = new SecureRandom();

    public static final String FILE_NAME = "ai-inbox.jsonl";

    /** 上限都走配置（设置页「AI 接口」），默认值见 {@link ConfigKeys}。 */
    public static int maxPending() {
        return AppConfig.getInstance().getInt(ConfigKeys.KB_AI_INBOX_MAX_PENDING);
    }

    public static int maxTitle() {
        return AppConfig.getInstance().getInt(ConfigKeys.KB_AI_INBOX_MAX_TITLE);
    }

    public static int maxBody() {
        return AppConfig.getInstance().getInt(ConfigKeys.KB_AI_INBOX_MAX_BODY);
    }

    /** 一条提议。noteKey 为空表示按 domain/topic 找目标笔记，采纳时才定。 */
    public record Proposal(String id, long ts, String actor, String noteKey, String domain, String topic,
                           String title, String body, String scope, List<String> sources) {
    }

    private final Path file;

    public AiInbox(Path baseDir) {
        this.file = baseDir.resolve(FILE_NAME);
    }

    public Path file() {
        return file;
    }

    /** 追加一条提议，返回带 ID 与时间戳的完整记录。 */
    public synchronized Proposal add(String actor, String noteKey, String domain, String topic,
                                     String title, String body, String scope, List<String> sources) {
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("提议缺少标题");
        }
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("提议缺少正文");
        }
        int maxTitle = maxTitle();
        if (title.length() > maxTitle) {
            throw new IllegalArgumentException("标题过长（上限 " + maxTitle + " 字）");
        }
        int maxBody = maxBody();
        if (body.length() > maxBody) {
            throw new IllegalArgumentException("正文过长（上限 " + maxBody + " 字），请拆成几条提议");
        }
        List<Proposal> pending = list();
        if (pending.size() >= maxPending()) {
            throw new IllegalStateException("待审提议已有 " + pending.size() + " 条，先处理一些再提");
        }
        Proposal p = new Proposal(newId(), System.currentTimeMillis(),
                actor == null || actor.isBlank() ? SearchLog.ACTOR_AI_PREFIX + "unknown" : actor,
                blankToNull(noteKey), blankToNull(domain), blankToNull(topic),
                title.strip(), body.strip(), blankToNull(scope),
                sources == null ? List.of() : List.copyOf(sources));
        try {
            Files.writeString(file, GSON.toJson(p) + "\n", StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException("写入收件箱失败: " + e.getMessage(), e);
        }
        logger.info("[AI] 收到提议 {} actor={} 目标={}", p.id(), p.actor(),
                p.noteKey() != null ? p.noteKey() : p.domain() + "/" + p.topic());
        return p;
    }

    /** 全部待审提议，新的在前。坏行跳过：一条手写坏的行不该让整个队列打不开。 */
    public synchronized List<Proposal> list() {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        List<Proposal> out = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    Proposal p = GSON.fromJson(line, Proposal.class);
                    if (p != null && p.id() != null && !p.id().isBlank()) {
                        out.add(p);
                    }
                } catch (RuntimeException e) {
                    logger.warn("[AI] 收件箱有一行读不出来，已跳过: {}", e.getMessage());
                }
            }
        } catch (IOException e) {
            logger.warn("[AI] 读取收件箱失败: {}", e.getMessage());
            return List.of();
        }
        out.sort((a, b) -> Long.compare(b.ts(), a.ts()));
        return out;
    }

    public synchronized Proposal find(String id) {
        for (Proposal p : list()) {
            if (p.id().equals(id)) {
                return p;
            }
        }
        return null;
    }

    /**
     * 摘掉一条提议并返回它；不存在返回 null。
     *
     * 采纳与驳回都走这里：先摘再落盘，落盘失败时人还能在队列里看到它重来一次，
     * 反过来（先落盘再摘）失败就会留下一个已经采纳却还在待审里的重复项。
     */
    public synchronized Proposal take(String id) {
        List<Proposal> pending = list();
        Proposal found = null;
        StringBuilder keep = new StringBuilder();
        for (Proposal p : pending) {
            if (p.id().equals(id)) {
                found = p;
            } else {
                keep.append(GSON.toJson(p)).append('\n');
            }
        }
        if (found == null) {
            return null;
        }
        rewrite(keep.toString());
        return found;
    }

    /** 采纳失败时把提议放回去，避免一次落盘异常就把 agent 提的内容弄丢。 */
    public synchronized void restore(Proposal p) {
        if (p == null || find(p.id()) != null) {
            return;
        }
        try {
            Files.writeString(file, GSON.toJson(p) + "\n", StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) {
            logger.error("[AI] 提议 {} 放回队列失败: {}", p.id(), e.getMessage());
        }
    }

    private void rewrite(String content) {
        try {
            if (content.isEmpty()) {
                Files.deleteIfExists(file);
            } else {
                Files.writeString(file, content, StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            throw new IllegalStateException("更新收件箱失败: " + e.getMessage(), e);
        }
    }

    private static String newId() {
        StringBuilder sb = new StringBuilder("p_");
        for (int i = 0; i < BlockIdCodec.ID_LENGTH; i++) {
            sb.append(BlockIdCodec.ALPHABET.charAt(RANDOM.nextInt(BlockIdCodec.ALPHABET.length())));
        }
        return sb.toString();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}