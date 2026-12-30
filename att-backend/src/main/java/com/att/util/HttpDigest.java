package com.att.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * HTTP Digest 认证工具（D-14）：海康/大华共用，保证实现一致。
 * <ul>
 *   <li>每次请求生成随机 cnonce（旧海康实现固定复用挑战值/硬编码 {@code 0a1b2c3d}）；</li>
 *   <li>qop 支持列表（如 {@code qop="auth,auth-int"}）按支持项选择：优先 auth，其次 auth-int；</li>
 *   <li>兼容不返回 qop 的旧 RFC 2069 设备（不带 qop/nc/cnonce 计算 response）。</li>
 * </ul>
 */
public final class HttpDigest {

    private HttpDigest() { }

    private static final SecureRandom RANDOM = new SecureRandom();

    /** 解析 WWW-Authenticate: Digest 挑战参数（支持引号内逗号） */
    public static Map<String, String> parseChallenge(String header) {
        Map<String, String> m = new HashMap<>();
        if (header == null) return m;
        int sp = header.indexOf(' ');
        String s = sp >= 0 ? header.substring(sp + 1) : header;
        for (String part : s.split(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)")) {
            int eq = part.indexOf('=');
            if (eq < 0) continue;
            String k = part.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String v = part.substring(eq + 1).trim();
            if (v.startsWith("\"") && v.endsWith("\"") && v.length() >= 2) v = v.substring(1, v.length() - 1);
            if (!k.isEmpty()) m.put(k, v);
        }
        return m;
    }

    /**
     * 从挑战 qop 列表中选择本客户端支持的项：优先 auth，其次 auth-int；没有 qop 返回 null（RFC 2069 兼容）。
     */
    public static String pickQop(Map<String, String> challenge) {
        String raw = challenge == null ? null : challenge.get("qop");
        if (raw == null || raw.isBlank()) return null;
        List<String> tokens = new ArrayList<>();
        for (String t : raw.split(",")) {
            String v = t.trim().toLowerCase(Locale.ROOT);
            if (!v.isEmpty()) tokens.add(v);
        }
        if (tokens.contains("auth")) return "auth";
        if (tokens.contains("auth-int")) return "auth-int";
        return null;
    }

    /** 生成 16 位随机 hex cnonce */
    public static String randomCnonce() {
        byte[] buf = new byte[8];
        RANDOM.nextBytes(buf);
        StringBuilder sb = new StringBuilder(16);
        for (byte b : buf) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /**
     * 生成 Authorization 头的值。
     *
     * @param method HTTP 方法（GET/POST）
     * @param uri    请求目标（路径+查询串）
     * @param body   请求体（auth-int 时参与摘要，GET 传 null）
     */
    public static String buildAuthorization(String user, String pass, String method, String uri,
                                            String body, Map<String, String> challenge) {
        String realm = challenge.getOrDefault("realm", "");
        String nonce = challenge.getOrDefault("nonce", "");
        String qop = pickQop(challenge);
        String ha1 = md5(user + ":" + realm + ":" + pass);
        String ha2 = "auth-int".equals(qop)
            ? md5(method + ":" + uri + ":" + md5(body == null ? "" : body))
            : md5(method + ":" + uri);
        String response;
        StringBuilder header = new StringBuilder();
        header.append("Digest username=\"").append(esc(user)).append("\", realm=\"").append(esc(realm))
            .append("\", nonce=\"").append(esc(nonce)).append("\", uri=\"").append(esc(uri))
            .append("\"");
        if (qop == null) {
            // RFC 2069：无 qop 时 response = H(HA1:nonce:HA2)，不带 qop/nc/cnonce
            response = md5(ha1 + ":" + nonce + ":" + ha2);
            header.append(", response=\"").append(response).append("\"");
        } else {
            String nc = "00000001";
            String cnonce = randomCnonce();
            response = md5(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + qop + ":" + ha2);
            header.append(", response=\"").append(response).append("\", qop=").append(qop)
                .append(", nc=").append(nc).append(", cnonce=\"").append(cnonce).append("\"");
        }
        return header.toString();
    }

    public static String md5(String s) {
        try {
            byte[] h = MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
