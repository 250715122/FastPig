package com.gt.eval;

import com.gt.NoteDto;
import com.gt.kb.chunk.ChunkProfile;
import com.gt.kb.chunk.Chunker;
import com.gt.kb.chunk.DefaultChunker;
import com.gt.kb.model.BlockSummary;
import com.gt.kb.model.KnowledgeBlock;
import com.gt.kb.repo.BlockLocation;
import com.gt.kb.repo.BlockRepository;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 只读的评测块仓库：从内存里的笔记一次性切块，给 AI 档位回源取完整正文用。
 *
 * 不落 SQLite 目录，也不做前缀检索——评测只需要 getBlock / loadNoteText / listBlocks，
 * 其余接口给空实现，免得评测在工作目录里多造一个库。
 */
final class EvalBlockRepository implements BlockRepository {

    private final Map<String, List<KnowledgeBlock>> byNote = new LinkedHashMap<>();
    private final Map<String, KnowledgeBlock> byId = new LinkedHashMap<>();
    private final Map<String, String> noteText = new LinkedHashMap<>();

    EvalBlockRepository(List<NoteDto> notes) {
        Chunker chunker = new DefaultChunker();
        for (NoteDto n : notes) {
            if (n.key == null || n.key.isEmpty() || n.deleted || n.encrypted) {
                continue;
            }
            String body = n.bodyMd == null ? "" : n.bodyMd;
            List<KnowledgeBlock> blocks = chunker.chunk(n.key, n.desc, body,
                    ChunkProfile.forNote(n.noteType, n.layer));
            byNote.put(n.key, blocks);
            noteText.put(n.key, body);
            for (KnowledgeBlock b : blocks) {
                byId.put(b.id(), b);
            }
        }
    }

    @Override
    public List<KnowledgeBlock> listBlocks(String noteKey) {
        return byNote.getOrDefault(noteKey, List.of());
    }

    @Override
    public List<BlockSummary> listBlockSummaries(String noteKey) {
        return List.of();
    }

    @Override
    public List<BlockSummary> searchBlockTitlePrefix(String noteKey, String prefix, int limit) {
        return List.of();
    }

    @Override
    public Map<String, Integer> blockCounts() {
        Map<String, Integer> out = new LinkedHashMap<>();
        byNote.forEach((key, blocks) -> out.put(key, blocks.size()));
        return out;
    }

    @Override
    public Optional<KnowledgeBlock> getBlock(String blockId) {
        if (blockId == null || blockId.isEmpty()) {
            return Optional.empty();
        }
        int sep = blockId.indexOf('#');
        String id = sep < 0 ? blockId : blockId.substring(0, sep);
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public Optional<BlockLocation> locate(String blockId) {
        return Optional.empty();
    }

    @Override
    public boolean isIdTakenByOtherNote(String blockId, String noteKey) {
        return false;
    }

    @Override
    public String loadNoteText(String noteKey) {
        return noteText.getOrDefault(noteKey, "");
    }

    @Override
    public void saveNoteText(String noteKey, String text) {
        throw new UnsupportedOperationException("评测块仓库只读");
    }
}