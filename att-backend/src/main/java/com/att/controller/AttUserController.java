package com.att.controller;

import com.att.common.Result;
import com.att.entity.AttUser;
import com.att.mapper.AttUserMapper;
import com.att.service.OpLogService;
import com.att.util.PasswordUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/user")
public class AttUserController {

    private final AttUserMapper userMapper;
    private final OpLogService opLog;
    private final com.att.service.PermService permService;
    private final com.att.service.AttPersonService personService;

    public AttUserController(AttUserMapper userMapper, OpLogService opLog,
                             com.att.service.PermService permService,
                             com.att.service.AttPersonService personService) {
        this.userMapper = userMapper;
        this.opLog = opLog;
        this.permService = permService;
        this.personService = personService;
    }

    /** 当前操作者账号 */
    private AttUser actor(HttpServletRequest request) {
        Object uid = request.getAttribute("userId");
        return uid instanceof Long ? userMapper.selectById((Long) uid) : null;
    }

    /**
     * 新建/修改账号的角色是否可分配：统一走 {@link PermService#canAssignRole}（纯函数策略，便于单测）。
     * 仅超管可分配 ADMIN/MANAGER；"查看员/员工"这类下级基础角色按层级放行，
     * 避免因角色模板漂移（如 VIEWER 含 my.view 而 MANAGER 没有）或个人 DENY 导致管理员建号时
     * 角色下拉只剩"员工"。
     */
    private boolean canAssignRole(HttpServletRequest request, String role) {
        AttUser a = actor(request);
        return a != null && permService.canAssignRole(a, role);
    }

    /**
     * 当前登录者可分配的角色清单（前端新增/编辑账号的角色下拉数据源）。
     * <p>
     * 必须由后端实时计算而非前端用登录快照过滤：登录快照与库中角色模板可能漂移
     * （模板被改过/快照是旧版本），导致下拉误滤角色——前后端口径不一致时
     * 会出现"下拉里没有该角色，后端却允许创建"或反过来的现象。
     */
    @GetMapping("/assignableRoles")
    @com.att.common.RequirePerm(com.att.common.Perms.USER_CREATE)
    public Result<List<java.util.Map<String, String>>> assignableRoles(HttpServletRequest request) {
        List<java.util.Map<String, String>> list = new java.util.ArrayList<>();
        for (String r : List.of("ADMIN", "MANAGER", "VIEWER", "EMPLOYEE")) {
            if (canAssignRole(request, r)) {
                list.add(java.util.Map.of("value", r, "label", ROLE_LABELS.getOrDefault(r, r)));
            }
        }
        return Result.ok(list);
    }

    private static final java.util.Map<String, String> ROLE_LABELS = java.util.Map.of(
        "ADMIN", "管理员", "MANAGER", "考勤管理员", "VIEWER", "查看员", "EMPLOYEE", "员工（仅自助查询）");

    /**
     * 关联考勤号校验（"我的考勤"自助页按此关联人员）：
     * ①考勤号必须存在于人员档案（含已软删/离职——历史自助查询仍需要）；
     * ②一个考勤号只能关联一个账号；③空串/空值=清除关联，合法。
     * @return null=通过；非null=错误信息
     */
    private String validateAttNumberLink(String attNumber, Long excludeUserId) {
        if (attNumber == null || attNumber.isBlank()) return null;
        String num = attNumber.trim();
        if (personService.getByAttNumberAny(num) == null) {
            return "考勤号 " + num + " 不存在于人员档案，请先在「人员管理」建档";
        }
        AttUser linked = userMapper.selectOne(new LambdaQueryWrapper<AttUser>()
            .eq(AttUser::getAttNumber, num)
            .ne(excludeUserId != null, AttUser::getId, excludeUserId == null ? -1L : excludeUserId));
        if (linked != null) {
            return "考勤号 " + num + " 已关联账号「" + linked.getUsername() + "」，一个考勤号只能关联一个账号";
        }
        return null;
    }

