package com.gt.kb.id;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * 块内容更新日期的自动维护：{@code <!-- ku:7f3ka2mb upd=20261127 -->}。
 *
 * 只在内容哈希变化时由保存路径调用，写的是当天日期而不是精确时刻——
 * 它的用途是「长期未验证」这类月度尺度的治理判断，不是审计日志。
 * 空属性摘掉；同一天内重复保存不会反复改写。
 */
public final class BlockUpdatedAt {

    private BlockUpdatedAt() {
    }

    /**
     * 给内容有变化的块写 {@code upd=当天}，只改这些块的 ID 行。
     *
     * 索引子块 ID（{@code 父ID#pN}）归回所属知识块；正文里没有对应 ID 行的块自然跳过。
     * 没有任何一行需要改时原样返回，调用方可据此避免空改动落盘。
     */
    public static String apply(String bodyMd, Set<String> changedIds, long epochMillis) {
        if (bodyMd == null || bodyMd.isEmpty() || changedIds == null || changedIds.isEmpty()) {
            return bodyMd;
        }
        Set<String> ids = new HashSet<>();
        for (String id : changedIds) {
            if (id != null && !id.isEmpty()) {
                ids.add(BlockIdLines.knowledgeId(id));
            }
        }
        if (ids.isEmpty()) {
            return bodyMd;
        }

        BlockIdAssigner.Lines lines = BlockIdAssigner.Lines.of(bodyMd);
        boolean changed = false;
        for (int i = 0; i < lines.text.size(); i++) {
            Optional<BlockIdCodec.IdLine> parsed = BlockIdCodec.parse(lines.text.get(i));
            if (!parsed.isPresent() || !ids.contains(parsed.get().id())) {
                continue;
            }
            BlockIdCodec.IdLine next = BlockIdCodec.withUpdatedAt(parsed.get(), epochMillis);
            if (next.equals(parsed.get())) {
                continue;
            }
            lines.set(i, BlockIdCodec.format(next));
            changed = true;
        }
        return changed ? lines.join() : bodyMd;
    }
}