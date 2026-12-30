package com.att.util;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 外部考勤接口同步配置校验（baseUrl / 账号 / 密码 / 回看天数 / 拉取间隔）。
 * <p>
 * baseUrl 由系统设置页配置、服务端主动发起 HTTP 请求，必须严格校验：
 * 只允许 http/https、禁止 userinfo（防止 http://host@evil 形式绕过）、禁止 query/fragment，
 * 并限制长度与控制字符；同时拒绝环回、链路本地、未指定、组播等 SSRF 高危目标
 * （默认禁止，仅本机联调可通过 att.zk.allow-loopback=true 显式放开环回）。
 */
public final class ZkSyncValidator {

    private ZkSyncValidator() { }

    public static final String DEFAULT_BASE_URL = "http://192.0.2.10:5016";
    public static final int MAX_BASE_URL_LEN = 200;
    public static final int MAX_USERNAME_LEN = 64;
    public static final int MAX_PASSWORD_LEN = 256;
    public static final int MAX_LOOKBACK_DAYS = 30;
    public static final int MAX_INTERVAL_MIN = 1440;
    public static final int DEFAULT_LOOKBACK_DAYS = 2;
    public static final int DEFAULT_INTERVAL_MIN = 10;
    public static final int DEFAULT_RETENTION_DAYS = 180;
    public static final int MAX_RETENTION_DAYS = 3650;

    /** 仅本机联调/回归测试时放开环回地址；生产保持 false（由 Spring 配置注入） */
    private static volatile boolean allowLoopback = false;

    public static void setAllowLoopback(boolean allow) {
        allowLoopback = allow;
    }

    public static boolean isAllowLoopback() {
        return allowLoopback;
    }

