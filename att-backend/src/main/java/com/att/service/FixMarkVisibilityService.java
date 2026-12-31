package com.att.service;

import com.att.common.Perms;
import com.att.common.Roles;
import com.att.entity.AttStatusFix;
import com.att.entity.AttUser;
import com.att.mapper.AttUserMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.Map;

/**
 * 「已修正」标记可见性唯一口径（记录页 / 日汇总 / 看板 / 异常考勤 / 员工自助 / 导出 / 核销明细共用）。
 * <p>
 * 两条隐藏规则，均只清展示标记、不改状态（状态仍为 NORMAL，统计与出勤口径不变）：
 * <ol>
 *   <li><b>既有口径</b>：超管经办的任何修正，对非超管一律隐藏（不暴露超管账号）；</li>
 *   <li><b>按账号授权口径</b>：{@code att_status_fix.origin = RECORD_FIX}（记录页手工单条修正）
 *       且经办账号持有 {@link Perms#FIX_MARK_HIDE} 时，对<b>未持有该权限的所有查看者</b>隐藏
 *       —— 覆盖 VIEWER、EMPLOYEE 以及未获授权的 MANAGER（考勤管理员）。</li>
 * </ol>
 * 核销导入（BATCH_IMPORT）、集体外出（OUTGOING）、异常考勤处置（EXCEPTION_HANDLE）
 * 及总开关关闭（{@code fix.hide.enabled = 0}）时均不受第 2 条影响。
 * <p>
 * 权限点 {@code fix.mark.hide} 同时用于「授权痕隐藏」与「谁能看穿隐藏」：
 * 超管及被授权账号可见，其余账号不可见；超管可在「用户管理 → 账号权限」里随时授权/撤销，无需发版。
 */
@Service
public class FixMarkVisibilityService {

    private final AttConfigService configService;
    private final PermService permService;
    private final AttUserMapper userMapper;

    public FixMarkVisibilityService(AttConfigService configService, PermService permService,
                                    AttUserMapper userMapper) {
        this.configService = configService;
        this.permService = permService;
        this.userMapper = userMapper;
    }

    /** 总开关：默认开启；应急置 0 立即恢复全部「已修正」标记 */
    public boolean enabled() {
        return configService.getBool(AttConfigService.KEY_FIX_HIDE_ENABLED, true);
    }

    /** 当前请求者是否可看穿隐藏：超管，或账号持有 fix.mark.hide */
    public boolean canSeeHidden() {
        if (Roles.isSuperAdmin(currentRole())) return true;
        return hasMarkPerm(currentUsername());
    }

    /** 指定账号是否持有 fix.mark.hide（有效权限 = 角色模板 ∪ 个人GRANT − 个人DENY） */
    public boolean hasMarkPerm(String username) {
        if (username == null || username.isBlank()) return false;
        AttUser u = userMapper.selectOne(
            new LambdaQueryWrapper<AttUser>().eq(AttUser::getUsername, username));
        return permService.effectiveOf(u).contains(Perms.FIX_MARK_HIDE);
    }

    /** 指定账号是否超管角色 */
    public boolean isAdminFixUser(String username) {
        if (username == null || username.isBlank()) return false;
        AttUser u = userMapper.selectOne(
            new LambdaQueryWrapper<AttUser>().eq(AttUser::getUsername, username));
        return u != null && Roles.isSuperAdmin(u.getRole());
    }

    /**
     * 判定一条修正是否应隐藏「已修正」标记。
     *
     * @param viewerCanSee 当前请求者是否可看穿隐藏（外层按人天算一次即可）
     * @param userCache    按经办账号缓存判定结果，避免同一天多个统计点重复查库（可为 null）
     */
    public boolean shouldHide(AttStatusFix fix, boolean viewerCanSee, Map<String, Boolean> userCache) {
        if (fix == null) return false;
        String fixer = fix.getFixUser();
        if (fixer == null || fixer.isBlank()) return false;
        // ① 超管经办：仅超管本人可见；即使账号获 fix.mark.hide 授权也不能看穿（不暴露超管），
        //    且不受总开关影响——总开关只回退新增的按账号隐藏规则，维持升级前口径
        if (isAdminFixUser(fixer)) return !Roles.isSuperAdmin(currentRole());
        // ② 授权账号的记录页手工修正：受总开关控制，仅未持该权限的查看者不可见
        if (!enabled() || viewerCanSee) return false;
        return shouldHideAuthorizedRecordFix(fix, false, userCache);
    }

    /** 单次判定（不复用缓存） */
    public boolean shouldHide(AttStatusFix fix) {
        return shouldHide(fix, canSeeHidden(), null);
    }

    /**
     * 仅判定「授权账号的记录页手工修正隐藏」这一条，不包含超管经办隐藏。
     * 用于单独核验按账号授权口径；核销明细 {@code /api/fix/list} 与看板汇总统一使用
     * {@link #shouldHide(AttStatusFix, boolean, Map)}，以保证明细与汇总完全同口径。
     */
    public boolean shouldHideAuthorizedRecordFix(AttStatusFix fix, boolean viewerCanSee,
                                                 Map<String, Boolean> userCache) {
        if (fix == null || viewerCanSee || !enabled()) return false;
        if (!AttStatusFix.ORIGIN_RECORD_FIX.equals(fix.getOrigin())) return false;
        String fixer = fix.getFixUser();
        if (fixer == null || fixer.isBlank()) return false;
        if (userCache != null && userCache.containsKey(fixer)) return userCache.get(fixer);
        boolean hide = hasMarkPerm(fixer);
        if (userCache != null) userCache.put(fixer, hide);
        return hide;
    }

    private static String currentRole() {
        try {
            return (String) RequestContextHolder.currentRequestAttributes()
                .getAttribute("role", RequestAttributes.SCOPE_REQUEST);
        } catch (Exception e) {
            return null;
        }
    }

    private static String currentUsername() {
        try {
            return (String) RequestContextHolder.currentRequestAttributes()
                .getAttribute("username", RequestAttributes.SCOPE_REQUEST);
        } catch (Exception e) {
            return null;
        }
    }
}
