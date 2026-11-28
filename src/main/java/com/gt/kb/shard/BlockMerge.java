package com.gt.kb.shard;

import com.gt.NoteDto;
import com.gt.kb.chunk.ChunkProfile;
import com.gt.kb.chunk.DefaultChunker;
import com.gt.kb.id.BlockIdCodec;
import com.gt.kb.model.KnowledgeBlock;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 分片笔记的块级合并：两端改了同一篇时按块 ID 合并，而不是整篇覆盖。
 *
 * 正文被切成「块 + 块间原文」两类片段，块用原文行区间原样切片（含行尾符），
 * 合并结果只做拼接，不改写任何一个字。两端同一块内容不同时按 ID 行上的
 * {@code upd} 取较新者，败者整块交给调用方落成冲突副本；{@code upd} 相同
 * 或都没写时保守地以本地为胜者。
 *
 * 块身份不可用（有临时 ID、重复 ID、切片不铺满正文、规模超限）时不做自动合并，
 * 返回 {@code merged=false} 并把远端全文作为冲突交回，由调用方保留本地正文。
 */
public final class BlockMerge {

    public record Conflict(String blockId, String title, String text) {
    }

    /** merged=false 表示没有自动合并：body 是本地原文，conflicts 里是远端全文。 */
    public record Result(String body, List<Conflict> conflicts, boolean merged) {
    }

    private static final DefaultChunker CHUNKER = new DefaultChunker();
    private static final long MAX_DP_CELLS = 1_000_000L;

    private BlockMerge() {
    }

    public static Result merge(NoteDto local, NoteMeta localMeta, NoteDto remote, NoteMeta remoteMeta) {
        String localBody = local.bodyMd == null ? "" : local.bodyMd;
        String remoteBody = remote.bodyMd == null ? "" : remote.bodyMd;
        if (localBody.equals(remoteBody)) {
            return new Result(localBody, List.of(), true);
        }
        if (remoteBody.isBlank()) {
            return new Result(localBody, List.of(), true);
        }
        if (localBody.isBlank()) {
            return new Result(remoteBody, List.of(), true);
        }

        Seq l = Seq.of(local, localBody);
        Seq r = Seq.of(remote, remoteBody);
        if (l == null || r == null) {
            return fallback(localBody, remoteBody);
        }
        List<String> anchors = lcs(l.ids(), r.ids());
        if (anchors == null) {
            return fallback(localBody, remoteBody);
        }

        Set<String> localDeleted = tombstones(localMeta.deletedBlocks);
        Set<String> remoteDeleted = tombstones(remoteMeta.deletedBlocks);

        List<Item> out = new ArrayList<>();
        List<Conflict> conflicts = new ArrayList<>();
        boolean lastFromLocal = true;
        int i = 0;
        int j = 0;
        for (String anchor : anchors) {
            int li = l.index.get(anchor);
            int rj = r.index.get(anchor);
            lastFromLocal = appendLocalOnly(l, i, li, remoteDeleted, out, lastFromLocal);
            lastFromLocal = appendRemoteOnly(r, j, rj, localDeleted, out, lastFromLocal);

            Item lb = l.items.get(li);
            Item rb = r.items.get(rj);
            Item winner;
            if (lb.signature.equals(rb.signature)) {
                winner = newer(lb, rb);
            } else {
                winner = newer(lb, rb);
                Item loser = winner == lb ? rb : lb;
                conflicts.add(new Conflict(loser.id, loser.title, loser.raw));
            }
            out.add(winner);
            lastFromLocal = winner == lb;
            i = li + 1;
            j = rj + 1;
        }
        lastFromLocal = appendLocalOnly(l, i, l.items.size(), remoteDeleted, out, lastFromLocal);
        lastFromLocal = appendRemoteOnly(r, j, r.items.size(), localDeleted, out, lastFromLocal);

        StringBuilder body = new StringBuilder(localBody.length() + remoteBody.length() / 4);
        for (Item item : out) {
            body.append(item.gap).append(item.raw);
        }
        body.append(lastFromLocal ? l.trailing : r.trailing);
        return new Result(body.toString(), List.copyOf(conflicts), true);
    }

    private static Result fallback(String localBody, String remoteBody) {
        return new Result(localBody, List.of(new Conflict("", "远端整篇", remoteBody)), false);
    }

    private static boolean appendLocalOnly(Seq seq, int from, int to, Set<String> skipped,
                                           List<Item> out, boolean lastFromLocal) {
        boolean last = lastFromLocal;
        for (int k = from; k < to; k++) {
            Item item = seq.items.get(k);
            if (skipped.contains(item.id)) {
                continue;
            }
            out.add(item);
            last = true;
        }
        return last;
    }

