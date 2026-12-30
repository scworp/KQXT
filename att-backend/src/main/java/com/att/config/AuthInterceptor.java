package com.att.config;

import com.att.common.Result;
import com.att.entity.AttUser;
import com.att.mapper.AttUserMapper;
import com.att.util.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Map;

/**
 * 登录认证拦截器
 * 白名单：/api/auth/**, /api/record/webhook
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    private static final ObjectMapper mapper = new ObjectMapper();

    private final JwtUtil jwtUtil;
    private final AttUserMapper userMapper;
    private final com.att.service.PermService permService;
    private final String webhookSecret;
    private final String iclockSecret;
    private final String iclockAllowPrefixes;

    private static final Logger log = LoggerFactory.getLogger(AuthInterceptor.class);

    public AuthInterceptor(JwtUtil jwtUtil, AttUserMapper userMapper, com.att.service.PermService permService,
                           @org.springframework.beans.factory.annotation.Value("${att.webhook.secret:}") String webhookSecret,
                           @org.springframework.beans.factory.annotation.Value("${att.iclock.secret:}") String iclockSecret,
                           @org.springframework.beans.factory.annotation.Value("${att.iclock.allow-prefixes:}") String iclockAllowPrefixes) {
        this.jwtUtil = jwtUtil;
        this.userMapper = userMapper;
        this.permService = permService;
        this.webhookSecret = webhookSecret;
        this.iclockSecret = iclockSecret;
        this.iclockAllowPrefixes = iclockAllowPrefixes == null ? "" : iclockAllowPrefixes;
        if (isBlank(webhookSecret)) {
            log.warn("设备 Webhook 未配置密钥（ATT_WEBHOOK_SECRET），仅允许本机请求；跨网部署请立即配置");
        }
        if (isBlank(iclockSecret)) {
            if (isBlank(this.iclockAllowPrefixes)) {
                log.warn("中控 /iclock 未配置密钥（ATT_ICLOCK_SECRET），回退内网私有地址段信任；生产环境强烈建议配置密钥");
            } else {
                log.warn("中控 /iclock 未配置密钥（ATT_ICLOCK_SECRET），回退内网私有地址段 + 自定义前缀信任");
            }
        }
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        // OPTIONS 预检放行
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) return true;

        // 显式豁免接口（登录/设备回调等，由 @AllowAny 标注）
        if (isAllowAny(handler)) return true;

        String path = request.getRequestURI();
        if (path.startsWith("/api/auth/")) return true;
        // 非API请求（前端页面、静态资源）放行：登录态由前端路由与API鉴权共同保证
        if (!path.startsWith("/api")) {
            // 中控Push协议端点：设备固件无法携带自定义URL/头，鉴权以“内网地址段放行 + 可选密钥”实现
            if (path.startsWith("/iclock/") && !iclockAllowed(request)) {
                writeError(response, 401, "设备来源不受信（非内网白名单且密钥无效）");
                return false;
            }
            return true;
        }
        // 设备webhook不走用户Token，改用设备密钥
        if (path.equals("/api/record/webhook")) {
            if (!webhookKeyOk(request)) {
                writeError(response, 401, "设备密钥无效");
                return false;
            }
            return true;
        }

        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            writeError(response, 401, "未登录，请先登录");
            return false;
        }
        String token = auth.substring(7);
        Map<String, Object> payload = jwtUtil.parseToken(token);
        if (payload == null || !(payload.get("userId") instanceof Number)) {
            writeError(response, 401, "登录已过期，请重新登录");
            return false;
        }
        // 校验账号状态与Token版本：改密/改角色后旧Token立即失效，停用账号即时生效
        Long userId = ((Number) payload.get("userId")).longValue();
        AttUser user = userMapper.selectById(userId);
        if (user == null || !Integer.valueOf(1).equals(user.getEnabled())) {
            writeError(response, 401, "账号不存在或已停用");
            return false;
        }
        int tokenVer = payload.get("tv") instanceof Number ? ((Number) payload.get("tv")).intValue() : 0;
        int dbVer = user.getTokenVersion() == null ? 0 : user.getTokenVersion();
        if (tokenVer != dbVer) {
            writeError(response, 401, "登录状态已失效，请重新登录");
            return false;
        }

        // 将用户信息存入request属性（角色以数据库为准，避免Token内角色过期）
        String role = user.getRole();
        request.setAttribute("userId", userId);
        request.setAttribute("username", user.getUsername());
        request.setAttribute("role", role);

        // 功能点权限校验：接口上的 @RequirePerm 注解即权限声明（启动期已强制全量标注）
        String[] need = requiredPerms(handler);
        if (need == null) {
            // 理论上启动扫描已阻止此类接口上线，这里兜底拒绝，避免漏标变放行
            log.error("接口未声明权限注解，已拒绝访问: {} {}", request.getMethod(), path);
            writeError(response, 403, "接口未配置权限，请联系管理员");
            return false;
        }
        if (need.length > 0) {
            java.util.Set<String> mine = permService.effectiveOf(user);
            for (String code : need) {
                if (!mine.contains(code)) {
                    writeError(response, 403, "权限不足，无法执行该操作");
                    return false;
                }
            }
        }
        return true;
    }

    /** 注解值：@AllowAny 由前置步骤处理；此处返回 null 表示未标注 */
    private String[] requiredPerms(Object handler) {
        if (!(handler instanceof org.springframework.web.method.HandlerMethod hm)) return new String[0];
        com.att.common.RequirePerm rp = hm.getMethodAnnotation(com.att.common.RequirePerm.class);
        if (rp == null) rp = hm.getBeanType().getAnnotation(com.att.common.RequirePerm.class);
        return rp == null ? null : rp.value();
    }

    private boolean isAllowAny(Object handler) {
        if (!(handler instanceof org.springframework.web.method.HandlerMethod hm)) return false;
        return hm.getMethodAnnotation(com.att.common.AllowAny.class) != null
            || hm.getBeanType().getAnnotation(com.att.common.AllowAny.class) != null;
    }

    /**
     * 设备密钥校验：支持 X-Device-Key 请求头或 key URL参数（兼容仅能配URL的终端）。
     * 未配置 att.webhook.secret 时不启用，保持对现有设备的兼容。
     */
    private boolean webhookKeyOk(HttpServletRequest request) {
        return deviceKeyOk(request, webhookSecret);
    }

    /** 通用设备密钥校验；密钥为空时仅放行本机请求（不再无条件放行） */
    private boolean deviceKeyOk(HttpServletRequest request, String secret) {
        String key = request.getHeader("X-Device-Key");
        if (key == null || key.isBlank()) key = request.getParameter("key");
        if (secret == null || secret.isBlank()) {
            // 未配置密钥的环境：仅允许本机直连（反代转发的公网请求真实 IP 非环回，会被拒绝）
            return com.att.util.ClientIpUtil.isLoopback(com.att.util.ClientIpUtil.resolve(request));
        }
        if (key == null) return false;
        return java.security.MessageDigest.isEqual(
            secret.getBytes(java.nio.charset.StandardCharsets.UTF_8),
            key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * 中控 /iclock 放行判定：
     * 已配置 att.iclock.secret 时**必须**携带正确密钥（X-Device-Key 或 ?key=），
     * 不再按来源 IP 放行——此前「密钥 OR 内网 IP」会使同网段任意主机绕过密钥伪造打卡。
     * 仅当未配置密钥（如本机联调/回归）时，才回退信任内网私有地址段 + att.iclock.allow-prefixes。
     */
    private boolean iclockAllowed(HttpServletRequest request) {
        if (!isBlank(iclockSecret)) {
            String key = request.getHeader("X-Device-Key");
            if (key == null || key.isBlank()) key = request.getParameter("key");
            if (key == null) return false;
            return java.security.MessageDigest.isEqual(
                iclockSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        // 未配置密钥的联调/回归环境：用真实客户端 IP 判断（反代部署时 remoteAddr 恒为 127.0.0.1）
        return isTrustedIp(com.att.util.ClientIpUtil.resolve(request));
    }

    private boolean isTrustedIp(String addr) {
        // 必须先确认是合法 IP 字面量：否则 "10.evil" 之类字符串会被 startsWith("10.") 误判为内网
        if (addr == null || !com.att.util.ClientIpUtil.isIpLiteral(addr)) return false;
        if (isLoopback(addr)) return true;
        if (addr.startsWith("10.") || addr.startsWith("192.168.")) return true;
        if (addr.startsWith("172.")) {
            try {
                int second = Integer.parseInt(addr.split("\\.")[1]);
                if (second >= 16 && second <= 31) return true;
            } catch (Exception ignore) { }
        }
        for (String p : iclockAllowPrefixes.split(",")) {
            if (!p.isBlank() && addr.startsWith(p.trim())) return true;
        }
        return false;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /** 本机地址判定：127.0.0.1 / ::1 / 0:0:0:0:0:0:0:1 */
    private static boolean isLoopback(String addr) {
        if (addr == null) return false;
        return "127.0.0.1".equals(addr) || "::1".equals(addr) || "0:0:0:0:0:0:0:1".equals(addr);
    }

    private void writeError(HttpServletResponse response, int code, String msg) throws Exception {
        response.setContentType("application/json;charset=UTF-8");
        response.setStatus(code);
        response.getWriter().write(mapper.writeValueAsString(Result.fail(code, msg)));
    }
}
