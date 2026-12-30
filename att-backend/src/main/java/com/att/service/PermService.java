package com.att.service;

import com.att.common.Perms;
import com.att.entity.AttRolePerm;
import com.att.entity.AttUser;
import com.att.entity.AttUserPerm;
import com.att.mapper.AttRolePermMapper;
import com.att.mapper.AttUserPermMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * 功能点权限计算：
 * 有效权限 = 角色模板 ∪ 个人GRANT − 个人DENY；ADMIN 角色固定拥有全部权限且不可配置。
 * 授权红线：任何人不能授出自己不具备的权限，也不能管理权限集合超出自己的账号。
 */
@Service
public class PermService {

    private final AttRolePermMapper rolePermMapper;
    private final AttUserPermMapper userPermMapper;

    public PermService(AttRolePermMapper rolePermMapper, AttUserPermMapper userPermMapper) {
        this.rolePermMapper = rolePermMapper;
        this.userPermMapper = userPermMapper;
    }

    public boolean isSuperAdmin(AttUser user) {
        return user != null && com.att.common.Roles.isSuperAdmin(user.getRole());
    }

    /** 角色模板权限 */
    public Set<String> templateOf(String role) {
        if (com.att.common.Roles.isSuperAdmin(role)) return new HashSet<>(Perms.ALL);
        Set<String> s = new HashSet<>();
        for (AttRolePerm row : rolePermMapper.selectList(new LambdaQueryWrapper<AttRolePerm>()
            .eq(AttRolePerm::getRole, role))) {
            s.add(row.getPermCode());
        }
        return s;
    }

    /** 账号有效权限（ADMIN 全量） */
    public Set<String> effectiveOf(AttUser user) {
        if (user == null) return Collections.emptySet();
        if (isSuperAdmin(user)) return new HashSet<>(Perms.ALL);
        Set<String> s = templateOf(user.getRole());
        List<AttUserPerm> rows = userPermMapper.selectList(new LambdaQueryWrapper<AttUserPerm>()
            .eq(AttUserPerm::getUserId, user.getId()));
        for (AttUserPerm r : rows) {
            if ("GRANT".equals(r.getEffect())) s.add(r.getPermCode());
        }
        for (AttUserPerm r : rows) {
            if ("DENY".equals(r.getEffect())) s.remove(r.getPermCode());
        }
        return s;
    }