    /** 关联考勤号即时校验（前端失焦提示用） */
    @GetMapping("/checkAtt")
    @com.att.common.RequirePerm(com.att.common.Perms.USER_EDIT)
    public Result<?> checkAtt(@RequestParam String attNumber,
                              @RequestParam(required = false) Long excludeId) {
        String num = attNumber == null ? "" : attNumber.trim();
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        com.att.entity.AttPerson p = num.isEmpty() ? null : personService.getByAttNumberAny(num);
        out.put("exists", p != null);
        out.put("personName", p != null ? p.getName() : null);
        out.put("department", p != null ? p.getDepartment() : null);
        AttUser linked = num.isEmpty() ? null : userMapper.selectOne(new LambdaQueryWrapper<AttUser>()
            .eq(AttUser::getAttNumber, num)
            .ne(excludeId != null, AttUser::getId, excludeId == null ? -1L : excludeId));
        out.put("linkedBy", linked != null ? linked.getUsername() : null);
        return Result.ok(out);
    }

    @GetMapping("/page")
    @com.att.common.RequirePerm(com.att.common.Perms.USER_VIEW)
    public Result<Page<AttUser>> page(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String keyword,
            HttpServletRequest request) {
        LambdaQueryWrapper<AttUser> wrapper = new LambdaQueryWrapper<>();
        AttUser me = actor(request);
        if (me == null || !permService.isSuperAdmin(me)) wrapper.ne(AttUser::getRole, "ADMIN");
        if (keyword != null && !keyword.isBlank()) {
            wrapper.like(AttUser::getUsername, keyword)
                .or().like(AttUser::getDisplayName, keyword);
        }
        wrapper.orderByAsc(AttUser::getId);
        Page<AttUser> result = userMapper.selectPage(new Page<>(page, size), wrapper);
        applyDisplayNos(result.getRecords());
        return Result.ok(result);
    }

    /**
     * 账号展示序号：超管不参与编号，其余账号按数据库 id 升序连续编号（1、2、3…）。
     * 编号基于全量账号而非当前页/搜索结果，故翻页、关键字筛选都不会让同一个人的序号变化。
     * 仅用于列表展示；真实 id 仍在记录里，编辑/删除/权限配置照常用它。
     */
    private void applyDisplayNos(List<AttUser> rows) {
        if (rows == null || rows.isEmpty()) return;
        List<AttUser> all = userMapper.selectList(new LambdaQueryWrapper<AttUser>()
            .select(AttUser::getId, AttUser::getRole));
        assignDisplayNos(all, rows);
    }

    /** 纯函数：按全量账号计算展示序号，便于脱离 MyBatis 环境单测 */
    static void assignDisplayNos(List<AttUser> all, List<AttUser> rows) {
        if (rows == null || rows.isEmpty()) return;
        List<AttUser> sorted = (all == null ? List.<AttUser>of() : all).stream()
            .sorted(java.util.Comparator.comparing(AttUser::getId))
            .toList();
        Map<Long, Integer> no = new HashMap<>();
        int seq = 0;
        for (AttUser u : sorted) {
            if ("ADMIN".equals(u.getRole())) continue;   // 超管不占号
            no.put(u.getId(), ++seq);
        }
        for (AttUser u : rows) {
            u.setDisplayNo("ADMIN".equals(u.getRole()) ? null : no.get(u.getId()));
        }
    }

    @GetMapping("/list")
    @com.att.common.RequirePerm(com.att.common.Perms.USER_VIEW)
    public Result<List<AttUser>> list(HttpServletRequest request) {
        LambdaQueryWrapper<AttUser> wrapper = new LambdaQueryWrapper<>();
        AttUser me = actor(request);
        if (me == null || !permService.isSuperAdmin(me)) wrapper.ne(AttUser::getRole, "ADMIN");
        wrapper.orderByAsc(AttUser::getId);
        return Result.ok(userMapper.selectList(wrapper));
    }

