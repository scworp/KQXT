package com.att.util;

import java.net.URI;

/**
 * 设备地址格式化工具（D-12）：HTTP 适配器拼 URL 时正确处理 IPv6。
 * <p>
 * 旧实现直接 {@code "http://" + ip + ":" + port}：
 * <ul>
 *   <li>IPv6 裸地址 {@code ::1} 会拼成 {@code http://::1:80}，JDK {@link URI} 解析出的 host 为 null；</li>
 *   <li>大华 baseUrl 还会按首个冒号截断，把 IPv6 截成空串。</li>
 * </ul>
 * 统一由本工具生成 host（IPv6 自动加方括号），并兼容历史脏配置（误填协议头/路径/端口）。
 */
public final class DeviceAddress {

    private DeviceAddress() { }

    /** 生成可直接拼在 http:// 后的 host 部分（IPv6 带方括号），非法/空返回 null */
    public static String hostForUrl(String rawIp) {
        if (rawIp == null) return null;
        String ip = rawIp.trim();
        if (ip.isEmpty()) return null;
        // 容错历史脏配置：剥协议前缀
        int scheme = ip.indexOf("://");
        if (scheme >= 0) ip = ip.substring(scheme + 3);
        if (ip.isEmpty()) return null;
        // 已带方括号（[::1] 或 [::1]:8080）：保留 host 部分
        if (ip.startsWith("[")) {
            int end = ip.indexOf(']');
            if (end > 1) {
                String inside = ip.substring(1, end).trim();
                return inside.isEmpty() ? null : "[" + inside + "]";
            }
            return null;
        }
        int colonCount = 0;
        for (int i = 0; i < ip.length(); i++) if (ip.charAt(i) == ':') colonCount++;
        if (colonCount >= 2) {
            // IPv6 裸地址（如 ::1、fe80::1）：整个串都是 host，不能按冒号截端口
            int slash = ip.indexOf('/');
            if (slash >= 0) ip = ip.substring(0, slash);
            return ip.isEmpty() ? null : "[" + ip + "]";
        }
        // IPv4 / 主机名：剥路径与历史误填的端口（端口一律以 httpPort 为准）
        int slash = ip.indexOf('/');
        if (slash >= 0) ip = ip.substring(0, slash);
        int colon = ip.indexOf(':');
        if (colon >= 0) ip = ip.substring(0, colon);
        ip = ip.trim();
        return ip.isEmpty() ? null : ip;
    }

    /**
     * 构造 http://host:port 基础地址（不含尾部路径）。
     */
    public static String httpBase(String rawIp, Integer port) {
        String host = hostForUrl(rawIp);
        if (host == null) return null;
        int p = port != null && port > 0 ? port : 80;
        return "http://" + host + ":" + p;
    }
}
