package com.gt.kb.repo;

import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AI 提议收件箱：全部跑在 @TempDir 上，不碰真实数据目录里的 ai-inbox.jsonl。
 */
class AiInboxTest {

    @TempDir
    Path tempDir;

    private AiInbox inbox() {
        return new AiInbox(tempDir);
    }

    private AiInbox.Proposal add(AiInbox inbox, String title) {
        return inbox.add("ai:cursor", "mysql", "数据库", "MySQL", title, "正文 " + title, "生产 MySQL 8.0",
                List.of("会话结论"));
    }

    @Test
    @DisplayName("一条提议落一行 JSONL，字段与来源都留得下")
    void appendsOneLinePerProposal() throws Exception {
        AiInbox inbox = inbox();
        AiInbox.Proposal p = add(inbox, "慢查询定位");

        assertTrue(p.id().startsWith("p_"), p.id());
        assertEquals(10, p.id().length(), p.id());
        assertTrue(p.ts() > 0);
        assertEquals("ai:cursor", p.actor());
        assertEquals("mysql", p.noteKey());
        assertEquals(List.of("会话结论"), p.sources());
        assertEquals(p, inbox.find(p.id()));

        Path file = tempDir.resolve(AiInbox.FILE_NAME);
        assertEquals(1, Files.readAllLines(file, StandardCharsets.UTF_8).size());
        assertEquals(p, inbox.list().get(0));
    }

    @Test
    @DisplayName("空白可选字段归一成 null，正文与标题去掉首尾空白")
    void normalizesBlankFields() {
        AiInbox inbox = inbox();
        AiInbox.Proposal p = inbox.add(null, "  ", "", null, "  标题  ", "  正文  ", "   ", null);

        assertNull(p.noteKey());
        assertNull(p.domain());
        assertNull(p.topic());
        assertNull(p.scope());
        assertEquals(List.of(), p.sources());
        assertEquals("标题", p.title());
        assertEquals("正文", p.body());
        assertEquals(SearchLog.ACTOR_AI_PREFIX + "unknown", p.actor(), "actor 缺省也要能归因到 AI");
    }

    @Test
    @DisplayName("新的在前：人先审最近提的")
    void listsNewestFirst() throws Exception {
        AiInbox inbox = inbox();
        AiInbox.Proposal first = add(inbox, "第一条");
        backdate(first.id(), 5_000);
        AiInbox.Proposal second = add(inbox, "第二条");

        List<AiInbox.Proposal> pending = inbox.list();
        assertEquals(2, pending.size());
        assertEquals(second.id(), pending.get(0).id(), pending.toString());
        assertEquals(first.id(), pending.get(1).id());
    }

    @Test
    @DisplayName("摘掉一条只重写其余行；队列空了就把文件删掉")
    void takeRemovesOnlyThatLineAndDeletesEmptyFile() {
        AiInbox inbox = inbox();
        AiInbox.Proposal a = add(inbox, "甲");
        AiInbox.Proposal b = add(inbox, "乙");

        AiInbox.Proposal taken = inbox.take(a.id());
        assertEquals(a, taken);
        assertEquals(List.of(b), inbox.list());
        assertNull(inbox.find(a.id()));
        assertNull(inbox.take(a.id()), "同一条不该被摘两次");

        inbox.take(b.id());
        assertFalse(Files.exists(inbox.file()), "空队列不该留一个空文件");
        assertEquals(List.of(), inbox.list());
    }

    @Test
    @DisplayName("采纳失败放回去还在，重复放回不会变成两条")
    void restorePutsItBackOnce() {
        AiInbox inbox = inbox();
        AiInbox.Proposal p = add(inbox, "会被退回的提议");

        inbox.take(p.id());
        inbox.restore(p);
        inbox.restore(p);

        assertEquals(List.of(p), inbox.list());
        inbox.restore(null);
        assertEquals(1, inbox.list().size());
    }

    @Test
    @DisplayName("手写坏的一行跳过，整个队列照样打得开")
    void skipsMalformedLines() throws Exception {
        AiInbox inbox = inbox();
        AiInbox.Proposal good = add(inbox, "好行");
        Files.writeString(inbox.file(), "{不是 JSON}\n\n{\"id\":null}\n", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.APPEND);

        assertEquals(List.of(good), inbox.list());
        assertEquals(good, inbox.take(good.id()));
    }

