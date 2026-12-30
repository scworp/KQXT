package com.att.controller;

import com.att.common.Result;
import com.att.entity.AttRoleMenu;
import com.att.mapper.AttRoleMenuMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/role")
public class RoleMenuController {

    private final AttRoleMenuMapper roleMenuMapper;

    public RoleMenuController(AttRoleMenuMapper roleMenuMapper) {
        this.roleMenuMapper = roleMenuMapper;
    }

    /**
     * 查询各角色的菜单配置（ADMIN固定全量）
     */
    @GetMapping("/menus")
    @com.att.common.RequirePerm(com.att.common.Perms.ROLE_TEMPLATE_EDIT)
    public Result<Map<String, List<String>>> list() {
        List<AttRoleMenu> all = roleMenuMapper.selectList(null);
        Map<String, List<String>> result = new LinkedHashMap<>();
        // ADMIN固定全量
        result.put("ADMIN", List.of("dashboard", "record", "daily", "exception", "person",
            "device", "rule", "whitelist", "holiday", "import", "user", "oplog"));
        for (String role : List.of("MANAGER", "VIEWER")) {
            result.put(role, all.stream()
                .filter(m -> role.equals(m.getRole()))
                .sorted(Comparator.comparing(AttRoleMenu::getId))
                .map(AttRoleMenu::getMenuKey)
                .collect(Collectors.toList()));
        }
        return Result.ok(result);
    }

    /**
     * 保存某角色的菜单集合（仅ADMIN可操作；ADMIN角色不可修改）
     */
    @Transactional
    @PutMapping("/menus")
    @com.att.common.RequirePerm(com.att.common.Perms.ROLE_TEMPLATE_EDIT)
    public Result<?> save(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        // 访问控制：@RequirePerm(ROLE_TEMPLATE_EDIT)，默认仅超管模板持有
        String role = (String) body.get("role");
        if (role == null || role.isBlank()) return Result.fail("角色不能为空");
        if (com.att.common.Roles.isSuperAdmin(role)) return Result.fail("超级管理员固定拥有全部权限，不可修改");
        if (!com.att.common.Roles.MANAGER.equals(role) && !com.att.common.Roles.VIEWER.equals(role)
            && !com.att.common.Roles.EMPLOYEE.equals(role)) {
            return Result.fail("不支持的角色");
        }
        @SuppressWarnings("unchecked")
        List<String> menuKeys = (List<String>) body.getOrDefault("menuKeys", Collections.emptyList());

        // 白名单校验：只允许合法菜单key
        Set<String> valid = Set.of("dashboard", "record", "daily", "exception", "person",
            "device", "rule", "whitelist", "holiday", "import", "user", "oplog");
        List<String> filtered = menuKeys.stream().filter(valid::contains).distinct().collect(Collectors.toList());
        // user/oplog 菜单仅 MANAGER 可配置（接口侧 /api/user、/api/oplog 均要求层级2，VIEWER配了也进不去）
        if (!"MANAGER".equals(role)) {
            filtered.remove("user");
            filtered.remove("oplog");
        }

        roleMenuMapper.delete(new LambdaQueryWrapper<AttRoleMenu>().eq(AttRoleMenu::getRole, role));
        for (String key : filtered) {
            AttRoleMenu m = new AttRoleMenu();
            m.setRole(role);
            m.setMenuKey(key);
            roleMenuMapper.insert(m);
        }
        return Result.ok("保存成功");
    }
}