    /** 账号的权限差异（用于界面展示来源） */
    public Map<String, Object> overridesOf(Long userId) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<String> grants = new ArrayList<>();
        List<String> denies = new ArrayList<>();
        for (AttUserPerm r : userPermMapper.selectList(new LambdaQueryWrapper<AttUserPerm>()
            .eq(AttUserPerm::getUserId, userId))) {
            if ("GRANT".equals(r.getEffect())) grants.add(r.getPermCode());
            else denies.add(r.getPermCode());
        }
        m.put("grants", grants);
        m.put("denies", denies);
        return m;
    }

    /** target 的权限集合是否被 actor 覆盖（子集判定，用于"只能管理不高于自己的账号"） */
    public boolean canManage(AttUser actor, AttUser target) {
        if (actor == null || target == null) return false;
        return canManageByRole(actor.getRole(), effectiveOf(actor), target, effectiveOf(target));
    }

    /** 操作者能否把账号分配/改为指定角色（与建号、改角色共用同一口径） */
    public boolean canAssignRole(AttUser actor, String role) {
        if (actor == null || role == null) return false;
        return canAssign(actor.getRole(), effectiveOf(actor), role, templateOf(role));
    }

    /**
     * 下级基础角色（查看员/员工）：只读或仅自助，有建号/管理权限的账号可以直接分配和管理——
     * 不再要求操作者权限集合包含其全部模板权限。
     * <p>
     * 为什么必须豁免：角色模板可被管理员随时编辑，且账号可配个人 DENY，
     * 模板之间并不保证是子集关系（例如生产库里 VIEWER 有 my.view 而 MANAGER 没有；
     * 考勤管理员被 DENY device.view 后更不满足 VIEWER 模板）。按子集判定会表现为
     * "考勤管理员新增账号时角色下拉只剩员工"。员工角色此前已单独豁免，查看员一并纳入。
     */
    public static boolean isBasicSubordinateRole(String role) {
        return com.att.common.Roles.VIEWER.equals(role) || com.att.common.Roles.EMPLOYEE.equals(role);
    }

    /**
     * 查看员模板只读保底：仅含查看类（*.view）与导出（record.export）时，查看员才享有分配豁免。
     * 若管理员往查看员模板里加了写/管理权限，则取消豁免、回到严格子集判定，避免考勤管理员
     * 建出带有自己都没有的写权限的"查看员"账号。
     */
    public static boolean isReadOnlyTemplate(Set<String> template) {
        if (template == null) return true;
        for (String p : template) {
            if (p == null) continue;
            if (Perms.RECORD_EXPORT.equals(p)) continue;
            if (p.endsWith(".view")) continue;
            return false;
        }
        return true;
    }

    /**
     * 角色分配判定（纯函数，便于单测）：
     * <ul>
     *   <li>超管可分配任意角色；非超管不可分配 ADMIN、MANAGER（考勤管理员仅超管可造/可提）；</li>
     *   <li>EMPLOYEE 一律可分配（仅 my.view 自助）；</li>
     *   <li>VIEWER 在模板为只读（仅 *.view + record.export）时一律可分配，模板被改出写权限则回退子集判定；</li>
     * </ul>
     */
    public static boolean canAssign(String actorRole, Set<String> actorEffective, String role, Set<String> roleTemplate) {
        if (com.att.common.Roles.isSuperAdmin(actorRole)) return true;
        if (com.att.common.Roles.isSuperAdmin(role)) return false;
        // 考勤管理员账号只允许超管创建/分配：禁止平级互造、禁止把下级提为同级
        if (com.att.common.Roles.MANAGER.equals(role)) return false;
        if (com.att.common.Roles.EMPLOYEE.equals(role)) return true;
        if (com.att.common.Roles.VIEWER.equals(role) && isReadOnlyTemplate(roleTemplate)) return true;
        Set<String> tpl = roleTemplate == null ? Collections.emptySet() : roleTemplate;
        return actorEffective != null && actorEffective.containsAll(tpl);
    }

    /**
     * 账号管理判定（纯函数，便于单测）：仅超管可管理 ADMIN、MANAGER（考勤管理员不可互改角色/资料/密码/停用/删除/权限）；
     * 下级基础角色（查看员/员工）按层级放行，不会被模板漂移或个人 DENY 卡住。
     */
    public static boolean canManageByRole(String actorRole, Set<String> actorEffective,
                                          AttUser target, Set<String> targetEffective) {
        if (target == null) return false;
        if (com.att.common.Roles.isSuperAdmin(actorRole)) return true;
        if (com.att.common.Roles.isSuperAdmin(target.getRole())) return false;
        // 考勤管理员账号只允许超管管理：禁止平级互改角色/资料/密码/停用/删除/权限配置
        if (com.att.common.Roles.MANAGER.equals(target.getRole())) return false;
        if (isBasicSubordinateRole(target.getRole())) return true;
        Set<String> t = targetEffective == null ? Collections.emptySet() : targetEffective;
        return actorEffective != null && actorEffective.containsAll(t);
    }

    @Transactional
    public void saveRoleTemplate(String role, List<String> codes) {
        if (com.att.common.Roles.isSuperAdmin(role)) throw new IllegalArgumentException("超级管理员固定拥有全部权限，不可配置");
        rolePermMapper.delete(new LambdaQueryWrapper<AttRolePerm>().eq(AttRolePerm::getRole, role));
        for (String code : sanitize(codes)) {
            AttRolePerm row = new AttRolePerm();
            row.setRole(role);
            row.setPermCode(code);
            rolePermMapper.insert(row);
        }
    }

    /**
     * 保存账号级权限差异（actor 视角收口）：
     * - grants/denies 只接受 actor 自身拥有的权限码，越权提交直接丢弃（调用方已先做友好校验，此处兜底）；
     * - target 既有差异中 actor 不具备的权限码（超管或更高权限者另行配置的）原样保留，不因本次保存丢失。
     * actorPerms 传 null 表示超管全量视角（可管理全部权限码）。
     */
    @Transactional
    public void saveUserOverrides(Long userId, List<String> grants, List<String> denies, Set<String> actorPerms) {
        List<AttUserPerm> keep = new ArrayList<>();
        List<AttUserPerm> existing = userPermMapper.selectList(
            new LambdaQueryWrapper<AttUserPerm>().eq(AttUserPerm::getUserId, userId));
        userPermMapper.delete(new LambdaQueryWrapper<AttUserPerm>().eq(AttUserPerm::getUserId, userId));
        for (AttUserPerm r : existing) {
            if (actorPerms != null && !actorPerms.contains(r.getPermCode())) {
                keep.add(r); // 无权管理：原样保留
            }
        }
        for (AttUserPerm r : keep) {
            insertOverride(userId, r.getPermCode(), r.getEffect());
        }
        List<String> g = sanitize(grants);
        List<String> d = sanitize(denies);
        if (actorPerms != null) {
            g = g.stream().filter(actorPerms::contains).toList();
            d = d.stream().filter(actorPerms::contains).toList();
        }
        for (String code : g) {
            insertOverride(userId, code, "GRANT");
        }
        for (String code : d) {
            insertOverride(userId, code, "DENY");
        }
    }

    private void insertOverride(Long userId, String code, String effect) {
        AttUserPerm row = new AttUserPerm();
        row.setUserId(userId);
        row.setPermCode(code);
        row.setEffect(effect);
        userPermMapper.insert(row);
    }

    /** 过滤非法权限码并排序 */
    private List<String> sanitize(List<String> codes) {
        if (codes == null) return Collections.emptyList();
        return codes.stream().filter(Objects::nonNull)
            .filter(Perms.ALL::contains).distinct().sorted().toList();
    }

    /** 该角色当前的例外记录（角色被修改为其他角色时，旧模板不该被沿用——此处只做查询） */
    public List<String> menusFromPerms(Set<String> perms) {
        return perms.stream().filter(p -> p.endsWith(".view") || "import.record".equals(p))
            .sorted().toList();
    }
}
