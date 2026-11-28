package com.gt.web;

import com.gt.NoteDto;
import com.gt.web.WebDtos.SaveRequest;
import com.gt.web.WebDtos.WebException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * all 聚合退役的网页端口径：列表不再展示，创建/保存被拒，但回收站仍能找回旧副本。
 */
class WebContextAggregateRetirementTest {

    @TempDir
    Path tempDir;

    private WebEvents events;
    private WebContext ctx;

    @BeforeEach
    void setUp() {
        events = new WebEvents();
        ctx = new WebContext(tempDir, events);

        // 旧版本留下的 all 实体笔记：直接走服务保存，绕过网页端的保留键拦截
        NoteDto all = new NoteDto();
        all.id = UUID.randomUUID().toString();
        all.key = "all";
        all.desc = "所有命令列表";
        all.title = "所有命令列表";
        all.bodyMd = "# 所有命令列表\n\n- **mysql** — MySQL 运维\n";
        all.version = 1;
        long now = System.currentTimeMillis();
        all.createdAt = now;
        all.updatedAt = now;
        ctx.noteService().save(all);

        SaveRequest req = new SaveRequest();
        req.key = "mysql";
        req.desc = "mysql 笔记";
        req.bodyMd = "# 连接池\n\n上限按核数配。\n";
        ctx.createNote(req);
    }

    @AfterEach
    void tearDown() {
        ctx.close();
        events.close();
    }

    private WebException expect(int status, Executable call) {
        WebException e = assertThrows(WebException.class, call);
        assertEquals(status, e.status, e.getMessage());
        return e;
    }

    @Test
    @DisplayName("all 不上列表，回收站仍能看到；新建和保存都被拒")
    void aggregateIsRetired() {
        List<String> active = ctx.listNotes(false).stream().map(WebDtos.NoteMeta::key).toList();
        assertTrue(active.contains("mysql"));
        assertTrue(active.stream().noneMatch("all"::equals), "all 不该出现在笔记列表里");

        ctx.deleteNote("all");
        List<String> deleted = ctx.listNotes(true).stream().map(WebDtos.NoteMeta::key).toList();
        assertTrue(deleted.contains("all"), "回收站要留着旧副本，方便找回");

        SaveRequest create = new SaveRequest();
        create.key = "all";
        create.desc = "所有命令列表";
        create.bodyMd = "";
        expect(409, () -> ctx.createNote(create));

        SaveRequest update = new SaveRequest();
        update.bodyMd = "# changed\n";
        expect(410, () -> ctx.saveNote("all", update));
    }
}