    private static boolean appendRemoteOnly(Seq seq, int from, int to, Set<String> skipped,
                                            List<Item> out, boolean lastFromLocal) {
        boolean last = lastFromLocal;
        for (int k = from; k < to; k++) {
            Item item = seq.items.get(k);
            if (skipped.contains(item.id)) {
                continue;
            }
            out.add(item);
            last = false;
        }
        return last;
    }

    private static Item newer(Item local, Item remote) {
        if (local.upd == null && remote.upd == null) {
            return local;
        }
        if (local.upd == null) {
            return remote;
        }
        if (remote.upd == null) {
            return local;
        }
        return remote.upd > local.upd ? remote : local;
    }

    /** 墓碑条目 {@code ku_xxx@epochMillis}；格式坏了直接跳过。 */
    private static Set<String> tombstones(List<String> entries) {
        Set<String> out = new HashSet<>();
        if (entries == null) {
            return out;
        }
        for (String entry : entries) {
            int at = entry.lastIndexOf('@');
            if (at > 0) {
                out.add(entry.substring(0, at));
            }
        }
        return out;
    }

    /** 最长公共子序列；块数乘积过大时返回 null（不做自动合并）。 */
    private static List<String> lcs(List<String> a, List<String> b) {
        int n = a.size();
        int m = b.size();
        if ((long) n * m > MAX_DP_CELLS) {
            return null;
        }
        int[][] dp = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                dp[i][j] = a.get(i).equals(b.get(j))
                        ? dp[i + 1][j + 1] + 1
                        : Math.max(dp[i + 1][j], dp[i][j + 1]);
            }
        }
        List<String> out = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < n && j < m) {
            if (a.get(i).equals(b.get(j))) {
                out.add(a.get(i));
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                i++;
            } else {
                j++;
            }
        }
        return out;
    }

    private static final class Item {
        final String id;
        final String raw;
        final String gap;
        final String signature;
        final Long upd;
        final String title;

        Item(String id, String raw, String gap, String signature, Long upd, String title) {
            this.id = id;
            this.raw = raw;
            this.gap = gap;
            this.signature = signature;
            this.upd = upd;
            this.title = title;
        }
    }

    private static final class Seq {
        final List<Item> items;
        final java.util.Map<String, Integer> index;
        final String trailing;

        private Seq(List<Item> items, java.util.Map<String, Integer> index, String trailing) {
            this.items = items;
            this.index = index;
            this.trailing = trailing;
        }

        static Seq of(NoteDto note, String body) {
            List<KnowledgeBlock> blocks = CHUNKER.chunk(note.key, note.desc, body,
                    ChunkProfile.forNote(note.noteType, note.layer));
            if (blocks.isEmpty()) {
                return null;
            }
            int[] starts = lineStarts(body);
            List<Item> items = new ArrayList<>();
            java.util.Map<String, Integer> index = new java.util.HashMap<>();
            Set<String> ids = new HashSet<>();
            int cursor = 0;
            for (KnowledgeBlock block : blocks) {
                if (!BlockIdCodec.isValidId(block.id()) || !ids.add(block.id())) {
                    return null;
                }
                int from = starts[Math.min(Math.max(block.startLine() - 1, 0), starts.length - 1)];
                int to = block.endLine() < starts.length ? starts[block.endLine()] : body.length();
                if (from < cursor || to < from) {
                    return null;
                }
                index.put(block.id(), items.size());
                items.add(new Item(block.id(), body.substring(from, to), body.substring(cursor, from),
                        block.title() + "\u0000" + block.body(),
                        block.meta() == null ? null : block.meta().updatedAt(), block.title()));
                cursor = to;
            }
            return new Seq(items, index, body.substring(cursor));
        }

        List<String> ids() {
            List<String> out = new ArrayList<>(items.size());
            for (Item item : items) {
                out.add(item.id);
            }
            return out;
        }

        /** 每个行首的字符偏移，末尾补正文长度；行尾符 CRLF/CR/LF 都认。第 1 行从 0 开始。 */
        private static int[] lineStarts(String body) {
            List<Integer> starts = new ArrayList<>();
            starts.add(0);
            for (int i = 0; i < body.length(); i++) {
                char c = body.charAt(i);
                if (c == '\n') {
                    starts.add(i + 1);
                } else if (c == '\r') {
                    if (i + 1 < body.length() && body.charAt(i + 1) == '\n') {
                        i++;
                    }
                    starts.add(i + 1);
                }
            }
            int[] out = new int[starts.size()];
            for (int i = 0; i < starts.size(); i++) {
                out[i] = starts.get(i);
            }
            return out;
        }
    }
}