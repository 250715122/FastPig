package com.gt.kb.model;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 块级治理元数据。
 *
 * type 为空表示继承所属笔记的 noteType；status 缺省 draft。
 * 目前只有 status 会从原文里读出来（写在块 ID 注释行上，见
 * {@link com.gt.kb.id.BlockStatus}），其余字段留给后续治理阶段。
 */
public record BlockMeta(
        String type,
        String status,
        String supersededBy,
        String scope,
        List<String> sources,
        Long updatedAt) {

    public static final String STATUS_DRAFT = "draft";
    public static final String STATUS_VERIFIED = "verified";
    public static final String STATUS_DEPRECATED = "deprecated";
    public static final String STATUS_ARCHIVED = "archived";

    /** 认得的块状态只有这四个。 */
    public static final Set<String> STATUSES =
            Set.of(STATUS_DRAFT, STATUS_VERIFIED, STATUS_DEPRECATED, STATUS_ARCHIVED);

    public static final BlockMeta EMPTY = new BlockMeta(null, null, null, null, null, null);

    public BlockMeta {
        type = type == null ? "" : type;
        status = normalizeStatus(status);
        supersededBy = supersededBy == null ? "" : supersededBy;
        scope = scope == null ? "" : scope;
        sources = sources == null ? List.of() : List.copyOf(sources);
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
}