    @Test
    @DisplayName("标题正文必填，超长拒收：agent 循环提议不该把磁盘写满")
    void validatesRequiredFieldsAndLengths() {
        AiInbox inbox = inbox();

        assertThrows(IllegalArgumentException.class, () -> inbox.add("ai:x", null, null, null, " ", "正文", null, null));
        assertThrows(IllegalArgumentException.class, () -> inbox.add("ai:x", null, null, null, "标题", " ", null, null));
        assertThrows(IllegalArgumentException.class,
                () -> inbox.add("ai:x", null, null, null, "标".repeat(AiInbox.maxTitle() + 1), "正文", null, null));
        assertThrows(IllegalArgumentException.class,
                () -> inbox.add("ai:x", null, null, null, "标题", "正".repeat(AiInbox.maxBody() + 1), null, null));
        assertEquals(List.of(), inbox.list(), "被拒的提议不该留下半行");
    }

    @Test
    @DisplayName("三个上限都读配置：调小之后立刻按新值拒收，不用重启")
    void limitsComeFromConfig() {
        AiInbox inbox = inbox();
        AppConfig cfg = AppConfig.getInstance();
        try {
            cfg.set(ConfigKeys.KB_AI_INBOX_MAX_TITLE, "20");
            cfg.set(ConfigKeys.KB_AI_INBOX_MAX_BODY, "200");
            cfg.set(ConfigKeys.KB_AI_INBOX_MAX_PENDING, "1");
            assertEquals(20, AiInbox.maxTitle());
            assertEquals(200, AiInbox.maxBody());
            assertEquals(1, AiInbox.maxPending());

            IllegalArgumentException title = assertThrows(IllegalArgumentException.class,
                    () -> inbox.add("ai:x", null, null, null, "标".repeat(21), "正文", null, null));
            assertTrue(title.getMessage().contains("20"), title.getMessage());
            IllegalArgumentException body = assertThrows(IllegalArgumentException.class,
                    () -> inbox.add("ai:x", null, null, null, "标题", "正".repeat(201), null, null));
            assertTrue(body.getMessage().contains("200"), body.getMessage());

            add(inbox, "第一条");
            IllegalStateException full = assertThrows(IllegalStateException.class, () -> add(inbox, "第二条"));
            assertTrue(full.getMessage().contains("1"), full.getMessage());
        } finally {
            cfg.set(ConfigKeys.KB_AI_INBOX_MAX_TITLE, null);
            cfg.set(ConfigKeys.KB_AI_INBOX_MAX_BODY, null);
            cfg.set(ConfigKeys.KB_AI_INBOX_MAX_PENDING, null);
        }
    }

    @Test
    @DisplayName("待审到上限就拒收，先让人处理一些")
    void refusesWhenQueueIsFull() throws Exception {
        AiInbox inbox = inbox();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < AiInbox.maxPending(); i++) {
            sb.append("{\"id\":\"p_").append(String.format("%08d", i)).append("\",\"ts\":").append(i)
                    .append(",\"actor\":\"ai:x\",\"title\":\"t").append(i).append("\",\"body\":\"b\"}\n");
        }
        Files.writeString(inbox.file(), sb.toString(), StandardCharsets.UTF_8);
        assertEquals(AiInbox.maxPending(), inbox.list().size());

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> add(inbox, "第二百〇一条"));
        assertTrue(e.getMessage().contains(String.valueOf(AiInbox.maxPending())), e.getMessage());
    }

    @Test
    @DisplayName("没有文件时是空队列，不是异常")
    void missingFileIsEmptyQueue() {
        AiInbox inbox = inbox();

        assertEquals(List.of(), inbox.list());
        assertNull(inbox.find("p_aaaa2222"));
        assertNull(inbox.take("p_aaaa2222"));
        assertNotNull(inbox.file());
    }

    /** 直接改盘上的 ts：add() 只认当前时间，测试不该去伪造它。 */
    private void backdate(String id, long millisAgo) throws Exception {
        Path file = tempDir.resolve(AiInbox.FILE_NAME);
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains("\"" + id + "\"")) {
                lines.set(i, lines.get(i).replaceFirst("\"ts\":\\d+",
                        "\"ts\":" + (System.currentTimeMillis() - millisAgo)));
            }
        }
        Files.write(file, lines, StandardCharsets.UTF_8);
    }
}