    /** 校验并归一化接口地址（去首尾空白与尾部斜杠） */
    public static String normalizeBaseUrl(String raw) {
        String v = raw == null ? "" : raw.trim();
        if (v.isEmpty()) throw new IllegalArgumentException("接口地址不能为空");
        if (v.length() > MAX_BASE_URL_LEN) {
            throw new IllegalArgumentException("接口地址最长 " + MAX_BASE_URL_LEN + " 个字符");
        }
        if (hasControlChar(v) || v.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("接口地址不能包含空白或控制字符");
        }
        URI uri;
        try {
            uri = URI.create(v);
        } catch (Exception e) {
            throw new IllegalArgumentException("接口地址格式不正确");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("接口地址必须以 http:// 或 https:// 开头");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("接口地址缺少主机名或 IP");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("接口地址不能包含账号密码信息");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("接口地址不能包含查询参数（?）或片段（#）");
        }
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw new IllegalArgumentException("接口地址端口需在 1~65535 之间");
        }
        if (isForbiddenTarget(uri.getHost())) {
            throw new IllegalArgumentException("接口地址不能指向环回、链路本地、未指定或组播地址");
        }
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        return v;
    }

    /** 账号：允许为空（关闭状态下可先不填），保存/启用时再校验非空 */
    public static String normalizeUsername(String raw) {
        String v = raw == null ? "" : raw.trim();
        if (v.length() > MAX_USERNAME_LEN) {
            throw new IllegalArgumentException("账号最长 " + MAX_USERNAME_LEN + " 个字符");
        }
        if (hasControlChar(v)) throw new IllegalArgumentException("账号不能包含控制字符");
        return v;
    }

    /** 密码：空/空白返回 null（表示不修改已保存密码）；否则校验长度与控制字符 */
    public static String normalizePasswordOrNull(String raw) {
        if (raw == null || raw.isBlank()) return null;
        if (raw.length() > MAX_PASSWORD_LEN) {
            throw new IllegalArgumentException("密码最长 " + MAX_PASSWORD_LEN + " 个字符");
        }
        if (hasControlChar(raw)) throw new IllegalArgumentException("密码不能包含控制字符");
        return raw;
    }

    public static int normalizeLookbackDays(Integer raw) {
        if (raw == null) return DEFAULT_LOOKBACK_DAYS;
        if (raw < 0 || raw > MAX_LOOKBACK_DAYS) {
            throw new IllegalArgumentException("回看天数需在 0~" + MAX_LOOKBACK_DAYS + " 之间");
        }
        return raw;
    }

    public static int normalizeIntervalMin(Integer raw) {
        if (raw == null) return DEFAULT_INTERVAL_MIN;
        if (raw < 1 || raw > MAX_INTERVAL_MIN) {
            throw new IllegalArgumentException("拉取间隔需在 1~" + MAX_INTERVAL_MIN + " 分钟之间");
        }
        return raw;
    }

    /** 拉取方式：空=按间隔（兼容老配置）；仅允许 INTERVAL / FIXED */
    public static String normalizeMode(String raw) {
        String v = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (v.isEmpty()) return AttPullSchedule.MODE_INTERVAL;
        if (!AttPullSchedule.MODE_INTERVAL.equals(v) && !AttPullSchedule.MODE_FIXED.equals(v)) {
            throw new IllegalArgumentException("拉取方式只能是 INTERVAL（按间隔）或 FIXED（每天定时）");
        }
        return v;
    }

    /**
     * 解析并严格校验每天定时拉取时刻（如 "10:10,14:40"）。
     * 与设备拉取的容错解析不同：配置保存必须指出非法项，避免存进"永远不触发"的时刻。
     */
    public static List<LocalTime> normalizeFixedTimes(String raw) {
        List<LocalTime> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        for (String part : raw.split("[,，;；\\s]+")) {
            if (part == null || part.isBlank()) continue;
            LocalTime t = AttPullSchedule.parseTime(part.trim());
            if (t == null) {
                throw new IllegalArgumentException("定时拉取时刻格式应为 HH:mm（如 10:10,14:40）");
            }
            if (!out.contains(t)) out.add(t);
        }
        out.sort(null);
        if (out.size() > AttPullSchedule.MAX_FIXED_TIMES) {
            throw new IllegalArgumentException("定时拉取时刻最多 " + AttPullSchedule.MAX_FIXED_TIMES + " 个");
        }
        return out;
    }

    /** 镜像表保留天数：0 表示不自动清理；默认 180 天 */
    public static int normalizeRetentionDays(Integer raw) {
        if (raw == null) return DEFAULT_RETENTION_DAYS;
        if (raw < 0 || raw > MAX_RETENTION_DAYS) {
            throw new IllegalArgumentException("镜像保留天数需在 0~" + MAX_RETENTION_DAYS + " 之间");
        }
        return raw;
    }

    /**
     * SSRF 目标限制：拒绝环回（127/8、::1、localhost）、链路本地（169.254/16、fe80::/10）、
     * 未指定（0.0.0.0/8、::）与组播/保留地址；私有内网段（10/172.16/192.168）按业务需要放行。
     * 域名会解析后检查所有结果，解析失败不阻断（避免 DNS 暂时异常导致保存失败）。
     */
    public static boolean isForbiddenTarget(String host) {
        return isForbiddenTarget(host, allowLoopback);
    }

    /**
     * 显式指定是否允许环回的目标校验，供消息提醒等不依赖外部同步联调开关的调用方使用（传 false）。
     */
    public static boolean isForbiddenTarget(String host, boolean allowLoopbackAddr) {
        if (host == null || host.isBlank()) return true;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) h = h.substring(1, h.length() - 1);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        boolean localAlias = h.equals("localhost") || h.endsWith(".localhost") || h.equals("localhost.localdomain");
        if (localAlias && !allowLoopbackAddr) return true;
        InetAddress[] addrs;
        try {
            if (isIpLiteral(h)) {
                addrs = new InetAddress[]{InetAddress.getByName(h)};
            } else {
                addrs = InetAddress.getAllByName(h);
            }
        } catch (UnknownHostException | SecurityException e) {
            return false;
        } catch (Exception e) {
            return false;
        }
        for (InetAddress a : addrs) {
            if (a == null) continue;
            if (a.isLoopbackAddress()) {
                if (!allowLoopbackAddr) return true;
                continue;
            }
            if (a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isMulticastAddress()) return true;
            if (a instanceof Inet4Address) {
                byte[] b = a.getAddress();
                int first = b[0] & 0xff;
                if (first == 0 || first >= 224) return true; // 0.0.0.0/8 与 224+ 组播/保留/广播
            }
        }
        return false;
    }

    private static boolean isIpLiteral(String h) {
        if (h.indexOf(':') >= 0) return true;
        return h.matches("\\d{1,3}(\\.\\d{1,3}){3}");
    }

    private static boolean hasControlChar(String s) {
        return s != null && s.codePoints().anyMatch(Character::isISOControl);
    }
}
