package com.att.service;

import com.att.common.Perms;
import com.att.entity.AttUser;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 角色分配 / 账号管理策略单测：
 * 查看员、员工为下级基础角色，考勤管理员可直接分配与管理，不受模板漂移或个人 DENY 影响；
 * 但模板被改出写权限、或涉及 ADMIN/MANAGER 时仍按严格权限子集判定。
 */
class PermServiceTest {

    private static Set<String> set(String... codes) {
        return new HashSet<>(Arrays.asList(codes));
    }

    private static AttUser user(String role) {
        AttUser u = new AttUser();
        u.setRole(role);
        return u;
    }

    @Test
    @DisplayName("考勤管理员缺少 my.view / device.view 也能分配查看员和员工")
    void managerCanAssignViewerAndEmployeeDespiteTemplateDrift() {
        // 考勤管理员有效权限：不含 my.view、不含 device.view（模拟生产库模板差异 + 个人 DENY）
        Set<String> actor = set(Perms.DASHBOARD_VIEW, Perms.RECORD_VIEW, Perms.USER_CREATE);
        // 生产库 VIEWER 模板：含 my.view、device.view
        Set<String> viewerTpl = set(Perms.DASHBOARD_VIEW, Perms.RECORD_VIEW, Perms.RECORD_EXPORT,
            Perms.MY_VIEW, Perms.DEVICE_VIEW);

        assertTrue(PermService.isBasicSubordinateRole("VIEWER"));
        assertTrue(PermService.isBasicSubordinateRole("EMPLOYEE"));
        assertFalse(PermService.isBasicSubordinateRole("MANAGER"));
        assertFalse(PermService.isBasicSubordinateRole("ADMIN"));

        assertTrue(PermService.canAssign("MANAGER", actor, "VIEWER", viewerTpl));
        assertTrue(PermService.canAssign("MANAGER", actor, "EMPLOYEE", set(Perms.MY_VIEW)));
    }

    @Test
    @DisplayName("查看员模板被塞入写权限后取消豁免，回到严格子集判定")
    void viewerExemptionRevokedWhenTemplateHasWritePerms() {
        Set<String> actor = set(Perms.DASHBOARD_VIEW, Perms.RECORD_VIEW);
        Set<String> writeTpl = set(Perms.DASHBOARD_VIEW, Perms.RECORD_VIEW, Perms.PERSON_EDIT);
        assertFalse(PermService.isReadOnlyTemplate(writeTpl));
        assertFalse(PermService.canAssign("MANAGER", actor, "VIEWER", writeTpl));

        // 操作者自身拥有该写权限时，按子集判定仍可分配
        assertTrue(PermService.canAssign("MANAGER", set(Perms.DASHBOARD_VIEW, Perms.RECORD_VIEW, Perms.PERSON_EDIT),
            "VIEWER", writeTpl));

        // import.record 属写操作，同样取消豁免
        assertFalse(PermService.isReadOnlyTemplate(set(Perms.RECORD_VIEW, Perms.IMPORT_RECORD)));
    }

    @Test
    @DisplayName("只读模板判定：仅查看类与导出放行")
    void readOnlyTemplateDetection() {
        assertTrue(PermService.isReadOnlyTemplate(Set.of()));
        assertTrue(PermService.isReadOnlyTemplate(set(Perms.RECORD_VIEW, Perms.DASHBOARD_VIEW, Perms.RECORD_EXPORT)));
        assertFalse(PermService.isReadOnlyTemplate(set(Perms.RECORD_VIEW, Perms.USER_CREATE)));
    }

    @Test
    @DisplayName("ADMIN/MANAGER 仅超管可分配：考勤管理员不可造同级或提权下级")
    void managerRoleAndAdminBoundaries() {
        Set<String> actor = set(Perms.RECORD_VIEW, Perms.USER_CREATE);
        Set<String> mgrTpl = set(Perms.RECORD_VIEW, Perms.DEVICE_EDIT);

        assertFalse(PermService.canAssign("MANAGER", actor, "MANAGER", mgrTpl));
        // 即使有效权限完全覆盖 MANAGER 模板，非超管仍不可分配 MANAGER（避免平级互造）
        assertFalse(PermService.canAssign("MANAGER", set(Perms.RECORD_VIEW, Perms.DEVICE_EDIT), "MANAGER", mgrTpl));
        assertFalse(PermService.canAssign("MANAGER", Perms.ALL.stream().collect(java.util.stream.Collectors.toSet()),
            "MANAGER", mgrTpl));

        // 非超管不可分配 ADMIN；超管可分配任意角色
        assertFalse(PermService.canAssign("MANAGER", Perms.ALL.stream().collect(java.util.stream.Collectors.toSet()),
            "ADMIN", set(Perms.RECORD_VIEW)));
        assertTrue(PermService.canAssign("ADMIN", Set.of(), "ADMIN", set(Perms.RECORD_VIEW)));
        assertTrue(PermService.canAssign("ADMIN", Set.of(), "MANAGER", mgrTpl));
    }

    @Test
    @DisplayName("管理权限：考勤管理员可管理查看员/员工账号，不受权限不子集影响")
    void managerCanManageBasicSubordinateAccounts() {
        Set<String> actor = set(Perms.RECORD_VIEW); // 缺 my.view / device.view
        Set<String> viewerEff = set(Perms.RECORD_VIEW, Perms.MY_VIEW, Perms.DEVICE_VIEW);
        Set<String> employeeEff = set(Perms.MY_VIEW);

        assertTrue(PermService.canManageByRole("MANAGER", actor, user("VIEWER"), viewerEff));
        assertTrue(PermService.canManageByRole("MANAGER", actor, user("EMPLOYEE"), employeeEff));
    }

    @Test
    @DisplayName("管理权限边界：ADMIN/MANAGER 仅超管可管，考勤管理员不可互改同级")
    void manageBoundaries() {
        Set<String> actor = set(Perms.RECORD_VIEW);
        Set<String> mgrEff = set(Perms.RECORD_VIEW, Perms.DEVICE_EDIT);

        assertFalse(PermService.canManageByRole("MANAGER", actor, user("ADMIN"), Perms.ALL.stream().collect(java.util.stream.Collectors.toSet())));
        assertFalse(PermService.canManageByRole("MANAGER", actor, user("MANAGER"), mgrEff));
        // 即使权限完全覆盖，同级考勤管理员仍不可互管（含本人改角色/改密/停用/删除/配权限）
        assertFalse(PermService.canManageByRole("MANAGER", set(Perms.RECORD_VIEW, Perms.DEVICE_EDIT),
            user("MANAGER"), mgrEff));
        assertFalse(PermService.canManageByRole("MANAGER", Perms.ALL.stream().collect(java.util.stream.Collectors.toSet()),
            user("MANAGER"), mgrEff));

        // 超管可管理任意账号
        assertTrue(PermService.canManageByRole("ADMIN", Set.of(), user("ADMIN"), set(Perms.RECORD_VIEW)));
        assertTrue(PermService.canManageByRole("ADMIN", Set.of(), user("MANAGER"), mgrEff));
    }
}
