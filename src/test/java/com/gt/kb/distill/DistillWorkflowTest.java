package com.gt.kb.distill;

import com.gt.NoteDto;
import com.gt.kb.model.KnowledgeBlock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 提炼的纯逻辑：按选区所在行定位原始块、按模板渲染新块、剔除选中文本里的旧 ID 行。 */
class DistillWorkflowTest {

    private static NoteDto note(String body, String layer) {
        NoteDto n = new NoteDto();
        n.key = "daily";
        n.desc = "工作日志";
        n.bodyMd = body;
        n.layer = layer;
        return n;
    }

    @Test
    @DisplayName("原始层日志整篇一块：任意正文行都定位到同一个块")
    void rawLogIsOneBlock() {
        NoteDto n = note("""
                <!-- ku:aaaa2222 -->
                # 2026-11-27

                今天处理了 MySQL 慢查询。

                结论：先看执行计划。
                """, NoteDto.LAYER_RAW);

        Optional<KnowledgeBlock> first = DistillWorkflow.blockAt(n, 1);
        Optional<KnowledgeBlock> last = DistillWorkflow.blockAt(n, 6);
        assertTrue(first.isPresent());
        assertEquals("ku_aaaa2222", first.get().id());
        assertEquals(first.get().id(), last.orElseThrow().id());
    }

    @Test
    @DisplayName("提炼层按标题分块：行号落在哪一节就定位到哪一块")
    void curatedNoteLocatesSectionByLine() {
        NoteDto n = note("""
                # 参数

                调整 MetaspaceSize。

                # 排查

                先看执行计划。
                """, NoteDto.LAYER_CURATED);

        assertEquals("参数", DistillWorkflow.blockAt(n, 3).orElseThrow().title());
        assertEquals("排查", DistillWorkflow.blockAt(n, 5).orElseThrow().title());
        assertEquals("排查", DistillWorkflow.blockAt(n, 7).orElseThrow().title());
    }

    @Test
    @DisplayName("空正文、越界行都返回空，不抛异常")
    void emptyOrOutOfRangeHasNoBlock() {
        assertTrue(DistillWorkflow.blockAt(null, 1).isEmpty());
        assertTrue(DistillWorkflow.blockAt(note("", NoteDto.LAYER_RAW), 1).isEmpty());
        assertTrue(DistillWorkflow.blockAt(note("# A\n\n正文", NoteDto.LAYER_CURATED), 0).isEmpty());
        assertTrue(DistillWorkflow.blockAt(note("# A\n\n正文", NoteDto.LAYER_CURATED), 4).isEmpty());
    }

    @Test
    @DisplayName("渲染填占位符，选中原文里的块 ID 行被剔除")
    void renderDropsCopiedIdLines() {
        String section = DistillWorkflow.render("慢查询",
                "看执行计划。\n<!-- ku:aaaa2222 -->\n然后加索引。",
                "<!-- ku:bbbb3333 src=ku:aaaa2222 -->",
                "# {title}\n{id_line}\n{body}");

        assertEquals("# 慢查询\n<!-- ku:bbbb3333 src=ku:aaaa2222 -->\n看执行计划。\n然后加索引。", section);
    }

    @Test
    @DisplayName("原文里的 {title} 字样不会被二次展开")
    void renderDoesNotExpandPlaceholdersInsideBody() {
        String section = DistillWorkflow.render("T", "保留 {title} 原样", "IDX", "{title}|{id_line}|{body}");
        assertEquals("T|IDX|保留 {title} 原样", section);
    }

    @Test
    @DisplayName("模板为空或只有空白时回退到默认模板")
    void blankTemplateFallsBackToDefault() {
        String section = DistillWorkflow.render("标题", "正文", "<!-- ku:bbbb3333 -->", "   ");
        assertTrue(section.startsWith("# 标题"), section);
        assertTrue(section.contains("<!-- ku:bbbb3333 -->"), section);
        assertTrue(section.contains("**适用**："), section);
        assertTrue(section.contains("正文"), section);
        assertFalse(DistillWorkflow.defaultTemplate().isBlank());
    }
}