package com.gt.web;

import com.gt.kb.id.BlockIdAssigner;

import java.util.List;
import java.util.Map;

/**
 * 网页端接口的请求与响应形状。
 *
 * 响应刻意不直接抛 NoteDto：那个类带着 runtimeDek、frontMatter 原文等内部字段，
 * 接口只暴露浏览器真正需要的部分，私密笔记的明文永远不出现在响应里。
 */
public final class WebDtos {

    private WebDtos() {
    }

    // ==================== 请求 ====================

    public static final class LoginRequest {
        public String password;
    }

    public static final class SaveRequest {
        public String key;
        public String desc;
        public String title;
        public String bodyMd;
        public String domain;
        public String topic;
        public String noteType;
        public String layer;
        public String visibility;
        public List<String> aliases;
        public List<String> tags;
        public Integer expectedVersion;

        // 私密笔记：浏览器已完成 E2E 加密，服务端只负责落盘这些字段
        public Boolean encrypted;
        public String cipherIv;
        public String pwdSalt;
        public String pwdIv;
        public String pwdWrappedDek;
        public String masterSalt;
        public String masterIv;
        public String masterWrappedDek;
        public List<String> assets;
        /** 明文的 MD5，与桌面 NoteService.computeHash 同口径，供同步判断变更 */
        public String plaintextHash;
    }

    public static final class ConfigRequest {
        public Map<String, String> changes;
        public String masterSalt;
        public String masterVerifier;
    }

    public static final class MasterVerifyRequest {
        public String verifier;
    }

    // ==================== 响应 ====================

    public record NoteMeta(
            String id, String key, String title, String desc,
            String domain, String topic, String noteType, String layer, String visibility,
            List<String> aliases, List<String> tags,
            boolean encrypted, boolean locked, boolean deleted,
            long createdAt, long updatedAt, int version, int blockCount,
            String contentHash, String folder) {
    }

    public record CryptoPayload(
            String cipherIv,
            String pwdSalt, String pwdIv, String pwdWrappedDek,
            String masterSalt, String masterIv, String masterWrappedDek) {
    }

    /** 私密笔记 bodyMd 为 null，密文在 cipherBody；解锁与加解密全在浏览器完成。 */
    public record NoteDetail(NoteMeta meta, String bodyMd, String cipherBody,
                             CryptoPayload crypto, List<String> assets) {
    }

    public record SaveOutcome(NoteDetail note, BlockIdAssigner.Result ids, boolean created) {
    }

    /**
     * {@code secret} 为真表示这个块标了敏感：三路检索都搜不到它，也不会进 AI 档位的正文。
     * {@code author} 空串表示人写的，{@code ai} 表示 AI 沉淀的；{@code aiWritable} 是 AI 当前能不能直接改它。
     */
    public record BlockDetail(String blockId, String noteKey, String title, int level,
                              List<String> path, String body, int startLine, int endLine,
                              String status, String file, int fileStartLine, int fileEndLine,
                              boolean secret, String author, boolean aiWritable, String sensitivity,
                              String type, String scope, String supersededBy, List<String> sources) {
    }

    /** 块治理属性的一次性修改；字段传 null 表示不改，传空串/空列表表示摘掉该属性。 */
    public static final class BlockAttrsRequest {
        public String type;
        public String scope;
        public String supersededBy;
        public List<String> sources;
    }

    /** 回滚到某个历史版本；只想恢复正文时 historyId 就是历史列表里的那一行。 */
    public static final class BlockRollbackRequest {
        public long historyId;
    }

    /** 块的一版历史正文快照。 */
    public record BlockHistoryEntry(long id, String blockId, String noteKey, long savedAt,
                                    int noteVersion, String title, String body, String type,
                                    String status, String scope, String supersededBy,
                                    List<String> sources, String sensitivity) {
    }

    public record BlockRollbackOutcome(boolean changed, String noteKey, String blockId,
                                       int version, String title, String message) {
    }

    public record Suggestion(String key, String desc, String domain, String topic,
                             boolean encrypted, int blockCount, String match) {
    }

    public record SearchHit(
            String docId, String noteKey, String noteDesc, String blockId,
            String h1Title, String sectionTitle, String path, int startLine,
            String content, String status, String supersededBy, String scope, List<String> sources,
            long updatedAt, List<String> channels, float score,
            /** 命中来源：local=本机知识库，其余是 kb.sources 里挂载的只读知识源别名。 */
            String source) {
    }

    public record SearchResponse(
            String query, String tier, List<SearchHit> hits, int total, long tookMs,
            boolean available, String message, Map<String, Double> weights,
            int topK, int candidates, int perNoteQuota, boolean fullBody) {
    }

    /** 点开一条检索结果时回传，用于「热门但未验证」的策展统计。 */
    public static final class PickRequest {
        public String blockId;
        public String noteKey;
        public String query;
        public String tier;
    }

    public record TaxonomyTopic(String name, List<String> aliases) {
    }

    public record TaxonomyDomain(String name, List<TaxonomyTopic> topics) {
    }