    @PostMapping
    @com.att.common.RequirePerm(com.att.common.Perms.USER_CREATE)
    public Result<?> save(@RequestBody AttUser user, HttpServletRequest request) {
        String uname = user.getUsername() == null ? "" : user.getUsername().trim();
        if (uname.isEmpty()) {
            return Result.fail(400, "用户名不能为空");
        }
        if (uname.length() > 64) {
            return Result.fail(400, "用户名长度不能超过64位");
        }
        if (uname.chars().anyMatch(Character::isWhitespace)) {
            return Result.fail(400, "用户名不能包含空格");
        }
        user.setUsername(uname);
        // 口令强度与「编辑改密 / 自助改密 / 管理员重置」保持同一口径（6~64 位），
        // 避免新建账号成为唯一可以设 1 位弱口令的入口
        if (user.getPassword() == null || user.getPassword().isBlank()) {
            return Result.fail(400, "密码不能为空");
        }
        if (user.getPassword().length() < 6) {
            return Result.fail(400, "密码长度至少6位");
        }
        if (user.getPassword().length() > 64) {
            return Result.fail(400, "密码长度不能超过64位");
        }
        // 检查用户名唯一
        AttUser existing = userMapper.selectOne(
            new LambdaQueryWrapper<AttUser>().eq(AttUser::getUsername, uname));
        if (existing != null) {
            return Result.fail("用户名已存在");
        }
        // 角色白名单校验：防止脏数据/拼写错误
        if (user.getRole() == null) user.setRole("VIEWER");
        if (!validRole(user.getRole())) return Result.fail(400, "不支持的角色: " + user.getRole());
        // 不能创建权限高于自己的账号（含创建ADMIN）
        if (!canAssignRole(request, user.getRole())) {
            return Result.fail(403, "仅管理员可创建管理员或考勤管理员账号");
        }
        // 关联考勤号：员工角色必填；必须存在于人员档案且未被其他账号关联
        if ("EMPLOYEE".equals(user.getRole())
            && (user.getAttNumber() == null || user.getAttNumber().isBlank())) {
            return Result.fail(400, "员工角色必须关联考勤号码（用于「我的考勤」自助查询）");
        }
        String attErr = validateAttNumberLink(user.getAttNumber(), null);
        if (attErr != null) return Result.fail(400, attErr);
        user.setPassword(PasswordUtil.hash(user.getPassword()));
        if (user.getEnabled() == null) user.setEnabled(1);
        if (user.getTokenVersion() == null) user.setTokenVersion(0);
        userMapper.insert(user);
        opLog.log(request, "USER_CREATE", user.getUsername(), "角色:" + user.getRole());
        return Result.ok("添加成功");
    }

