package com.att.util;

import com.att.entity.AttDevice;
import com.att.service.HikvisionIsapiService;

import java.util.Locale;

/**
 * 设备入参统一校验（D-11 / D-12）。
 * <p>
 * 控制器只负责调用这里，把所有字段约束集中在一个可单测的纯函数里：
 * <ul>
 *   <li>pullMode 白名单 + 大小写归一到 push / 4370 / HIK / DAHUA（未知值拒绝，避免前端误判为 ADMS）；</li>
 *   <li>httpPort 1~65535、pullIntervalMin 1~1440；</li>
 *   <li>httpPath 按模式校验（HIK 走严格相对路径规则，DAHUA 走 CGI 查询串字符集与长度）；</li>
 *   <li>文本字段长度/控制字符上限，机器号/SN/型号/账号均不得夹带控制字符；</li>
 *   <li>拉取模式必须有合法 IP，HTTP 拉取模式必须有 Web 账号；</li>
 *   <li>IP 只接受字面量（拒绝域名/链路本地/组播/0.0.0.0），IPv6 允许但必须是合法字面量。</li>
 * </ul>
 * 校验通过时会就地归一化字段（trim、模式大写、IP 去方括号），返回 null；失败返回给用户看的中文原因。
 */
public final class DeviceValidator {

    private DeviceValidator() { }

    private static final int MAX_MACHINE_NO = 64;
    private static final int MAX_SN = 64;
    private static final int MAX_MODEL = 100;
    private static final int MAX_IP = 64;
    private static final int MAX_HTTP_USER = 64;
    private static final int MAX_HTTP_PATH = 256;
    private static final int MAX_CRED = 128;

    /**
     * 归一化并校验设备入参。
     *
     * @return null 表示通过（入参字段已被归一化）；否则为错误提示
     */
    public static String normalizeAndValidate(AttDevice d) {
        if (d == null) return "设备参数为空";

        // ---- 对接模式：白名单 + 大写归一 ----
        String rawMode = d.getPullMode();
        String mode;
        if (rawMode == null || rawMode.isBlank()) {
            mode = "push";
        } else {
            String up = rawMode.trim().toUpperCase(Locale.ROOT);
            if ("PUSH".equals(up)) mode = "push";
            else if ("4370".equals(up) || "HIK".equals(up) || "DAHUA".equals(up)) mode = up;
            else return "对接模式不合法（只支持 push / 4370 / HIK / DAHUA）：" + rawMode;
        }
        d.setPullMode(mode);

        // ---- 文本字段：trim + 长度 + 控制字符 ----
        String machineNo = trimToNull(d.getMachineNo());
        if (machineNo == null) return "机器号必填";
        if (machineNo.length() > MAX_MACHINE_NO) return "机器号不能超过 " + MAX_MACHINE_NO + " 字符";
        if (hasControl(machineNo)) return "机器号不能包含控制字符";
        d.setMachineNo(machineNo);

        String sn = trimToNull(d.getSn());
        if (sn != null) {
            if (sn.length() > MAX_SN) return "SN序列号不能超过 " + MAX_SN + " 字符";
            if (hasControl(sn)) return "SN序列号不能包含控制字符";
        }
        d.setSn(sn);

        String model = trimToNull(d.getModel());
        if (model != null) {
            if (model.length() > MAX_MODEL) return "型号不能超过 " + MAX_MODEL + " 字符";
            if (hasControl(model)) return "型号不能包含控制字符";
        }
        d.setModel(model);

        // ---- IP：仅 IP 字面量，IPv6 也接受；去方括号归一 ----
        String ipRaw = trimToNull(d.getDeviceIp());
        if (ipRaw != null) {
            if ("[]".equals(ipRaw) || (ipRaw.startsWith("[") && ipRaw.endsWith("]") && ipRaw.length() > 2)) {
                ipRaw = ipRaw.substring(1, ipRaw.length() - 1).trim();
            }
            if (ipRaw.length() > MAX_IP) return "设备IP长度不合法";
            String ipErr = validateIp(ipRaw);
            if (ipErr != null) return ipErr;
            d.setDeviceIp(ipRaw);
        } else {
            d.setDeviceIp(null);
        }
        boolean pullMode = !"push".equals(mode);
        if (pullMode && d.getDeviceIp() == null) return "拉取模式必须填写设备 IP";

        // ---- 数值范围 ----
        if (d.getPullIntervalMin() != null
            && (d.getPullIntervalMin() < 1 || d.getPullIntervalMin() > 1440)) {
            return "拉取间隔需在 1~1440 分钟之间";
        }
        if (d.getHttpPort() != null && (d.getHttpPort() < 1 || d.getHttpPort() > 65535)) {
            return "HTTP 端口需在 1~65535 之间";
        }
        if (d.getPullEnabled() != null && d.getPullEnabled() != 0 && d.getPullEnabled() != 1) {
            return "自动抓取开关只能是 0 或 1";
        }

        // ---- HTTP 拉取字段 ----
        boolean httpPull = "HIK".equals(mode) || "DAHUA".equals(mode);
        String httpUser = trimToNull(d.getHttpUser());
        if (httpUser != null) {
            if (httpUser.length() > MAX_HTTP_USER) return "Web 账号不能超过 " + MAX_HTTP_USER + " 字符";
            if (hasControl(httpUser)) return "Web 账号不能包含控制字符";
        }
        if (httpPull && httpUser == null) return "HTTP 拉取模式必须填写 Web 账号";
        d.setHttpUser(httpUser);

        String httpPass = d.getHttpPass();
        if (httpPass != null) {
            if (httpPass.isBlank()) {
                httpPass = null; // 留空=不修改
            } else if (httpPass.length() > MAX_CRED) {
                return "Web 密码不能超过 " + MAX_CRED + " 字符";
            } else if (hasControl(httpPass)) {
                return "Web 密码不能包含控制字符";
            }
        }
        d.setHttpPass(httpPass);

        String commKey = trimToNull(d.getCommKey());
        if (commKey != null) {
            if (commKey.length() > MAX_CRED) return "通讯密码不能超过 " + MAX_CRED + " 字符";
            if (!commKey.matches("[0-9a-fA-F]+")) return "通讯密码只能是数字或十六进制字符";
        }
        d.setCommKey(commKey);

        String httpPath = trimToNull(d.getHttpPath());
        if (httpPath != null) {
            if (httpPath.length() > MAX_HTTP_PATH) return "路径/查询配置不能超过 " + MAX_HTTP_PATH + " 字符";
            if (hasControl(httpPath)) return "路径/查询配置不能包含控制字符";
            if ("HIK".equals(mode)) {
                String err = HikvisionIsapiService.validateHttpPath(httpPath);
                if (err != null) return err;
            } else if ("DAHUA".equals(mode)) {
                String err = validateDahuaQuery(httpPath);
                if (err != null) return err;
            } else if (httpPath.contains("://") || httpPath.contains("@")) {
                return "路径配置不能包含协议头或 @";
            }
        }
        d.setHttpPath(httpPath);

        return null;
    }

