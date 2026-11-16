package com.gt.kb.chunk;

import com.gt.NoteDto;
import com.gt.kb.id.BlockSensitivity;
import com.gt.kb.model.BlockMeta;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.text.IndexTextBuilder;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 一篇笔记进入向量索引的全部文档：笔记名文档 + {@link DefaultChunker#chunkForIndex} 切出的索引块。
 *
 * 笔记名文档不是知识块，id 形如 {@code mysql#note}，所属 block_id 为空，命中它等同命中整篇笔记。
 * 保留它是因为向量通道需要一篇以 key 本身为正文的文档：直接输入 mysql 时，
 * 正文里只有中文描述的块很难被召回，笔记级检索会掉。
 *
 * 这里是所有索引写入路径的唯一入口（保存差量、全量重建、评测都走它），
 * 所以「哪些内容不让检索看到」的规则集中在这一处改一次就够了。
 */
public final class IndexBlocks {

    public static final String NOTE_SUFFIX = "#note";

    private IndexBlocks() {
    }

    /** 私密笔记和已删除笔记返回空列表，调用方据此把旧索引整体删掉。 */
    public static List<KnowledgeBlock> of(NoteDto note) {
        List<KnowledgeBlock> out = new ArrayList<>();
        if (note == null || note.key == null || note.key.isEmpty() || note.deleted || note.encrypted) {
            return out;
        }
        out.add(new KnowledgeBlock(note.key + NOTE_SUFFIX, note.key, note.key, 0,
                List.of(), "", 1, 1, null, BlockMeta.EMPTY));

        // 标了敏感的块一个索引文档都不留；它的二次切分段（父ID#pN）也算在父块头上。
        Map<String, Integer> secret = BlockSensitivity.secretIdLines(note.bodyMd);
        String desc = descOf(note);
        ChunkProfile profile = ChunkProfile.forNote(note.noteType, note.layer);
        DefaultChunker chunker = new DefaultChunker();
        Map<String, KnowledgeBlock> parents = new HashMap<>();
        for (KnowledgeBlock block : chunker.chunk(note.key, desc, note.bodyMd, profile)) {
            parents.put(block.id(), block);
        }
        for (KnowledgeBlock block : chunker.chunkForIndex(note.key, desc, note.bodyMd, profile)) {
            if (BlockSensitivity.excludes(secret, block.id(), block.startLine(), block.endLine())) {
                continue;
            }
            KnowledgeBlock doc = alignToParent(block, parents);
            if (!IndexTextBuilder.build(doc).isEmpty()) {
                out.add(doc);
            }
        }
        return out;
    }

    /**
     * 剔掉敏感内容之后的正文，供 AI 档位命中笔记名文档时回源。
     *
     * 笔记名文档代表整篇笔记，命中它就等于把全文交给模型；「敏感块不进索引」拦不住这条路，
     * 只能在取正文这一层再剔一次。排除判定与 {@link #of} 同一套，两边不会给出不同答案。
     * 逐行剔除后按 LF 拼接，行号会前移——这份文本只交给模型，不回写文件。
     */
    public static String withoutSecrets(String bodyMd, List<KnowledgeBlock> knowledgeBlocks) {
        Map<String, Integer> secret = BlockSensitivity.secretIdLines(bodyMd);
        if (secret.isEmpty()) {
            return bodyMd;
        }
        String[] lines = bodyMd.split("\r\n|\r|\n", -1);
        boolean[] drop = new boolean[lines.length];
        for (KnowledgeBlock block : knowledgeBlocks) {
            if (!BlockSensitivity.excludes(secret, block.id(), block.startLine(), block.endLine())) {
                continue;
            }
            for (int l = Math.max(1, block.startLine()); l <= Math.min(lines.length, block.endLine()); l++) {
                drop[l - 1] = true;
            }
        }
        // 块范围没盖住的 ID 行（手写在标题之外的）至少把这一行自己剔掉，别留一个「标了却没生效」
        for (Integer line : secret.values()) {
            if (line >= 1 && line <= lines.length) {
                drop[line - 1] = true;
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (drop[i]) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    /**
     * 索引块的面包屑改挂所属知识块，末位即知识块标题；块自身那级小标题留在 title 里。
     *
     * 二次切分会把一个小标题拆成十几段，若面包屑停在段标题上，命中后就看不出属于哪个知识块，
     * 归并和展示都会错位。小标题仍进索引文本（title 参与），召回信号不丢。
     */
    private static KnowledgeBlock alignToParent(KnowledgeBlock block, Map<String, KnowledgeBlock> parents) {
        if (!block.isIndexBlock()) {
            return block;
        }
        KnowledgeBlock parent = parents.get(block.parentBlockId());
        if (parent == null || parent.path().equals(block.path())) {
            return block;
        }
        return new KnowledgeBlock(block.id(), block.noteKey(), block.title(), block.level(),
                parent.path(), block.body(), block.startLine(), block.endLine(), null, block.meta());
    }

    public static boolean isNoteDoc(KnowledgeBlock block) {
        return block.id().endsWith(NOTE_SUFFIX);
    }

    /** 文档所属知识块的标题：索引块取面包屑末位，知识块就是自身标题。 */
    public static String blockTitleOf(KnowledgeBlock block) {
        List<String> path = block.path();
        return block.isIndexBlock() && !path.isEmpty() ? path.get(path.size() - 1) : block.title();
    }

    public static String descOf(NoteDto note) {
        return note.desc == null || note.desc.isBlank() ? note.key : note.desc;
    }
}