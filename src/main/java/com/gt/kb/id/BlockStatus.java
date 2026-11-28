package com.gt.kb.id;

import com.gt.kb.model.BlockMeta;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * 块级治理状态：{@code <!-- ku:7f3ka2mb status=deprecated -->}。
 *
 * 状态是唯一真正落盘的治理字段，也是它让检索过滤有了作用对象：人用档位排除 archived、
 * 给 deprecated 按 {@code search.deprecated.penalty} 降权，AI 档位两个都不给
 * （见 {@link com.gt.kb.search.SearchFilter#forProfile}）。
 *
 * draft 是缺省值，刻意不写属性：几乎所有块一辈子都是 draft，写满 {@code status=draft}
 * 只会让每篇笔记的原文变长，还会让「改回草稿」变成一个去不掉的属性。
 * 认不出的值同样按 draft 处理，拼错状态不该把一块知识永久藏起来。
 */
public final class BlockStatus {

    /** ID 行上的一个状态标记：块 ID（模型形态）、状态值和 ID 行所在行号（1 基）。 */
    public record Mark(String id, String status, int line) {
    }

    private BlockStatus() {
    }

    /**
     * 给某个块的 ID 行写状态，只改那一行；传 draft 表示摘掉属性。
     *
     * 已经是目标状态、或这个块没有 ID 行时原样返回正文，调用方用
     * {@link BlockSensitivity#hasIdLine} 区分两者。
     */
    public static String apply(String bodyMd, String blockId, String status) {
        return BlockIdLines.patch(bodyMd, blockId, line -> BlockIdCodec.withStatus(line, status));
    }

    /** 某个块 ID 行上的状态；没有 ID 行或没写属性时按 draft 处理。 */
    public static String statusOf(String bodyMd, String blockId) {
        return BlockIdLines.find(bodyMd, blockId)
                .map(line -> BlockMeta.normalizeStatus(BlockIdCodec.statusOf(line)))
                .orElse(BlockMeta.STATUS_DRAFT);
    }

    /**
     * 正文里所有「不给 AI 看」的状态标记（deprecated 与 archived），按限制强度从强到弱排。
     *
     * 这里给的是行号而不是块 ID，原因同 {@link BlockSensitivity#secretIdLines}：日志整篇一个块时，
     * 块身份只沿用第一条 ID 行，其余 ID 行留在文件里仍各自代表一段内容，行号仍然代表。
     */
    public static List<Mark> restrictedMarks(String bodyMd) {
        List<Mark> out = new ArrayList<>();
        String[] lines = BlockIdLines.split(bodyMd);
        for (int i = 0; i < lines.length; i++) {
            Optional<BlockIdCodec.IdLine> parsed = BlockIdCodec.parse(lines[i]);
            if (!parsed.isPresent()) {
                continue;
            }
            String status = BlockIdCodec.statusOf(parsed.get());
            if (isRestricted(status)) {
                out.add(new Mark(parsed.get().id(), status, i + 1));
            }
        }
        out.sort(Comparator.comparingInt((Mark m) -> rank(m.status())).reversed());
        return out;
    }

    /** 这个状态是否意味着「不要再把这段当有效知识给模型」。 */
    public static boolean isRestricted(String status) {
        return BlockMeta.STATUS_DEPRECATED.equals(status) || BlockMeta.STATUS_ARCHIVED.equals(status);
    }

    /** archived 连人用档位都不给，比 deprecated 更严；其余状态不参与兜底。 */
    private static int rank(String status) {
        return BlockMeta.STATUS_ARCHIVED.equals(status) ? 2 : 1;
    }
}
