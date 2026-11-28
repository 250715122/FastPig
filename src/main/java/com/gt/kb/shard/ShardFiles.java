package com.gt.kb.shard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

/** 分片存储共用的小工具：原子写与哈希。 */
final class ShardFiles {

    private ShardFiles() {
    }

    static void atomicWrite(Path target, String content) throws IOException {
        Path parent = target.getParent();
        if (parent != null && !Files.exists(parent)) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent, target.getFileName().toString(), ".tmp");
        try {
            Files.writeString(tmp, content == null ? "" : content, StandardCharsets.UTF_8);
            move(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    static int utf8Length(String text) {
        return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
    }

    /** 去掉首尾空行，保留行内缩进；分片之间统一用一个空行拼接。 */
    static String trimBlankLines(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String[] lines = text.split("\n", -1);
        int from = 0;
        int to = lines.length;
        while (from < to && lines[from].isBlank()) {
            from++;
        }
        while (to > from && lines[to - 1].isBlank()) {
            to--;
        }
        if (from == to) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to; i++) {
            if (i > from) {
                sb.append('\n');
            }
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    /**
     * 按行拆分，每段保留自己的行尾符（{@code \r\n}、{@code \n} 或孤立 {@code \r}），
     * 末段没有行尾符。段数与切分器 {@code body.split("\r\n|\r|\n", -1)} 的行号口径一致，
     * 拼接全部段即还原原文。真实笔记里存在混用行尾符的文件，分片必须原样保留才能逐字拼回。
     */
    static List<String> lineChunks(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                out.add(text.substring(start, i + 1));
                start = i + 1;
            } else if (c == '\r') {
                if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                out.add(text.substring(start, i + 1));
                start = i + 1;
            }
        }
        out.add(text.substring(start));
        return out;
    }

    /** 一段行尾的行尾符：{@code \r\n}、{@code \n}、{@code \r} 或空串。 */
    static String eolOf(String chunk) {
        int n = chunk.length();
        if (n == 0) {
            return "";
        }
        char last = chunk.charAt(n - 1);
        if (last == '\n') {
            return n >= 2 && chunk.charAt(n - 2) == '\r' ? "\r\n" : "\n";
        }
        return last == '\r' ? "\r" : "";
    }

    static String stripEol(String chunk) {
        String eol = eolOf(chunk);
        return eol.isEmpty() ? chunk : chunk.substring(0, chunk.length() - eol.length());
    }
}