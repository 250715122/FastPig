package com.gt.kb.shard;

/**
 * 分片策略：size 按体积装片（知识类），year 按年份装片（日志/原始层）。
 *
 * 策略只决定分片文件名与切分位置，不改变知识块切分：块永远按 {@code DefaultChunker} 的语义算，
 * 加载时所有分片按顺序拼回整篇正文。
 */
public enum ShardPolicy {

    SIZE("size"),
    YEAR("year");

    public final String value;

    ShardPolicy(String value) {
        this.value = value;
    }

    public static ShardPolicy of(String raw) {
        return YEAR.value.equalsIgnoreCase(raw == null ? "" : raw.strip()) ? YEAR : SIZE;
    }

    /** 日志与原始层按年装片，其余按体积。 */
    public static ShardPolicy forNote(String noteType, String layer) {
        return "日志".equals(noteType) || "raw".equals(layer) ? YEAR : SIZE;
    }
}