    /**
     * 大华 CGI 查询串校验（D-11）：httpPath 会拼在 /cgi-bin/recordFinder.cgi? 之后，
     * 拒绝空白、控制字符、URL 协议头与 @，并限制安全字符集与长度（兼容历史完整的 recordFinder.cgi? 前缀）。
     */
    public static String validateDahuaQuery(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String p = raw.trim();
        if (p.length() > MAX_HTTP_PATH) return "记录查询配置不能超过 " + MAX_HTTP_PATH + " 字符";
        if (p.contains("://")) return "记录查询配置不能包含协议头";
        if (p.contains("@")) return "记录查询配置不能包含 @";
        if (p.contains("#")) return "记录查询配置不能包含 #";
        if (!p.matches("^[A-Za-z0-9_=&./%\\-]+$")) {
            return "记录查询配置含非法字符（只允许字母数字及 _ = & . / % -）";
        }
        if (p.contains("..")) return "记录查询配置不能包含 ..";
        return null;
    }

    /**
     * IP 字面量校验（防 SSRF / DNS 重绑定）：
     * 只接受 IPv4/IPv6 字面量，拒绝域名、链路本地(169.254/fe80)、组播、0.0.0.0。
     * 允许内网私有段与环回（设备通常在内网，调试时常用 127.0.0.1）。
     */
    public static String validateIp(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String v = raw.trim();
        if (v.startsWith("[") && v.endsWith("]") && v.length() > 2) v = v.substring(1, v.length() - 1).trim();
        if (v.isEmpty()) return "设备IP不能为空";
        if (!v.matches("[0-9a-fA-F:.]+") || !ClientIpUtil.isIpLiteral(v)) {
            return "设备IP必须是 IP 地址（不支持域名）";
        }
        try {
            java.net.InetAddress addr = java.net.InetAddress.getByName(v);
            if (addr.isAnyLocalAddress()) return "设备IP不能是 0.0.0.0";
            if (addr.isLinkLocalAddress()) return "设备IP不能是链路本地地址（169.254.x / fe80::）";
            if (addr.isMulticastAddress()) return "设备IP不能是组播地址";
            return null;
        } catch (Exception e) {
            return "设备IP格式不合法: " + v;
        }
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static boolean hasControl(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) return true;
        }
        return false;
    }
}
