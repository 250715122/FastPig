package com.gt.kb.model;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 块级治理元数据。
 *
 * type 为空表示继承所属笔记的 noteType；status 缺省 draft；sensitivity 缺省 none。
 * status 与 sensitivity 从原文的块 ID 注释行上读出来（见
 * {@link com.gt.kb.id.BlockStatus}、{@link com.gt.kb.id.BlockIdCodec}），其余字段留给后续治理阶段。
 */
public record BlockMeta(
        String type,
        String status,
        String supersededBy,
        String scope,
        List<String> sources,
        Long updatedAt,
        String sensitivity) {

    public static final String STATUS_DRAFT = "draft";
    public static final String STATUS_VERIFIED = "verified";
    public static final String STATUS_DEPRECATED = "deprecated";
    public static final String STATUS_ARCHIVED = "archived";

    /** 认得的块状态只有这四个。 */
    public static final Set<String> STATUSES =
            Set.of(STATUS_DRAFT, STATUS_VERIFIED, STATUS_DEPRECATED, STATUS_ARCHIVED);

    /**
     * 分级敏感标记。与 {@code sensitivity=secret} 不是一回事：secret 是「三路检索都不进」，
     * 这里是「人照样搜得到，AI 默认拿不到 high、medium 打码后再给」。
     */
    public static final String SENS_NONE = "none";
    public static final String SENS_MEDIUM = "medium";
    public static final String SENS_HIGH = "high";

    public static final BlockMeta EMPTY = new BlockMeta(null, null, null, null, null, null, null);

    public BlockMeta {
        type = type == null ? "" : type;
        status = normalizeStatus(status);
        supersededBy = supersededBy == null ? "" : supersededBy;
        scope = scope == null ? "" : scope;
        sources = sources == null ? List.of() : List.copyOf(sources);
        sensitivity = normalizeSensitivity(sensitivity);
    }

    /**
     * 状态归一：认不出的值一律当 draft，大小写不敏感。
     *
     * 状态是手写在原文里的属性，拼错的代价不该是「这个块从此被检索永久藏起来」。
     */
    public static String normalizeStatus(String value) {
        if (value == null) {
            return STATUS_DRAFT;
        }
        String v = value.strip().toLowerCase(Locale.ROOT);
        return STATUSES.contains(v) ? v : STATUS_DRAFT;
    }

    /** 敏感级归一：认不出的值一律当 none，理由同 status——拼错不该把块永久藏起来。 */
    public static String normalizeSensitivity(String value) {
        if (value == null) {
            return SENS_NONE;
        }
        String v = value.strip().toLowerCase(Locale.ROOT);
        return SENS_MEDIUM.equals(v) || SENS_HIGH.equals(v) ? v : SENS_NONE;
    }

    /** 强度序：none &lt; medium &lt; high。一块命中多条规则时取最强的那条。 */
    public static int sensitivityRank(String value) {
        String v = normalizeSensitivity(value);
        return SENS_HIGH.equals(v) ? 2 : SENS_MEDIUM.equals(v) ? 1 : 0;
    }
}