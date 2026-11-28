package com.gt.kb.source;

import com.gt.AppConfig;
import com.gt.config.ConfigKeys;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 挂载的只读知识源集合，配置在 {@code kb.sources}：
 *
 * <pre>
 * kb.sources = shared=D:/other-project/kb-snapshot; team=//nas/kb/latest
 * </pre>
 *
 * 每项是「别名=快照目录（或 blocks.jsonl）」，分号分隔；别名用于给检索结果标来源。
 * {@code local} 是保留名（本机知识库），配了也会被跳过。配置每次检索现读，
 * 改了不用重启；已加载的快照按文件 mtime/大小自动重载（见 {@link SnapshotSource}）。
 *
 * 合并顺序：配置里靠前的源优先，每个源最多补 {@code kb.source.per.source.topk} 条，
 * 总条数不超过调用方给的上限。快照与本地是两套语料，分数不跨源比较，
 * 所以外部命中固定排在本地命中之后，只靠 source 标注区分。
 */
public final class MountedSources {

    private static final Logger logger = LogManager.getLogger(MountedSources.class);

    /** 保留名：本机知识库。 */
    public static final String LOCAL = "local";

    /** 一条带来源别名的命中。 */
    public record Labeled(String alias, SnapshotSource.Hit hit) {
    }

    /** 别名+路径 → 快照源；同别名换路径会新建一个，旧的不再被引用。 */
    private final Map<String, SnapshotSource> cache = new LinkedHashMap<>();

    /** 解析配置串，保持书写顺序；非法项跳过并告警（路径不算机密，可原样进日志）。 */
    public static Map<String, String> parse(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String entry : raw.split("[;；\\n]")) {
            String item = entry.strip();
            if (item.isEmpty()) {
                continue;
            }
            int eq = item.indexOf('=');
            if (eq <= 0 || eq == item.length() - 1) {
                logger.warn("[知识源] 忽略无法解析的挂载项（应写成 别名=路径）: {}", item);
                continue;
            }
            String alias = item.substring(0, eq).strip();
            String path = item.substring(eq + 1).strip();
            if (alias.isEmpty() || path.isEmpty()) {
                logger.warn("[知识源] 忽略缺少别名或路径的挂载项: {}", item);
                continue;
            }
            if (LOCAL.equalsIgnoreCase(alias)) {
                logger.warn("[知识源] 别名 local 是保留名，挂载项已跳过: {}", item);
                continue;
            }
            if (alias.indexOf(':') >= 0) {
                // docId 用「别名:块ID」的形态，别名里再有冒号会让来源和块 ID 分不开
                logger.warn("[知识源] 别名不能包含冒号，挂载项已跳过: {}", item);
                continue;
            }
            out.put(alias, path);
        }
        return out;
    }

    public List<String> aliases() {
        return new ArrayList<>(configured().keySet());
    }

    /**
     * 检索所有挂载源。去重在本次调用内进行：同一块 ID 只会出现一次（靠前的源优先），
     * 与本地结果的重合由调用方再过滤一遍。
     */
    public List<Labeled> search(String query, Map<String, String> filter, int perSource, int cap) {
        if (cap <= 0 || perSource <= 0) {
            return List.of();
        }
        List<Labeled> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map.Entry<String, String> e : configured().entrySet()) {
            if (out.size() >= cap) {
                break;
            }
            int take = Math.min(perSource, cap - out.size());
            SnapshotSource src = source(e.getKey(), e.getValue());
            if (src == null) {
                continue;
            }
            for (SnapshotSource.Hit hit : src.search(query, filter, take)) {
                if (!seen.add(hit.blockId())) {
                    continue;
                }
                out.add(new Labeled(e.getKey(), hit));
                if (out.size() >= cap) {
                    break;
                }
            }
        }
        return out;
    }

    /** 按块 ID 在挂载源里找一条，供 kb_get_block 解析外部 cite；找不到返回 null。 */
    public Labeled find(String blockId) {
        for (Map.Entry<String, String> e : configured().entrySet()) {
            SnapshotSource src = source(e.getKey(), e.getValue());
            if (src == null) {
                continue;
            }
            SnapshotSource.Hit hit = src.find(blockId);
            if (hit != null) {
                return new Labeled(e.getKey(), hit);
            }
        }
        return null;
    }

    private Map<String, String> configured() {
        return parse(AppConfig.getInstance().getString(ConfigKeys.KB_SOURCES));
    }

    private SnapshotSource source(String alias, String rawPath) {
        Path path;
        try {
            path = Path.of(rawPath).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            logger.warn("[知识源] 路径不合法，源 {} 已跳过: {}", alias, rawPath);
            return null;
        }
        String key = alias + '\u0000' + path;
        synchronized (cache) {
            return cache.computeIfAbsent(key, k -> new SnapshotSource(alias, path));
        }
    }
}