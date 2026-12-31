package com.att.controller;

import com.att.common.Perms;
import com.att.common.Result;
import com.att.common.Roles;
import com.att.entity.AttStatusFix;
import com.att.entity.AttUser;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttStatusFixMapper;
import com.att.mapper.AttUserMapper;
import com.att.service.AttConfigService;
import com.att.service.AttRecordService;
import com.att.service.AttRuleEngine;
import com.att.service.AttStatusService;
import com.att.service.FixMarkVisibilityService;
import com.att.service.OpLogService;
import com.att.service.OutingStatsService;
import com.att.service.PermService;
import com.att.service.WhitelistCardRestoreService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 核销明细 {@code /api/fix/list} 与外出看板汇总、已修正标签的隐藏口径一致性验证。
 * 特别锁定：非超管查看时，超管经办的 ADMIN_EDIT 修正痕不出现在核销明细中。
 */
class AttFixControllerListVisibilityTest {

    static {
        // 单测环境无 MyBatis 启动流程，先初始化实体列缓存，LambdaQueryWrapper 才能渲染 SQL 并填充参数
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(
                new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""), AttUser.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
            new org.apache.ibatis.builder.MapperBuilderAssistant(
                new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""), AttStatusFix.class);
    }

    private final Map<String, AttUser> users = new HashMap<>();
    private boolean enabled = true;

    private AttFixControllerListVisibilityTest() {
        addUser("admin", Roles.SUPER_ADMIN);
        addUser("zhm", Roles.MANAGER);
        addUser("panchao", Roles.MANAGER);
        addUser("viewer1", Roles.VIEWER);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    private void addUser(String username, String role) {
        AttUser u = new AttUser();
        u.setUsername(username);
        u.setRole(role);
        users.put(username, u);
    }

    private static AttStatusFix fix(String fixUser, String origin, String tag) {
        AttStatusFix f = new AttStatusFix();
        f.setAttNumber("1001");
        f.setDate("2026-12-07");
        f.setPeriod("1_IN");
        f.setPeriodNo(1);
        f.setKind("IN");
        f.setFixType("外出");
        f.setRemark(tag);
        f.setFixUser(fixUser);
        f.setOrigin(origin);
        return f;
    }

    private MockHttpServletRequest as(String username, String role) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute("username", username);
        req.setAttribute("role", role);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
        return req;
    }

    @SuppressWarnings("unchecked")
    private List<AttStatusFix> listAs(AttFixController controller, String username, String role) {
        MockHttpServletRequest req = as(username, role);
        Result<List<AttStatusFix>> r = controller.list(null, null, req);
        assertEquals(200, r.getCode());
        return (List<AttStatusFix>) r.getData();
    }

    private AttFixController controllerWith(List<AttStatusFix> rows) {
        AttStatusFixMapper fixMapper = mock(AttStatusFixMapper.class);
        AttUserMapper userMapper = mock(AttUserMapper.class);
        AttConfigService configService = mock(AttConfigService.class);
        PermService permService = mock(PermService.class);

        when(fixMapper.selectList(any())).thenAnswer(inv -> new ArrayList<>(rows));
        when(userMapper.selectOne(any())).thenAnswer(inv -> {
            Object arg = inv.getArgument(0);
            if (arg instanceof com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?> w) {
                w.getSqlSegment();
                Map<String, Object> params = w.getParamNameValuePairs();
                if (!params.isEmpty()) return users.get(String.valueOf(params.values().iterator().next()));
            }
            return null;
        });
        when(permService.effectiveOf(any(AttUser.class))).thenAnswer(inv -> {
            AttUser u = inv.getArgument(0);
            if (u == null) return Set.of();
            if (Roles.isSuperAdmin(u.getRole())) return Set.copyOf(Perms.ALL);
            return "zhm".equals(u.getUsername()) ? Set.of(Perms.FIX_MARK_HIDE) : Set.of();
        });
        when(configService.getBool(eq(AttConfigService.KEY_FIX_HIDE_ENABLED), anyBoolean()))
            .thenAnswer(inv -> enabled);

        FixMarkVisibilityService visibility =
            new FixMarkVisibilityService(configService, permService, userMapper);
        return new AttFixController(fixMapper, mock(AttStatusService.class), mock(OpLogService.class),
            mock(AttPersonMapper.class), mock(AttRecordMapper.class), mock(AttRuleEngine.class),
            mock(AttHolidayMapper.class), mock(AttRecordService.class),
            mock(WhitelistCardRestoreService.class), userMapper, visibility,
            mock(OutingStatsService.class));
    }

    private static Set<String> tags(List<AttStatusFix> rows) {
        return rows.stream().map(AttStatusFix::getRemark).collect(Collectors.toSet());
    }

    @Test
    @DisplayName("核销明细与看板汇总同口径：非超管看不到超管经办 ADMIN_EDIT，授权账号也看不穿")
    void adminEditHiddenFromNonSuperAdminInFixList() {
        List<AttStatusFix> rows = List.of(
            fix("admin", AttStatusFix.ORIGIN_ADMIN_EDIT, "ADMIN_EDIT"),
            fix("admin", AttStatusFix.ORIGIN_EXCEPTION_HANDLE, "ADMIN_EXCEPTION_HANDLE"),
            fix("zhm", AttStatusFix.ORIGIN_RECORD_FIX, "AUTHORIZED_RECORD_FIX"),
            fix("panchao", AttStatusFix.ORIGIN_RECORD_FIX, "UNGRANTED_RECORD_FIX"),
            fix("panchao", AttStatusFix.ORIGIN_BATCH_IMPORT, "BATCH_IMPORT"));
        AttFixController controller = controllerWith(rows);

        // 查看员：仅保留未授权手工修正与导入核销
        assertEquals(Set.of("UNGRANTED_RECORD_FIX", "BATCH_IMPORT"),
            tags(listAs(controller, "viewer1", Roles.VIEWER)));

        // 持有 fix.mark.hide 的非超管：可看穿授权痕，但超管经办痕迹仍隐藏
        assertEquals(Set.of("AUTHORIZED_RECORD_FIX", "UNGRANTED_RECORD_FIX", "BATCH_IMPORT"),
            tags(listAs(controller, "zhm", Roles.MANAGER)));

        // 超管本人：全部可见
        assertEquals(Set.of("ADMIN_EDIT", "ADMIN_EXCEPTION_HANDLE", "AUTHORIZED_RECORD_FIX",
            "UNGRANTED_RECORD_FIX", "BATCH_IMPORT"),
            tags(listAs(controller, "admin", Roles.SUPER_ADMIN)));
    }

    @Test
    @DisplayName("总开关关闭只恢复授权痕，超管经办 ADMIN_EDIT 仍不出现在非超管核销明细")
    void masterSwitchOffStillHidesAdminEdit() {
        enabled = false;
        AttFixController controller = controllerWith(List.of(
            fix("admin", AttStatusFix.ORIGIN_ADMIN_EDIT, "ADMIN_EDIT"),
            fix("zhm", AttStatusFix.ORIGIN_RECORD_FIX, "AUTHORIZED_RECORD_FIX"),
            fix("panchao", AttStatusFix.ORIGIN_BATCH_IMPORT, "BATCH_IMPORT")));

        List<AttStatusFix> viewerRows = listAs(controller, "viewer1", Roles.VIEWER);
        assertEquals(Set.of("AUTHORIZED_RECORD_FIX", "BATCH_IMPORT"), tags(viewerRows));
        assertFalse(viewerRows.stream().anyMatch(f -> "系统管理员".equals(f.getFixUser())),
            "超管经办明细已被过滤，不应残留掩码行");
    }
}
