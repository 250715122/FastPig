package com.gt.kb.govern;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 写入授权清单：解析、落盘、过期、失效重读，以及坏文件必须退回只读。
 * 全部跑在 @TempDir 上，不碰真实 notes/_kb。
 */
class AiWriteGrantsTest {

    @TempDir
    Path tempDir;

    private AiWriteGrants grants() {
        return new AiWriteGrants(tempDir);
    }

    private Path file() {
        return tempDir.resolve("_kb").resolve(AiWriteGrants.FILE_NAME);
    }

    @Test
    @DisplayName("没有文件就是没有授权：默认人工知识只读")
    void missingFileMeansNoGrants() {
        AiWriteGrants g = grants();
        assertTrue(g.list().isEmpty());
        assertFalse(g.allowsNote("mysql"));
        assertFalse(g.allowsBlock("ku_aaaaaaaa"));
        assertFalse(Files.exists(file()), "只读判定不该顺手造出授权文件");
    }

    @Test
    @DisplayName("授予整篇与单块后各自生效，互不牵连")
    void noteAndBlockGrantsAreIndependent() {
        AiWriteGrants g = grants();
        g.grant(AiWriteGrants.KIND_NOTE, "mysql", "human", "维护速查", 0);
        g.grant(AiWriteGrants.KIND_BLOCK, "ku_aaaaaaaa", "human", "这一块交给 agent", 0);

        assertTrue(g.allowsNote("mysql"));
        assertFalse(g.allowsNote("redis"));
        assertTrue(g.allowsBlock("ku_aaaaaaaa"));
        assertFalse(g.allowsBlock("ku_bbbbbbbb"));
        assertEquals(2, g.list().size());
        assertTrue(Files.exists(file()));
    }

    @Test
    @DisplayName("撤销后立刻拒绝；撤销不存在的条目返回 false")
    void revokeTakesEffectImmediately() {
        AiWriteGrants g = grants();
        g.grant(AiWriteGrants.KIND_NOTE, "mysql", "human", "", 0);
        assertTrue(g.allowsNote("mysql"));
        assertTrue(g.revoke(AiWriteGrants.KIND_NOTE, "mysql"));
        assertFalse(g.allowsNote("mysql"));
        assertFalse(g.revoke(AiWriteGrants.KIND_NOTE, "mysql"));
    }

    @Test
    @DisplayName("同一目标重复授予按覆盖处理，不会攒出两条")
    void regrantOverwrites() {
        AiWriteGrants g = grants();
        g.grant(AiWriteGrants.KIND_NOTE, "mysql", "human", "第一次", 0);
        g.grant(AiWriteGrants.KIND_NOTE, "mysql", "human", "第二次", 3);
        assertEquals(1, g.list().size());
        assertEquals("第二次", g.list().get(0).reason());
        assertTrue(g.list().get(0).until() > 0);
    }

    @Test
    @DisplayName("到期自动失效，不需要人再动手撤")
    void expiredGrantIsDenied() {
        AiWriteGrants g = grants();
        AiWriteGrants.Grant old = new AiWriteGrants.Grant(AiWriteGrants.KIND_NOTE, "mysql", "human",
                System.currentTimeMillis() - 10_000, System.currentTimeMillis() - 1_000, "过期了");
        g.grant(AiWriteGrants.KIND_NOTE, "mysql", "human", "过期了", 0);
        // 直接构造一条已过期的记录写进去，避免测试睡一天
        write(AiWriteGrants.render(List.of(old)));
        assertFalse(g.allowsNote("mysql"));
        assertTrue(g.list().get(0).expired(System.currentTimeMillis()));
    }

    @Test
    @DisplayName("手改文件即时生效：按 mtime+size 失效重读，不用重启")
    void handEditIsPickedUp() throws Exception {
        AiWriteGrants g = grants();
        assertFalse(g.allowsNote("redis"));
        write("""
                version: 1
                notes:
                  - key: redis
                    by: human
                    at: 2026-11-18 10:00:00
                    reason: 手改的
                blocks: []
                """);
        assertTrue(g.allowsNote("redis"), "手改授权文件应当即时生效");
        assertEquals("手改的", g.list().get(0).reason());
    }

    @Test
    @DisplayName("文件坏了退回只读，而不是把整库放开")
    void corruptedFileFailsClosed() throws Exception {
        AiWriteGrants g = grants();
        g.grant(AiWriteGrants.KIND_NOTE, "mysql", "human", "", 0);
        assertTrue(g.allowsNote("mysql"));
        write("notes:\n  - key: mysql\n乱七八糟的一行\n");
        assertFalse(g.allowsNote("mysql"), "解析失败必须当没有授权");
        assertTrue(g.list().isEmpty());
    }

    @Test
    @DisplayName("写出去再读回来一致：时间、有效期、理由都不丢")
    void renderParseRoundTrip() {
        AiWriteGrants g = grants();
        g.grant(AiWriteGrants.KIND_NOTE, "mysql", "human", "理由里有: 冒号与 # 井号", 7);
        g.grant(AiWriteGrants.KIND_BLOCK, "ku_aaaaaaaa", "human", "", 0);
        List<AiWriteGrants.Grant> before = g.list();

        AiWriteGrants reopened = grants();
        List<AiWriteGrants.Grant> after = reopened.list();
        assertEquals(before.size(), after.size());
        for (int i = 0; i < before.size(); i++) {
            assertEquals(before.get(i).kind(), after.get(i).kind());
            assertEquals(before.get(i).target(), after.get(i).target());
            assertEquals(before.get(i).reason(), after.get(i).reason());
            assertEquals(before.get(i).at() / 1000, after.get(i).at() / 1000, "时间戳按秒往返");
            assertEquals(before.get(i).until() / 1000, after.get(i).until() / 1000);
        }
        assertTrue(reopened.allowsNote("mysql"));
        assertTrue(reopened.allowsBlock("ku_aaaaaaaa"));
    }

    @Test
    @DisplayName("空清单渲染成 [] 也读得回来，不会解析报错")
    void emptySectionsParse() {
        AiWriteGrants g = grants();
        g.grant(AiWriteGrants.KIND_NOTE, "mysql", "human", "", 0);
        g.revoke(AiWriteGrants.KIND_NOTE, "mysql");
        assertTrue(g.list().isEmpty());
        assertTrue(grants().list().isEmpty(), "空文件重读仍为空");
    }

    @Test
    @DisplayName("非法类型与空目标直接拒绝，不写进文件")
    void invalidInputRejected() {
        AiWriteGrants g = grants();
        assertThrows(IllegalArgumentException.class, () -> g.grant("folder", "mysql", "human", "", 0));
        assertThrows(IllegalArgumentException.class, () -> g.grant(AiWriteGrants.KIND_NOTE, "  ", "human", "", 0));
        assertFalse(Files.exists(file()));
    }

    private void write(String text) {
        try {
            Files.createDirectories(file().getParent());
            Files.writeString(file(), text, StandardCharsets.UTF_8);
            // mtime 粒度可能粗到秒，显式推后一点确保失效判定看得见变化
            Files.setLastModifiedTime(file(), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 2000));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}