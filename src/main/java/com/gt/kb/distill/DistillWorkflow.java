package com.gt.kb.distill;

import com.gt.AppConfig;
import com.gt.NoteDto;
import com.gt.config.ConfigKeys;
import com.gt.kb.chunk.ChunkProfile;
import com.gt.kb.chunk.DefaultChunker;
import com.gt.kb.chunk.IndexBlocks;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.model.KnowledgeBlock;

import java.util.Optional;

/**
 * 原始层 → 提炼层的纯逻辑：定位选区所在块、按模板渲染新块、给原块补回链。
 *
 * 对话框与写盘留给调用方，这里只收正文、返回正文，便于单测。
 * 新块的 src/status 属性由调用方拼进 ID 行；draft 是缺省状态，不写属性。
 */
public final class DistillWorkflow {

    public static final String PLACEHOLDER_TITLE = "{title}";
    public static final String PLACEHOLDER_ID_LINE = "{id_line}";
    public static final String PLACEHOLDER_BODY = "{body}";

    private DistillWorkflow() {
    }

    /**
     * 选区起点所在的知识块。行号相对 bodyMd（1 起）。
     *
     * 与索引同一套切分（短块合并、日志整篇一块），所以返回的块 ID 就是检索与回链用的那个。
     * 行号落在块之间的空档时为空。
     */
    public static Optional<KnowledgeBlock> blockAt(NoteDto note, int bodyLine) {
        if (note == null || note.bodyMd == null || note.bodyMd.isEmpty() || bodyLine < 1) {
            return Optional.empty();
        }
        ChunkProfile profile = ChunkProfile.forNote(note.noteType, note.layer);
        return new DefaultChunker().chunk(note.key, IndexBlocks.descOf(note), note.bodyMd, profile).stream()
                .filter(b -> bodyLine >= b.startLine() && bodyLine <= b.endLine())
                .findFirst();
    }

    /** 配置里的模板；留空时回退到内置默认，避免一个空串让提炼产出空块。 */
    public static String template() {
        String configured = AppConfig.getInstance().getString(ConfigKeys.KB_BLOCK_TEMPLATE);
        return configured == null || configured.isBlank() ? defaultTemplate() : configured;
    }

    public static String defaultTemplate() {
        return "# {title}\n{id_line}\n\n**适用**：\n**做法**：\n{body}\n\n**坑**：";
    }

    /**
     * 渲染新块 Markdown。{body} 最后替换：选中的原文里若带 {title} 之类字样，
     * 不能被当成占位符二次展开。正文里原有的块 ID 行一并剔除——
     * 那条 ID 属于原始块，带进新块会让同一 ID 在文件里出现两次。
     */
    public static String render(String title, String body, String idLine, String template) {
        String tpl = template == null || template.isBlank() ? defaultTemplate() : template;
        return tpl
                .replace(PLACEHOLDER_TITLE, title == null ? "" : title.strip())
                .replace(PLACEHOLDER_ID_LINE, idLine == null ? "" : idLine)
                .replace(PLACEHOLDER_BODY, stripIdLines(body));
    }

    /** 选中文本里的块 ID 注释行（含二次切分段）全部去掉，块之间用空行分隔后再拼接。 */
    static String stripIdLines(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String line : text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
            if (BlockIdCodec.parse(line).isPresent()) {
                continue;
            }
            sb.append(line).append('\n');
        }
        return sb.toString().strip();
    }
}