package com.att.controller;

import com.att.common.Perms;
import com.att.common.Result;
import com.att.entity.AttUser;
import com.att.mapper.AttUserMapper;
import com.att.service.AttStatusService;
import com.att.service.PermService;
import com.att.service.ZkAttendanceSyncService;
import com.att.task.ZkAttendanceSyncScheduler;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 顶栏状态接口权限裁剪：外部同步摘要仅 system.config 可见，异常数仅 exception.view 可见。
 */
class HeaderStatusControllerTest {

    @Test
    @DisplayName("无 system.config 的考勤管理员：不返回外部同步摘要，只返回异常数")
    @SuppressWarnings("unchecked")
    void managerDoesNotSeeZkSummary() {
        ZkAttendanceSyncService sync = mock(ZkAttendanceSyncService.class);
        ZkAttendanceSyncScheduler scheduler = mock(ZkAttendanceSyncScheduler.class);
        AttStatusService status = mock(AttStatusService.class);
        PermService perms = mock(PermService.class);
        AttUserMapper userMapper = mock(AttUserMapper.class);
        HttpServletRequest req = mock(HttpServletRequest.class);
        AttUser u = new AttUser();
        u.setId(2L);
        when(req.getAttribute("userId")).thenReturn(2L);
        when(userMapper.selectById(2L)).thenReturn(u);
        when(perms.effectiveOf(u)).thenReturn(Set.of(Perms.DASHBOARD_VIEW, Perms.EXCEPTION_VIEW));
        Map<String, Object> stats = new HashMap<>();
        stats.put("pendingExceptions", 3);
        when(status.dashboardStats(any(LocalDate.class))).thenReturn(stats);

        HeaderStatusController c = new HeaderStatusController(sync, scheduler, status, perms, userMapper);
        Result<?> r = c.status(req);
        Map<String, Object> data = (Map<String, Object>) r.getData();
        assertNull(data.get("zk"), "无 system.config 不应返回外部同步摘要");
        assertEquals(3, data.get("pendingExceptions"));
        verifyNoInteractions(sync, scheduler);
    }

    @Test
    @DisplayName("无 exception.view：异常数返回 0，且不触发异常统计")
    @SuppressWarnings("unchecked")
    void noExceptionViewReturnsZero() {
        ZkAttendanceSyncService sync = mock(ZkAttendanceSyncService.class);
        ZkAttendanceSyncScheduler scheduler = mock(ZkAttendanceSyncScheduler.class);
        AttStatusService status = mock(AttStatusService.class);
        PermService perms = mock(PermService.class);
        AttUserMapper userMapper = mock(AttUserMapper.class);
        HttpServletRequest req = mock(HttpServletRequest.class);
        AttUser u = new AttUser();
        u.setId(3L);
        when(req.getAttribute("userId")).thenReturn(3L);
        when(userMapper.selectById(3L)).thenReturn(u);
        when(perms.effectiveOf(u)).thenReturn(Set.of(Perms.DASHBOARD_VIEW));

        HeaderStatusController c = new HeaderStatusController(sync, scheduler, status, perms, userMapper);
        Map<String, Object> data = (Map<String, Object>) c.status(req).getData();
        assertNull(data.get("zk"));
        assertEquals(0, data.get("pendingExceptions"));
        verifyNoInteractions(sync, scheduler, status);
    }

    @Test
    @DisplayName("超管（system.config + exception.view）：返回同步摘要与异常数")
    @SuppressWarnings("unchecked")
    void adminSeesBoth() {
        ZkAttendanceSyncService sync = mock(ZkAttendanceSyncService.class);
        ZkAttendanceSyncScheduler scheduler = mock(ZkAttendanceSyncScheduler.class);
        AttStatusService status = mock(AttStatusService.class);
        PermService perms = mock(PermService.class);
        AttUserMapper userMapper = mock(AttUserMapper.class);
        HttpServletRequest req = mock(HttpServletRequest.class);
        AttUser u = new AttUser();
        u.setId(1L);
        when(req.getAttribute("userId")).thenReturn(1L);
        when(userMapper.selectById(1L)).thenReturn(u);
        when(perms.effectiveOf(u)).thenReturn(Set.of(Perms.DASHBOARD_VIEW, Perms.SYSTEM_CONFIG, Perms.EXCEPTION_VIEW));
        Map<String, Object> view = new HashMap<>();
        view.put("enabled", true);
        view.put("running", false);
        view.put("lastRun", "2026-12-18 08:00:00");
        view.put("lastSuccess", "2026-12-18 08:00:00");
        Map<String, Object> lr = new HashMap<>();
        lr.put("ok", true);
        lr.put("message", "同步完成");
        view.put("lastResult", lr);
        when(sync.viewConfig()).thenReturn(view);
        when(scheduler.nextRunAt()).thenReturn("2026-12-18 08:10:00");
        Map<String, Object> stats = new HashMap<>();
        stats.put("pendingExceptions", 5);
        when(status.dashboardStats(any(LocalDate.class))).thenReturn(stats);

        HeaderStatusController c = new HeaderStatusController(sync, scheduler, status, perms, userMapper);
        Map<String, Object> data = (Map<String, Object>) c.status(req).getData();
        Map<String, Object> zk = (Map<String, Object>) data.get("zk");
        assertNotNull(zk);
        assertEquals(true, zk.get("enabled"));
        assertEquals(true, zk.get("lastOk"));
        assertEquals("2026-12-18 08:10:00", zk.get("nextRun"));
        assertEquals(5, data.get("pendingExceptions"));
    }
}
