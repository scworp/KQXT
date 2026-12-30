package com.att.controller;

import com.att.common.Perms;
import com.att.common.RequirePerm;
import com.att.common.Result;
import com.att.entity.AttUser;
import com.att.mapper.AttUserMapper;
import com.att.service.OpLogService;
import com.att.service.PermService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * 权限配置：角色模板 + 账号级差异。
 * 红线：非超级管理员不能授出自己不具备的权限，也不能管理权限超出自己的账号。
 */
@RestController
@RequestMapping("/api/perm")
public class PermController {

    private final PermService permService;
    private final AttUserMapper userMapper;
    private final OpLogService opLog;

    public PermController(PermService permService, AttUserMapper userMapper, OpLogService opLog) {
        this.permService = permService;
        this.userMapper = userMapper;
        this.opLog = opLog;
    }

    /** 权限点清单（按模块分组）：仅需要配权限的账号可见，且只下发自己拥有的权限码（超管全量） */
    @GetMapping("/defs")
    @RequirePerm({Perms.USER_GRANT})
    public Result<?> defs(HttpServletRequest request) {
        Set<String> mine = actorPerms(request);
        Map<String, List<String>> groups = new LinkedHashMap<>();
        Perms.GROUPS.forEach((title, codes) -> {
            List<String> filtered = codes.stream().filter(mine::contains).collect(java.util.stream.Collectors.toList());
            if (!filtered.isEmpty()) groups.put(title, filtered);
        });
        List<String> all = Perms.ALL.stream().filter(mine::contains).collect(java.util.stream.Collectors.toList());
        return Result.ok(Map.of("groups", groups, "all", all));
    }

    /** 各角色权限模板：仅「维护角色权限模板」持有者可见（该权限默认仅超管），避免越权者读到他人权限组合 */
    @GetMapping("/roles")
    @RequirePerm({Perms.ROLE_TEMPLATE_EDIT})
    public Result<?> roleTemplates() {
        Map<String, Object> data = new LinkedHashMap<>();
        for (String role : List.of("ADMIN", "MANAGER", "VIEWER", "EMPLOYEE")) {
            data.put(role, new ArrayList<>(permService.templateOf(role)));
        }
        return Result.ok(data);
    }

    /** 保存角色模板 */
    @PutMapping("/roles")
    @RequirePerm({Perms.ROLE_TEMPLATE_EDIT})
    public Result<?> saveRoleTemplate(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        String role = (String) body.get("role");
        if (role == null || role.isBlank()) return Result.fail(400, "角色不能为空");
        if ("ADMIN".equals(role)) return Result.fail(400, "超级管理员固定拥有全部权限，不可配置");
        if (!List.of("MANAGER", "VIEWER", "EMPLOYEE").contains(role)) return Result.fail(400, "不支持的角色");
        @SuppressWarnings("unchecked")
        List<String> codes = (List<String>) body.getOrDefault("codes", Collections.emptyList());
        Set<String> mine = actorPerms(request);
        // 不能改写权限高于自己的角色现有模板（否则可先削减/替换高权模板造成越权或锁死）
        List<String> targetBeyond = permService.templateOf(role).stream()
            .filter(c -> !mine.contains(c)).distinct().toList();
        if (!targetBeyond.isEmpty()) {
            return Result.fail(403, "不能修改权限高于自己的角色模板: " + targetBeyond);
        }
        List<String> beyond = codes.stream().filter(c -> !mine.contains(c)).distinct().toList();
        if (!beyond.isEmpty()) return Result.fail(403, "不能授出自己不具备的权限: " + beyond);
        permService.saveRoleTemplate(role, codes);
        opLog.log(request, "ROLE_PERM_SAVE", role, "共" + codes.size() + "项");
        return Result.ok("保存成功");
    }

    /** 账号权限详情：模板 + 个人加授/禁止 + 有效权限。按请求者收口——自己不拥有的权限码不下发明细，只给 foreignCount 计数 */
    @GetMapping("/user/{id}")
    @RequirePerm({Perms.USER_VIEW})
    public Result<?> userPerms(@PathVariable Long id, HttpServletRequest request) {
        AttUser target = userMapper.selectById(id);
        if (target == null) return Result.fail(404, "用户不存在");
        Map<String, Object> ov = permService.overridesOf(id);
        @SuppressWarnings("unchecked")
        List<String> grants = (List<String>) ov.get("grants");
        @SuppressWarnings("unchecked")
        List<String> denies = (List<String>) ov.get("denies");
        Set<String> mine = actorPerms(request);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("userId", id);
        data.put("role", target.getRole());
        data.put("template", permService.templateOf(target.getRole()).stream()
            .filter(mine::contains).collect(java.util.stream.Collectors.toList()));
        data.put("grants", grants.stream().filter(mine::contains).collect(java.util.stream.Collectors.toList()));
        data.put("denies", denies.stream().filter(mine::contains).collect(java.util.stream.Collectors.toList()));
        data.put("effective", permService.effectiveOf(target).stream()
            .filter(mine::contains).collect(java.util.stream.Collectors.toList()));
        // 操作者无权管理的既有差异数量（前端仅提示"N 项已隐藏"，不泄露权限码）
        long foreign = java.util.stream.Stream.concat(grants.stream(), denies.stream())
            .filter(c -> !mine.contains(c)).distinct().count();
        data.put("foreignCount", (int) foreign);
        return Result.ok(data);
    }

    /** 保存账号级权限差异 */
    @PutMapping("/user/{id}")
    @RequirePerm({Perms.USER_GRANT})
    public Result<?> saveUserPerms(@PathVariable Long id, @RequestBody Map<String, Object> body,
                                   HttpServletRequest request) {
        AttUser target = userMapper.selectById(id);
        if (target == null) return Result.fail(404, "用户不存在");
        if ("ADMIN".equals(target.getRole())) return Result.fail(403, "超级管理员账号不可配置权限");
        Object uid = request.getAttribute("userId");
        AttUser actor = uid instanceof Long ? userMapper.selectById((Long) uid) : null;
        if (actor == null) return Result.fail(401, "未登录");
        if (!permService.canManage(actor, target)) {
            return Result.fail(403, "不能管理权限高于自己的账号");
        }
        @SuppressWarnings("unchecked")
        List<String> grants = (List<String>) body.getOrDefault("grants", Collections.emptyList());
        @SuppressWarnings("unchecked")
        List<String> denies = (List<String>) body.getOrDefault("denies", Collections.emptyList());
        Set<String> mine = permService.effectiveOf(actor);
        List<String> beyond = java.util.stream.Stream.concat(grants.stream(), denies.stream())
            .filter(c -> !mine.contains(c)).distinct().toList();
        if (!beyond.isEmpty()) return Result.fail(403, "不能授出自己不具备的权限: " + beyond);
        permService.saveUserOverrides(id, grants, denies, mine);
        opLog.log(request, "USER_PERM_SAVE", target.getUsername(),
            "加授" + grants.size() + "项/禁止" + denies.size() + "项");
        return Result.ok("保存成功");
    }

    private Set<String> actorPerms(HttpServletRequest request) {
        Object uid = request.getAttribute("userId");
        AttUser actor = uid instanceof Long ? userMapper.selectById((Long) uid) : null;
        return actor == null ? Collections.emptySet() : permService.effectiveOf(actor);
    }
}
