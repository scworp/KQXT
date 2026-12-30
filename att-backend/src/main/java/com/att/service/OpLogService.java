package com.att.service;

import com.att.entity.AttOpLog;
import com.att.mapper.AttOpLogMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * 操作审计：记录关键写操作，审计失败绝不影响业务主流程
 */
@Service
public class OpLogService {

    private static final Logger log = LoggerFactory.getLogger(OpLogService.class);

    private final AttOpLogMapper opLogMapper;

    public OpLogService(AttOpLogMapper opLogMapper) {
        this.opLogMapper = opLogMapper;
    }

    /**
     * 无请求上下文的审计（定时任务、后台自动处理）。
     * <p>
     * 定时任务删除/覆盖数据时也必须留痕——审计的价值恰在于"用户没点按钮但也发生了"的动作。
     * 操作人记为 system，角色记为 SYSTEM，IP 记 "-"。
     */
    public void logSystem(String action, String target, String detail) {
        logSystem(action, target, detail, "-");
    }

    /**
     * 带来源 IP 的系统审计：设备自动注册/人员同步没有登录态，审计里必须留下设备 SN 与真实来源 IP，
     * 否则事后无法区分"内网考勤机同步"和"伪造 SN 的私网终端"。
     */
    public void logSystem(String action, String target, String detail, String ip) {
        try {
            AttOpLog l = new AttOpLog();
            l.setUsername("system");
            l.setOperatorRole("SYSTEM");
            l.setAction(action);
            l.setTarget(target);
            l.setDetail(detail);
            l.setIp(ip == null || ip.isBlank() ? "-" : ip);
            l.setCreateTime(LocalDateTime.now());
            opLogMapper.insert(l);
        } catch (Exception e) {
            log.warn("系统审计写入失败: {}", e.getMessage());
        }
    }

    /**
     * 登录类审计：登录请求注定没有登录态（request 里无 userId/role），
     * 用户名与动作由调用方直接指定。角色统一记 null（视为非 ADMIN），
     * 让考勤管理员也能在审计里看到失败登录——这正是排查"是不是被爆破"的关键线索。
     */
    public void logAuth(HttpServletRequest request, String username, String action, String detail) {
        try {
            AttOpLog l = new AttOpLog();
            // 不记录 userId：失败登录不代表该账号已被认证，避免与"该用户的操作"混淆
            l.setUsername(username == null || username.isBlank() ? "-" : username);
            l.setOperatorRole(null);
            l.setAction(action);
            l.setTarget(username == null || username.isBlank() ? "-" : username);
            l.setDetail(detail);
            l.setIp(com.att.util.ClientIpUtil.resolve(request));
            l.setCreateTime(LocalDateTime.now());
            opLogMapper.insert(l);
        } catch (Exception e) {
            log.warn("登录审计写入失败: {}", e.getMessage());
        }
    }

    public void log(HttpServletRequest request, String action, String target, String detail) {
        try {
            AttOpLog l = new AttOpLog();
            Object uid = request.getAttribute("userId");
            if (uid instanceof Long) l.setUserId((Long) uid);
            l.setUsername((String) request.getAttribute("username"));
            l.setOperatorRole((String) request.getAttribute("role"));
            l.setAction(action);
            l.setTarget(target);
            l.setDetail(detail);
            // 统一真实 IP 解析：仅在本机反代场景才采信 XFF，避免客户端伪造 IP 污染审计日志
            l.setIp(com.att.util.ClientIpUtil.resolve(request));
            l.setCreateTime(LocalDateTime.now());
            opLogMapper.insert(l);
        } catch (Exception e) {
            log.warn("操作审计写入失败: {}", e.getMessage());
        }
    }
}