    public record TaxonomyResponse(int version, List<TaxonomyDomain> domains,
                                   List<String> noteTypes, List<String> layers, List<String> visibilities) {
    }

    public record ConfigItem(String key, String label, String category, String categoryLabel,
                             String value, String def, String type, Number min, Number max,
                             boolean needsReindex, boolean secret) {
    }

    /**
     * 设置页数据。
     *
     * 主密码的 salt/verifier 不在这里：任何一枚登录会话拉一次 /api/config 就能拿到 verifier，
     * 等于白送一个「猜主密码猜对了没有」的离线判据。改由 /api/master/params 与 /api/master/verify
     * 两条专门接口承担，浏览器仍然只在本地派生。
     */
    public record ConfigResponse(List<ConfigItem> items, List<String> categories,
                                 boolean masterPasswordSet,
                                 Map<String, Object> web, Map<String, Object> index) {
    }

    public static final class PasswordChangeRequest {
        public String currentPassword;
        public String newPassword;
    }

    public record SyncStatus(boolean enabled, boolean configured, String provider, String remotePath,
                             int autoUploadMinutes, boolean syncOnStart, boolean syncOnExit,
                             String message) {
    }

    public record SyncOutcome(boolean ok, String message, long tookMs) {
    }

    public record GuessResult(String domain, String topic, String source) {
    }

    public record AssetOutcome(String name, String url, long size) {
    }

    public record DeleteOutcome(String key, long undoUntil) {
    }

    public record OkResponse(boolean ok, String message) {
    }

    // ==================== 知识库体检 ====================

    /** 一条可跳转的发现：块级条目带 blockId/startLine，笔记级条目只有 noteKey。 */
    public record HealthFinding(String blockId, String noteKey, String title, int startLine,
                                String otherBlockId, String otherNoteKey, String otherTitle, String detail) {
    }

    public record HealthSection(String key, String title, String summary, List<HealthFinding> findings) {
    }

    /** 体检结果；file 是落盘路径字符串（没有写出时为空），markdown 供直接预览/复制。 */
    public record HealthReport(String generatedAt, String file, String markdown, int notes, int blocks,
                               List<HealthSection> sections) {
    }

    // ==================== AI 作用域 ====================

    /**
     * 给 agent 的块：面包屑与正文内行号（不是文件路径），不带敏感标记。
     * {@code writable} 是服务端按归属与授权算出的结论，agent 不必自己猜能不能改这一块。
     */
    public record AiBlock(String blockId, String noteKey, String noteDesc, String title, List<String> path,
                          String body, String status, String author, int startLine, int endLine,
                          String domain, String topic, long updatedAt, boolean writable, String source) {
    }

    /** 块清单里的一项，不含正文。 */
    public record AiBlockRef(String blockId, String title, List<String> path, String status, String author,
                             int startLine, int endLine, boolean writable) {
    }

    /** 一个主题下 AI 可见的笔记数与块数；human/private 笔记不计入，免得从数量上泄露存在性。 */
    public record AiTopic(String domain, String topic, int noteCount, int blockCount) {
    }

    public record AiTopics(int noteCount, int blockCount, List<AiTopic> topics) {
    }

    /** 一条待审提议，附系统按 domain/topic 找出的落点建议；人采纳时可以改成别的笔记。 */
    public record ProposalView(com.gt.kb.repo.AiInbox.Proposal proposal, String suggestedKey, String suggestedDesc) {
    }

    public record AcceptOutcome(String noteKey, String blockId, int version, String message) {
    }

    /** AI 写入的结果：state=written 已落盘，pending 进了人工审核队列。 */
    public record AiWriteOutcome(String noteKey, String blockId, int version, String state, String message) {
    }

    /** 一条写入授权；desc 是笔记描述或块标题，供面板显示。until=0 表示永久。 */
    public record AiGrantView(String kind, String target, String desc, String by, long at, long until,
                              String reason, boolean expired) {
    }

    /** AI 写入权限的全貌：开关 + 授权清单。agent 与面板共用，避免靠试错摸权限边界。 */
    public record AiWritePolicy(boolean writeEnabled, boolean aiOwnWritable, boolean humanAllWritable,
                                boolean appendDirect, boolean grantsEnabled, int grantTtlDays, int maxChars,
                                List<AiGrantView> grants) {
    }

    /** AI 直接改写一个块的请求体；title 可空表示不改标题。 */
    public record AiUpdateRequest(String title, String body) {
    }

    /** AI 直接追加新块的请求体；noteKey 可空表示按 domain/topic 找落点。 */
    public record AiAppendRequest(String domain, String topic, String title, String body,
                                  String scope, List<String> sources) {
    }

    /** 人授予/撤销 AI 写入权限的请求体；days 可空表示用配置里的默认有效期。 */
    public record AiGrantRequest(String kind, String target, String reason, Integer days) {
    }

    /** 带 HTTP 状态码的业务异常，路由层统一转成 {"error": …}。 */
    public static final class WebException extends RuntimeException {
        public final int status;

        public WebException(int status, String message) {
            super(message);
            this.status = status;
        }
    }
}