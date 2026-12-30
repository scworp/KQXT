package com.att.util;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 客户端真实 IP 解析。
 * <p>
 * 背景：项目常见部署形态是 Nginx/端口转发 → 8082。此时 {@code getRemoteAddr()} 恒为 127.0.0.1，
 * 若直接用它做"内网白名单"判断，等于把<b>所有</b>经代理转发的公网请求都当作可信设备放行；
 * 审计日志里的 IP 也会全部变成 127.0.0.1，失去取证价值。
 * <p>
 * 解析策略（兼顾安全与兼容）：
 * <ul>
 *   <li>直连来源<b>不是</b>环回地址 → 直接用它（此时 XFF 一律不可信，防止伪造绕过白名单）</li>
 *   <li>直连来源是环回地址 → 说明前面有本机反向代理：
 *       <b>只采信 X-Forwarded-For 的最后一跳（最右侧）</b>并校验为合法 IP 字面量。
 *       标准反代（nginx proxy_add_x_forwarded_for / 本项目 static-server.js）都会在末尾追加真实来源，
 *       若取第一段，客户端自带的 {@code X-Forwarded-For: 10.0.0.1} 就能伪造内网来源。
 *       XFF 缺失时再看 X-Real-IP（同样校验字面量）。</li>
 *   <li>都没有 → 回落环回地址（真实的本机请求，如设备调试）</li>
 * </ul>
 */
public final class ClientIpUtil {

    private ClientIpUtil() { }

    public static String resolve(HttpServletRequest request) {
        if (request == null) return "";
        String direct = normalize(request.getRemoteAddr());
        if (direct == null) direct = "";
        // 只有经过本机代理时，转发头才可能是代理写入的真实来源；否则一律以直连地址为准
        if (!isLoopback(direct)) return direct;

        // XFF 可能有多段（客户端伪造段 + 代理追加段）：只取最右侧合法 IP，防止客户端自带首段绕过
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String[] parts = xff.split(",");
            for (int i = parts.length - 1; i >= 0; i--) {
                String cand = normalize(parts[i]);
                if (cand != null && isIpLiteral(cand)) return cand;
            }
            // 转发头存在却没有任何合法 IP：不回落环回（否则畸形头会被当成"本机请求"放行）
            return "";
        }
        String realIpRaw = request.getHeader("X-Real-IP");
        if (realIpRaw != null && !realIpRaw.isBlank()) {
            String cand = normalize(realIpRaw);
            return (cand != null && isIpLiteral(cand)) ? cand : "";
        }
        return direct;
    }

    /** 环回地址判定：127.0.0.1 / ::1 / 0:0:0:0:0:0:0:1 / IPv6 映射的 IPv4 环回 */
    public static boolean isLoopback(String addr) {
        if (addr == null) return false;
        String a = normalize(addr);
        if (a == null) return false;
        return "127.0.0.1".equals(a)
            || "::1".equals(a)
            || "0:0:0:0:0:0:0:1".equals(a)
            || a.startsWith("127.");
    }

    /**
     * 去除空白、IPv6 方括号与 IPv4 映射前缀（::ffff:1.2.3.4 → 1.2.3.4）。
     */
    static String normalize(String raw) {
        if (raw == null) return null;
        String v = raw.trim();
        if (v.isEmpty()) return null;
        if (v.startsWith("[") && v.endsWith("]") && v.length() > 2) v = v.substring(1, v.length() - 1);
        if (v.startsWith("::ffff:") || v.startsWith("::FFFF:")) {
            String tail = v.substring(7);
            if (isIpv4(tail)) v = tail;
        }
        return v;
    }

    /**
     * 是否合法 IP 字面量（不做 DNS 查询，避免主机名/重绑定；非法字符串不得进入白名单前缀判断）。
     */
    public static boolean isIpLiteral(String raw) {
        String v = normalize(raw);
        if (v == null) return false;
        if (isIpv4(v)) return true;
        // IPv6：仅允许十六进制、冒号与点；至少两个冒号，不包含空白/域名
        return v.contains(":") && v.matches("[0-9a-fA-F:.]+") && !v.contains(":::")
            && v.chars().filter(c -> c == ':').count() >= 2;
    }

    private static boolean isIpv4(String v) {
        String[] p = v.split("\\.", -1);
        if (p.length != 4) return false;
        for (String s : p) {
            if (s.isEmpty() || s.length() > 3) return false;
            for (int i = 0; i < s.length(); i++) if (!Character.isDigit(s.charAt(i))) return false;
            if (Integer.parseInt(s) > 255) return false;
        }
        return true;
    }
}
