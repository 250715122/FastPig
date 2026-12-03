package com.gt.kb.chunk;

import com.gt.NoteDto;
import com.gt.kb.KbDirectory;
import com.gt.kb.id.BlockSensitivity;
import com.gt.kb.id.BlockStatus;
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

    /**
     * 私密、已删除、无 key 的笔记返回空列表，调用方据此把旧索引整体删掉。
     * all 聚合已退役（目录由 {@link KbDirectory} 现算），也一并排除：云端可能还留着旧副本，
     * 但它不再是知识，不该出现在任何检索结果里。
     */
    public static List<KnowledgeBlock> of(NoteDto note) {
        List<KnowledgeBlock> out = new ArrayList<>();
        if (note == null || note.key == null || note.key.isEmpty() || note.deleted || note.encrypted
                || KbDirectory.AGGREGATE_KEY.equals(note.key)) {
            return out;
        }
        String desc = descOf(note);
        // 笔记名文档的正文放描述：标题仍是 key，直接输入 key 照常召回；
        // 只放 key 的话，按中文标题/描述联想（非冒号前缀）永远命中不了笔记名文档。
        out.add(new KnowledgeBlock(note.key + NOTE_SUFFIX, note.key, note.key, 0,
                List.of(), desc, 1, 1, null, BlockMeta.EMPTY));

        // 标了敏感的块一个索引文档都不留；它的二次切分段（父ID#pN）也算在父块头上。
        Map<String, Integer> secret = BlockSensitivity.secretIdLines(note.bodyMd);
        // high 只挡 AI 出口，人档位照常搜得到，所以照样进索引，靠查询期的档位过滤排除。
        Map<String, Integer> high = BlockSensitivity.highIdLines(note.bodyMd);
        List<BlockStatus.Mark> restricted = BlockStatus.restrictedMarks(note.bodyMd);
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
            doc = withMeta(doc, effectiveStatus(doc, restricted), effectiveSensitivity(doc, high));
            if (!IndexTextBuilder.build(doc).isEmpty()) {
                out.add(doc);
            }
        }
        return out;
    }

    /**
     * 这个块最终对外呈现的治理状态：先用它自己 ID 行上的值，再看它的行范围里有没有盖住
     * 别人标了受限的 ID 行。
     *
     * 后半个条件不是多余的——日志整篇一个块（{@code ChunkProfile.wholeDoc}）时，块范围会把
     * 正文里所有 ID 行都盖住，其中一条标了受限，整块都不能给 AI。方向与敏感标记一致：
     * 宁可少给 AI 一块，不能把标了「已废弃」的内容当成有效知识喂出去。
     *
     * 笔记名文档代表整篇笔记，不认领任何一个块的状态，否则第一行恰好是个 ID 就会把它整个筛掉。
     */
    private static String effectiveStatus(KnowledgeBlock doc, List<BlockStatus.Mark> restricted) {
        String own = doc.meta().status();
        if (isNoteDoc(doc) || !BlockMeta.STATUS_DRAFT.equals(own) || restricted.isEmpty()) {
            return own;
        }
        for (BlockStatus.Mark mark : restricted) {   // 已按限制强度从强到弱排，先命中的就是要的那个
            if (mark.line() >= doc.startLine() && mark.line() <= doc.endLine()
                    && !mark.id().equals(BlockSensitivity.knowledgeId(doc.id()))) {
                return mark.status();
            }
        }
        return own;
    }

    /**
     * 这个索引文档最终对外呈现的分级敏感度：自己 ID 行上的值，与行范围里盖住的别人的 high 标记取更强。
     *
     * 与 {@link #effectiveStatus} 同一个理由——日志整篇一个块时，块范围盖住了正文里所有 ID 行，
     * 其中一条标了 high，整块都该按 high 处理。宁可把整块判成 high，
     * 不能借着合并把一段标了「不给 AI」的明文放出去。
     *
     * 笔记名文档不认领任何块的标记，否则第一行恰好是个 high 就会把整篇的笔记级召回筛掉；
     * 它命中后回源走 {@link #bodyForAi}，那一层会把 high 段剔掉。
     */
    private static String effectiveSensitivity(KnowledgeBlock doc, Map<String, Integer> high) {
        String own = doc.meta().sensitivity();
        if (isNoteDoc(doc) || high.isEmpty()) {
            return own;
        }
        return BlockSensitivity.excludes(high, doc.id(), doc.startLine(), doc.endLine())
                ? BlockMeta.SENS_HIGH : own;
    }

    private static KnowledgeBlock withMeta(KnowledgeBlock block, String status, String sensitivity) {
        BlockMeta meta = block.meta();
        if (meta.status().equals(status) && meta.sensitivity().equals(sensitivity)) {
            return block;
        }
        return new KnowledgeBlock(block.id(), block.noteKey(), block.title(), block.level(), block.path(),
                block.body(), block.startLine(), block.endLine(), null,
                new BlockMeta(meta.type(), status, meta.supersededBy(), meta.scope(),
                        meta.sources(), meta.updatedAt(), sensitivity));
    }

    /**
     * 不该给模型的那几段剔掉之后的正文，供 AI 档位命中笔记名文档时回源。
     *
     * 笔记名文档代表整篇笔记，命中它就等于把全文交给模型；「敏感块不进索引」拦不住这条路，
     * 只能在取正文这一层再剔一次。状态同理：标了 deprecated/archived 的块不进 AI，
     * 也不能借着全文回源这条路混进去。{@code sensitivity=high} 与 secret 一样整段剔掉，
     * 区别只在 high 仍留在索引里给人档位搜。排除判定与 {@link #of} 共用
     * {@link #effectiveStatus}、{@link #effectiveSensitivity} 和 {@link BlockSensitivity#excludes}，
     * 两边不会给出不同答案。逐行剔除后按 LF 拼接，行号会前移——这份文本只交给模型，不回写文件。
     */
    public static String bodyForAi(String bodyMd, List<KnowledgeBlock> knowledgeBlocks) {
        Map<String, Integer> secret = BlockSensitivity.secretIdLines(bodyMd);
        Map<String, Integer> high = BlockSensitivity.highIdLines(bodyMd);
        List<BlockStatus.Mark> restricted = BlockStatus.restrictedMarks(bodyMd);
        boolean hidesAny = !secret.isEmpty() || !high.isEmpty() || !restricted.isEmpty()
                || knowledgeBlocks.stream().anyMatch(b -> BlockStatus.isRestricted(b.meta().status())
                        || BlockMeta.SENS_HIGH.equals(b.meta().sensitivity()));
        if (!hidesAny) {
            return bodyMd;
        }
        String[] lines = bodyMd.split("\r\n|\r|\n", -1);
        boolean[] drop = new boolean[lines.length];
        for (KnowledgeBlock block : knowledgeBlocks) {
            if (!BlockSensitivity.excludes(secret, block.id(), block.startLine(), block.endLine())
                    && !BlockSensitivity.excludes(high, block.id(), block.startLine(), block.endLine())
                    && !BlockStatus.isRestricted(effectiveStatus(block, restricted))) {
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
        for (Integer line : high.values()) {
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

    /**
     * 这个知识块能不能直接交给 AI：自己没标敏感/受限，行范围里也没盖着别人标的那几种。
     *
     * 检索结果天生安全（{@link #of} 已经把这些块剔掉了），但「按 ID 直接取块」是另一条路，
     * 不查这一遍就等于给 agent 开了一个绕过索引的口子。判定与 {@link #of} 共用同一套规则。
     */
    public static boolean visibleToAi(KnowledgeBlock block, String bodyMd) {
        if (block == null || isNoteDoc(block)) {
            return false;
        }
        String body = bodyMd == null ? "" : bodyMd;
        if (BlockSensitivity.excludes(BlockSensitivity.secretIdLines(body), block.id(),
                block.startLine(), block.endLine())
                || BlockSensitivity.excludes(BlockSensitivity.highIdLines(body), block.id(),
                block.startLine(), block.endLine())) {
            return false;
        }
        return !BlockStatus.isRestricted(effectiveStatus(block, BlockStatus.restrictedMarks(body)));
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