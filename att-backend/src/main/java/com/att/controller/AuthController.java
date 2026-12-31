package com.att.controller;

import com.att.common.Result;
import com.att.entity.AttRoleMenu;
import com.att.entity.AttUser;
import com.att.mapper.AttRoleMenuMapper;
import com.att.mapper.AttUserMapper;
import com.att.util.JwtUtil;
import com.att.util.PasswordUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /** 登录失败限流：按「账号+IP」与「IP」双维度（内存实现，零依赖） */
    private static final int MAX_FAILS = 5;
    private static final int MAX_FAILS_PER_IP = 30;
    private static final long LOCK_MS = 10 * 60 * 1000L;
    private static final Map<String, long[]> FAIL_STATE = new java.util.concurrent.ConcurrentHashMap<>();
    /** 自助改密原密码失败限流：按「用户+真实IP」防止持旧 Token 高频猜测原密码 */
    private static final int MAX_PWD_FAILS = 5;
    private static final Map<String, long[]> PWD_FAIL_STATE = new java.util.concurrent.ConcurrentHashMap<>();

    private final AttUserMapper userMapper;
    private final AttRoleMenuMapper roleMenuMapper;
    private final JwtUtil jwtUtil;
    private final com.att.service.OpLogService opLog;
    private final com.att.service.PermService permService;

    /**
     * 可选注入：打卡时刻按需查看开关（record.punch.time.visible）。
     * 单测手工构造时可能为 null，此时按「关闭」处理（默认值），不影响既有单测构造方式。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.att.service.AttConfigService configService;

    /** 打卡时刻按需查看开关是否开启（默认关闭；读不到配置即视为关闭） */
    private boolean punchTimeVisible() {
        try {
            return configService != null && configService.punchTimeVisible();
        } catch (Exception e) {
            return false;
        }
    }

    public AuthController(AttUserMapper userMapper, AttRoleMenuMapper roleMenuMapper, JwtUtil jwtUtil,
                          com.att.service.OpLogService opLog, com.att.service.PermService permService) {
        this.userMapper = userMapper;
        this.roleMenuMapper = roleMenuMapper;
        this.jwtUtil = jwtUtil;
        this.opLog = opLog;
        this.permService = permService;
    }

    @PostMapping("/login")
    @com.att.common.AllowAny
    public Result<?> login(@RequestBody Map<String, String> body, jakarta.servlet.http.HttpServletRequest request) {
        String username = body.get("username");
        String password = body.get("password");
        if (username == null || password == null) {
            return Result.fail("用户名或密码不能为空");
        }
        long now = System.currentTimeMillis();
        if (FAIL_STATE.size() > 10000) {
            FAIL_STATE.entrySet().removeIf(e -> e.getValue()[1] <= now);
        }
        // 与拦截器/审计统一按可信代理链解析真实 IP：反代下不能用 remoteAddr（恒为 127.0.0.1，
        // 会让全员共享同一个 IP 限流键，攻击者 30 次失败即可把所有人登录锁死 10 分钟）
        String ip = com.att.util.ClientIpUtil.resolve(request);
        if (ip == null) ip = "";
        String userKey = "U:" + username + "|" + ip;
        String ipKey = "I:" + ip;
        String locked = checkLock(userKey, now, MAX_FAILS);
        if (locked == null) locked = checkLock(ipKey, now, MAX_FAILS_PER_IP);
        if (locked != null) return Result.fail(429, locked);

        AttUser user = userMapper.selectOne(
            new LambdaQueryWrapper<AttUser>()
                .eq(AttUser::getUsername, username)
                .eq(AttUser::getEnabled, 1)
        );
        if (user == null || !PasswordUtil.verify(password, user.getPassword())) {
            String reason = user == null ? "账号不存在或已停用" : "密码错误";
            boolean lockedNow = recordFail(userKey, now, MAX_FAILS);
            boolean ipLockedNow = recordFail(ipKey, now, MAX_FAILS_PER_IP);
            // 失败登录必须留痕：被爆破时这是唯一能事后追溯的线索。
            // 单账号首次即记；同一账号继续失败由 IP 维度限流兜底，不会无限膨胀。
            opLog.logAuth(request, username, "LOGIN_FAIL", reason + "（来源 IP: " + ip + "）");
            if (lockedNow || ipLockedNow) {
                opLog.logAuth(request, username, "LOGIN_LOCKED",
                    "连续失败达阈值，锁定10分钟（" + (ipLockedNow ? "IP 维度" : "账号维度") + "）");
            }
            return Result.fail(401, "用户名或密码错误");
        }
        FAIL_STATE.remove(userKey);
        // 旧格式密码（明文/SHA-256）登录成功后透明升级为 PBKDF2
        if (PasswordUtil.needsRehash(user.getPassword())) {
            AttUser upgrade = new AttUser();
            upgrade.setId(user.getId());
            upgrade.setPassword(PasswordUtil.hash(password));
            userMapper.updateById(upgrade);
        }
        String token = jwtUtil.generateToken(user.getId(), user.getUsername(), user.getRole(), user.getTokenVersion());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", token);
        data.put("username", user.getUsername());
        data.put("role", user.getRole());
        data.put("displayName", user.getDisplayName());
        data.put("attNumber", user.getAttNumber());
        java.util.Set<String> perms = permService.effectiveOf(user);
        data.put("perms", new ArrayList<>(perms));
        data.put("menus", menusOfPerms(perms));
        // 打卡时刻按需查看开关（与 /api/auth/info 同口径）：登录响应即带，避免首屏短暂缺字段
        data.put("punchTimeVisible", punchTimeVisible());
        return Result.ok(data);
    }

    /** 检查锁定；已锁则返回提示语，否则 null */
    private String checkLock(String key, long now, int threshold) {
        long[] st = FAIL_STATE.get(key);
        if (st == null) return null;
        synchronized (st) {
            if (st[1] > now) return "尝试次数过多，请10分钟后再试";
            if (st[1] > 0) { st[0] = 0; st[1] = 0; }
            return null;
        }
    }

    /**
     * 记录一次失败；达到阈值则锁定。
     * @return true 表示本次失败恰好触发了锁定（用于审计区分普通失败与锁定事件）
     */
    private boolean recordFail(String key, long now, int threshold) {
        long[] st = FAIL_STATE.computeIfAbsent(key, k -> new long[]{0, 0});
        synchronized (st) {
            st[0]++;
            if (st[0] >= threshold) {
                st[1] = now + LOCK_MS;
                st[0] = 0;
                return true;
            }
            return false;
        }
    }

    @GetMapping("/info")
    @com.att.common.AllowAny
    public ResponseEntity<?> info(@RequestHeader(value = "Authorization", required = false) String auth) {
        if (auth == null || auth.isBlank()) {
            return ResponseEntity.status(401).body(Result.fail(401, "未登录"));
        }
        String token = auth.startsWith("Bearer ") ? auth.substring(7) : auth;
        Map<String, Object> payload = jwtUtil.parseToken(token);
        if (payload == null || !(payload.get("userId") instanceof Number)) {
            return ResponseEntity.status(401).body(Result.fail(401, "登录已过期，请重新登录"));
        }
        Long userId = ((Number) payload.get("userId")).longValue();
        AttUser user = userMapper.selectById(userId);
        if (user == null || !Integer.valueOf(1).equals(user.getEnabled())) {
            return ResponseEntity.status(401).body(Result.fail(401, "账号不存在或已停用"));
        }
        // 与拦截器同一契约：改密/改角色/停用递增 tokenVersion，旧 Token 不得再读取用户信息与权限清单
        int tokenVer = payload.get("tv") instanceof Number ? ((Number) payload.get("tv")).intValue() : 0;
        int dbVer = user.getTokenVersion() == null ? 0 : user.getTokenVersion();
        if (tokenVer != dbVer) {
            return ResponseEntity.status(401).body(Result.fail(401, "登录状态已失效，请重新登录"));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("username", user.getUsername());
        data.put("role", user.getRole());
        data.put("displayName", user.getDisplayName());
        data.put("attNumber", user.getAttNumber());
        java.util.Set<String> perms = permService.effectiveOf(user);
        data.put("perms", new ArrayList<>(perms));
        data.put("menus", menusOfPerms(perms));
        // 打卡时刻按需查看开关（默认关）：前端（Layout 会把本响应合并进 att_user）据此决定考勤管理员是否显示「查看」入口
        data.put("punchTimeVisible", punchTimeVisible());
        return ResponseEntity.ok(Result.ok(data));
    }

    /**
     * 自助修改密码：任何登录用户可改自己的密码。
     * /api/auth/** 在拦截器白名单内，此处自行解析Token并补齐request属性，
     * 保证审计日志带角色快照（否则ADMIN改密的记录会被MANAGER看到）。
     * 成功后递增tokenVersion（其他旧会话全部失效）并签发新Token，当前会话无感续期。
     */
    @PostMapping("/changePassword")
    @com.att.common.AllowAny
    public Result<?> changePassword(@RequestBody Map<String, String> body, jakarta.servlet.http.HttpServletRequest request) {
        String auth = request.getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            return Result.fail(401, "未登录，请先登录");
        }
        Map<String, Object> payload = jwtUtil.parseToken(auth.substring(7));
        if (payload == null || !(payload.get("userId") instanceof Number)) {
            return Result.fail(401, "登录已过期，请重新登录");
        }
        Long userId = ((Number) payload.get("userId")).longValue();
        AttUser user = userMapper.selectById(userId);
        if (user == null || !Integer.valueOf(1).equals(user.getEnabled())) {
            return Result.fail(401, "账号不存在或已停用");
        }
        // 与拦截器同一契约：改密/改角色后的旧 Token 不得再调用改密接口
        int tokenVer = payload.get("tv") instanceof Number ? ((Number) payload.get("tv")).intValue() : 0;
        int dbVer = user.getTokenVersion() == null ? 0 : user.getTokenVersion();
        if (tokenVer != dbVer) {
            return Result.fail(401, "登录状态已失效，请重新登录");
        }
        // 补齐审计所需属性（拦截器对 /api/auth/** 不处理）
        request.setAttribute("userId", userId);
        request.setAttribute("username", user.getUsername());
        request.setAttribute("role", user.getRole());

        String oldPwd = body.get("oldPassword");
        String newPwd = body.get("newPassword");
        if (oldPwd == null || oldPwd.isBlank() || newPwd == null || newPwd.isBlank()) {
            return Result.fail(400, "原密码与新密码不能为空");
        }
        // 原密码校验失败限流：防止持有旧 Token 的攻击者无限次猜测原密码
        long now = System.currentTimeMillis();
        if (PWD_FAIL_STATE.size() > 10000) {
            PWD_FAIL_STATE.entrySet().removeIf(e -> e.getValue()[1] <= now);
        }
        String pwdIp = com.att.util.ClientIpUtil.resolve(request);
        if (pwdIp == null) pwdIp = "";
        String pwdKey = "C:" + userId + "|" + pwdIp;
        String pwdLocked = checkLock(pwdKey, now, MAX_PWD_FAILS);
        if (pwdLocked != null) return Result.fail(429, pwdLocked);
        if (!PasswordUtil.verify(oldPwd, user.getPassword())) {
            boolean lockedNow = recordFail(pwdKey, now, MAX_PWD_FAILS);
            opLog.log(request, "PASSWORD_CHANGE_FAIL", user.getUsername(), "原密码不正确");
            if (lockedNow) {
                opLog.log(request, "PASSWORD_CHANGE_LOCKED", user.getUsername(), "连续失败达阈值，锁定10分钟");
            }
            return Result.fail(400, "原密码不正确");
        }
        PWD_FAIL_STATE.remove(pwdKey);
        if (newPwd.length() < 6) {
            return Result.fail(400, "新密码长度至少6位");
        }
        if (newPwd.length() > 64) {
            return Result.fail(400, "新密码长度不能超过64位");
        }
        if (PasswordUtil.verify(newPwd, user.getPassword())) {
            return Result.fail(400, "新密码不能与原密码相同");
        }
        int newVer = (user.getTokenVersion() == null ? 0 : user.getTokenVersion()) + 1;
        AttUser u = new AttUser();
        u.setId(userId);
        u.setPassword(PasswordUtil.hash(newPwd));
        u.setTokenVersion(newVer);
        userMapper.updateById(u);
        opLog.log(request, "PASSWORD_CHANGE", user.getUsername(), null);
        // 签发携带新tokenVersion的Token，前端替换后当前会话不中断
        String token = jwtUtil.generateToken(userId, user.getUsername(), user.getRole(), newVer);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", token);
        return Result.ok(data);
    }

    /**
     * 角色可访问菜单：ADMIN固定全量，其余查配置表
     */
    private List<String> menusOfRole(String role) {
        if (com.att.common.Roles.isSuperAdmin(role)) {
            return List.of("dashboard", "record", "daily", "exception", "person",
                "device", "rule", "whitelist", "holiday", "import", "user");
        }
        // 员工角色固定仅有"我的考勤"，不可裁剪
        if ("EMPLOYEE".equals(role)) {
            return List.of("my");
        }
        return roleMenuMapper.selectList(new LambdaQueryWrapper<AttRoleMenu>()
                .eq(AttRoleMenu::getRole, role))
            .stream().map(AttRoleMenu::getMenuKey).collect(Collectors.toList());
    }

    /** 由有效权限推导侧边栏菜单（菜单可见性 = 对应查看类权限） */
    private static final java.util.Map<String, String> PERM_TO_MENU = java.util.Map.ofEntries(
        java.util.Map.entry("dashboard.view", "dashboard"),
        java.util.Map.entry("record.view", "record"),
        java.util.Map.entry("daily.view", "daily"),
        java.util.Map.entry("exception.view", "exception"),
        java.util.Map.entry("person.view", "person"),
        java.util.Map.entry("department.view", "department"),
        java.util.Map.entry("device.view", "device"),
        java.util.Map.entry("rule.view", "rule"),
        java.util.Map.entry("whitelist.view", "whitelist"),
        java.util.Map.entry("holiday.view", "holiday"),
        java.util.Map.entry("import.record", "import"),
        java.util.Map.entry("user.view", "user"),
        java.util.Map.entry("oplog.view", "oplog"),
        java.util.Map.entry("system.config", "sysconfig"),
        java.util.Map.entry("my.view", "my"));

    private List<String> menusOfPerms(java.util.Set<String> perms) {
        List<String> keys = new ArrayList<>();
        for (String code : PERM_TO_MENU.keySet()) {
            if (perms.contains(code)) keys.add(PERM_TO_MENU.get(code));
        }
        // 外部考勤页与系统设置同属 system.config 权限：拥有系统配置权限即可见独立菜单
        if (perms.contains("system.config") && !keys.contains("zk")) keys.add("zk");
        // 请假/外出核销页复用 exception.view 权限：能看异常考勤即可见核销菜单（两个功能同源，权限人群一致）
        if (perms.contains("exception.view") && !keys.contains("leaveoff")) keys.add("leaveoff");
        // 保持侧边栏固定顺序
        List<String> order = List.of("my", "dashboard", "record", "daily", "exception", "leaveoff", "person",
            "department", "device", "zk", "rule", "whitelist", "holiday", "import", "oplog", "user", "sysconfig");
        keys.sort(java.util.Comparator.comparingInt(order::indexOf));
        return keys;
    }
}