    @PutMapping
    @com.att.common.RequirePerm(com.att.common.Perms.USER_EDIT)
    public Result<?> update(@RequestBody AttUser user, HttpServletRequest request) {
        if (user.getId() == null) return Result.fail("用户ID不能为空");
        AttUser cur = userMapper.selectById(user.getId());
        if (cur == null) return Result.fail("用户不存在");
        if (user.getRole() != null && !validRole(user.getRole())) {
            return Result.fail(400, "不支持的角色: " + user.getRole());
        }
        // 分级管控前置：越权请求先被拒绝，避免先触发关联考勤号等参数校验泄露内部约束。
        // 考勤管理员只能管理查看员/员工，不能互改同级考勤管理员；
        // 本人仅可维护姓名/密码/关联考勤号/状态等非角色字段，角色变更一律仅超管可做
        AttUser me = actor(request);
        if (me != null && !permService.isSuperAdmin(me)) {
            boolean self = me.getId() != null && me.getId().equals(cur.getId());
            if (!self && !permService.canManage(me, cur)) {
                return Result.fail(403, "不能修改考勤管理员账号或权限高于自己的账号");
            }
            if (user.getRole() != null && !user.getRole().equals(cur.getRole())) {
                if (self) return Result.fail(403, "不能修改自己的角色，请联系管理员");
                if (!canAssignRole(request, user.getRole())) {
                    return Result.fail(403, "不可将账号提升为超出自己权限的角色");
                }
            }
        }
        // 关联考勤号校验：传入null=不修改；空串=清除关联。改为员工角色时最终考勤号不得为空
        if (user.getAttNumber() != null) {
            String attErr = validateAttNumberLink(user.getAttNumber(), user.getId());
            if (attErr != null) return Result.fail(400, attErr);
        }
        String targetRole = user.getRole() != null ? user.getRole() : cur.getRole();
        String finalAtt = user.getAttNumber() != null ? user.getAttNumber() : cur.getAttNumber();
        if ("EMPLOYEE".equals(targetRole) && (finalAtt == null || finalAtt.isBlank())) {
            return Result.fail(400, "员工角色必须关联考勤号码（用于「我的考勤」自助查询）");
        }
        // 改密或改角色后递增Token版本，强制旧会话失效
        boolean revoke = false;
        if (user.getPassword() != null && !user.getPassword().isBlank()) {
            // 管理员在此路径改密同样要过强度校验：自助改密有 6 位下限，管理员改密不能反而更宽松
            if (user.getPassword().length() < 6) {
                return Result.fail(400, "新密码长度至少6位");
            }
            if (user.getPassword().length() > 64) {
                return Result.fail(400, "新密码长度不能超过64位");
            }
            // 更新密码（哈希存储）
            AttUser u = new AttUser();
            u.setId(user.getId());
            u.setPassword(PasswordUtil.hash(user.getPassword()));
            userMapper.updateById(u);
            revoke = true;
        }
        // 更新其他字段
        if (user.getRole() != null || user.getDisplayName() != null || user.getEnabled() != null
            || user.getAttNumber() != null) {
            AttUser u = new AttUser();
            u.setId(user.getId());
            u.setRole(user.getRole());
            u.setDisplayName(user.getDisplayName());
            u.setAttNumber(user.getAttNumber());
            if (user.getEnabled() != null) u.setEnabled(user.getEnabled());
            userMapper.updateById(u);
            if (user.getRole() != null && !user.getRole().equals(cur.getRole())) revoke = true;
        }
        if (revoke) {
            AttUser v = new AttUser();
            v.setId(user.getId());
            v.setTokenVersion((cur.getTokenVersion() == null ? 0 : cur.getTokenVersion()) + 1);
            userMapper.updateById(v);
        }
        // 审计不记录密码，仅记录变更类型
        StringBuilder detail = new StringBuilder();
        if (user.getPassword() != null && !user.getPassword().isBlank()) detail.append("改密;");
        if (user.getRole() != null && !user.getRole().equals(cur.getRole())) detail.append("角色:").append(user.getRole()).append(";");
        if (user.getEnabled() != null && !user.getEnabled().equals(cur.getEnabled())) detail.append("状态:").append(user.getEnabled() == 1 ? "启用" : "停用").append(";");
        opLog.log(request, "USER_UPDATE", cur.getUsername(), detail.length() == 0 ? null : detail.toString());
        return Result.ok("更新成功");
    }

    private boolean validRole(String role) {
        return com.att.common.Roles.isSuperAdmin(role) || com.att.common.Roles.MANAGER.equals(role)
            || com.att.common.Roles.VIEWER.equals(role) || com.att.common.Roles.EMPLOYEE.equals(role);
    }

    /**
     * 管理员重置他人密码。
     * <p>
     * 员工忘记密码时由管理员代为重置，是政务大厅最常见的运维动作。此前的唯一入口是
     * 「编辑账号 → 在编辑表单里填新密码」，管理员必须自己想一个满足强度要求的口令并口头转告，
     * 实际结果往往是全单位共用同一个弱口令。这里改为独立入口，可一键生成随机密码。
     * <p>
     * 安全边界：
     * <ul>
     *   <li>非超级管理员不能重置 ADMIN 账号，也不能重置权限高于自己的账号；</li>
     *   <li>重置后递增 tokenVersion，该账号在别处已登录的会话立即失效，必须用新密码重新登录；</li>
     *   <li>明文密码只在本响应里返回一次，不落库、不进审计。审计只记「谁重置了谁」。</li>
     * </ul>
     */
    @PutMapping("/{id}/resetPassword")
    @com.att.common.RequirePerm(com.att.common.Perms.USER_EDIT)
    public Result<?> resetPassword(@PathVariable Long id,
                                   @RequestBody(required = false) java.util.Map<String, String> body,
                                   HttpServletRequest request) {
        AttUser cur = userMapper.selectById(id);
        if (cur == null) return Result.fail(404, "用户不存在");
        AttUser me = actor(request);
        if (me == null) return Result.fail(401, "未登录");
        if (!permService.isSuperAdmin(me)) {
            if (com.att.common.Roles.isSuperAdmin(cur.getRole())) {
                return Result.fail(403, "不能重置超级管理员账号的密码");
            }
            if (!permService.canManage(me, cur)) {
                return Result.fail(403, "不能重置考勤管理员账号或权限高于自己的账号的密码");
            }
        }

        String pwd = body == null ? null : body.get("password");
        boolean generated = false;
        if (pwd == null || pwd.isBlank()) {
            pwd = randomPassword();
            generated = true;
        } else {
            pwd = pwd.trim();
        }
        if (pwd.length() < 6) return Result.fail(400, "新密码长度至少6位");
        if (pwd.length() > 64) return Result.fail(400, "新密码长度不能超过64位");

        AttUser u = new AttUser();
        u.setId(id);
        u.setPassword(PasswordUtil.hash(pwd));
        u.setTokenVersion((cur.getTokenVersion() == null ? 0 : cur.getTokenVersion()) + 1);
        userMapper.updateById(u);

        opLog.log(request, "USER_RESET_PWD", cur.getUsername(),
            generated ? "管理员重置为随机密码，旧会话已失效" : "管理员重置为指定密码，旧会话已失效");
        java.util.Map<String, Object> r = new java.util.LinkedHashMap<>();
        r.put("username", cur.getUsername());
        r.put("displayName", cur.getDisplayName());
        r.put("password", pwd);
        r.put("generated", generated);
        return Result.ok(r);
    }

    /**
     * 随机密码：8 位，字符集去掉了 0/O、1/l/I 这些肉眼易混的字符。
     * 管理员要口头或用手机转告本人，念错一个字符就得再重置一次。
     */
    private static String randomPassword() {
        String pool = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789";
        java.security.SecureRandom rnd = new java.security.SecureRandom();
        StringBuilder sb = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            sb.append(pool.charAt(rnd.nextInt(pool.length())));
        }
        return sb.toString();
    }

    @DeleteMapping("/{id}")
    @com.att.common.RequirePerm(com.att.common.Perms.USER_DELETE)
    public Result<?> delete(@PathVariable Long id, HttpServletRequest request) {
        AttUser user = userMapper.selectById(id);
        if (user == null) return Result.fail(404, "用户不存在");
        // 分级管控：非超级管理员只能删除权限不高于自己的账号（ADMIN 账号自然被挡住）
        AttUser me = actor(request);
        if (me != null && !permService.isSuperAdmin(me) && !permService.canManage(me, user)) {
            return Result.fail(403, "不能删除考勤管理员账号或权限高于自己的账号");
        }
        if ("admin".equals(user.getUsername())) {
            return Result.fail(400, "不能删除内置管理员账号 admin");
        }
        // 防止把自己锁在系统外：不允许删除当前登录账号
        Object currentUserId = request.getAttribute("userId");
        if (currentUserId instanceof Long && currentUserId.equals(id)) {
            return Result.fail(400, "不能删除当前登录的账号");
        }
        // 至少保留一个启用的超级管理员
        if (com.att.common.Roles.isSuperAdmin(user.getRole())) {
            Long adminCount = userMapper.selectCount(new LambdaQueryWrapper<AttUser>()
                .eq(AttUser::getRole, "ADMIN").eq(AttUser::getEnabled, 1));
            if (adminCount != null && adminCount <= 1) {
                return Result.fail(400, "系统至少需要保留一个启用的超级管理员");
            }
        }
        userMapper.deleteById(id);
        opLog.log(request, "USER_DELETE", user.getUsername(), "角色:" + user.getRole());
        return Result.ok("删除成功");
    }
}


