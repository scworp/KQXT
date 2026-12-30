package com.att.service;

import com.att.entity.AttPerson;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttStatusFixMapper;
import com.att.mapper.AttUserMapper;
import com.att.mapper.AttWhitelistMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 人员统计口径测试（总/在职/离职/停用/已删除/实际参与打卡考勤） */
class AttPersonServiceTest {

    private AttPersonMapper personMapper;
    private AttRecordMapper recordMapper;
    private com.att.mapper.AttWhitelistMapper whitelistMapper;
    private AttDepartmentService departmentService;
    private AttPersonService service;

    @BeforeEach
    void setUp() throws Exception {
        personMapper = mock(AttPersonMapper.class);
        recordMapper = mock(AttRecordMapper.class);
        whitelistMapper = mock(com.att.mapper.AttWhitelistMapper.class);
        departmentService = mock(AttDepartmentService.class);
        service = new AttPersonService(personMapper, recordMapper,
            whitelistMapper, mock(AttStatusFixMapper.class), mock(AttUserMapper.class));
        Field f = AttPersonService.class.getDeclaredField("departmentService");
        f.setAccessible(true);
        f.set(service, departmentService);
    }

    @Test
    void 全局统计返回各状态并计算未打卡人数() {
        when(personMapper.stats(null, false)).thenReturn(Map.of(
            "total", 236, "active", 227, "leaved", 2, "suspended", 7, "deleted", 0, "exempt", 9, "attended", 222));
        Map<String, Object> s = service.stats(null);
        assertEquals(236, s.get("total"));
        assertEquals(227, s.get("active"));
        assertEquals(2, s.get("leaved"));
        assertEquals(7, s.get("suspended"));
        assertEquals(0, s.get("deleted"));
        assertEquals(9, s.get("exempt"));
        assertEquals(222, s.get("attended"));
        assertEquals(5, s.get("noPunch"));
    }

    @Test
    void 选一级部门时统计展开含二级() {
        when(departmentService.expandNames("行政审批局"))
            .thenReturn(List.of("行政审批局", "政务服务股", "办公室"));
        when(personMapper.stats(any(), eq(false))).thenReturn(Map.of(
            "total", 81, "active", 78, "leaved", 1, "suspended", 2, "deleted", 0, "exempt", 4, "attended", 75));

        Map<String, Object> s = service.stats("行政审批局");
        assertEquals(81, s.get("total"));
        assertEquals(4, s.get("exempt"));
        assertEquals(75, s.get("attended"));
        assertEquals(3, s.get("noPunch"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> cap = ArgumentCaptor.forClass(List.class);
        verify(personMapper).stats(cap.capture(), eq(false));
        assertEquals(List.of("行政审批局", "政务服务股", "办公室"), cap.getValue());
    }

    @Test
    void 未分配部门走空值匹配() {
        when(personMapper.stats(null, true)).thenReturn(Map.of("total", 3, "active", 3, "attended", 1));
        Map<String, Object> s = service.stats(AttStatusService.UNASSIGNED_DEPT);
        assertEquals(3, s.get("total"));
        assertEquals(1, s.get("attended"));
        verify(personMapper).stats(null, true);
        verify(departmentService, never()).expandNames(any());
    }

    @Test
    void 统计查询为空时安全返回全零() {
        Map<String, Object> s = service.stats("不存在的部门");
        assertEquals(0, s.get("total"));
        assertEquals(0, s.get("active"));
        assertEquals(0, s.get("exempt"));
        assertEquals(0, s.get("attended"));
        assertEquals(0, s.get("noPunch"));
    }

    @Test
    void 免考勤筛选按在职且今日生效区间构造条件() {
        when(personMapper.selectPage(any(), any()))
            .thenReturn(new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 20));
        service.page(1, 20, null, null, false, null, null, true);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AttPerson>> cap =
            ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper.class);
        verify(personMapper).selectPage(any(), cap.capture());
        String sql = cap.getValue().getSqlSegment();
        assertTrue(sql.contains("status ="), sql);
        assertTrue(sql.contains("attendance_exempt ="), sql);
        assertTrue(sql.contains("exempt_start"), sql);
        assertTrue(sql.contains("exempt_end"), sql);
        assertTrue(sql.contains("date('now','localtime')"), sql);
    }

    @Test
    void 启用免考勤时自动停用其启用中的白名单条目() {
        AttPerson p = new AttPerson();
        p.setId(9L);
        p.setName("张三");
        p.setAttNumber("100");
        p.setStatus(1);
        p.setDeleted(0);
        when(personMapper.selectById(9L)).thenReturn(p);

        com.att.entity.AttWhitelist w = new com.att.entity.AttWhitelist();
        w.setId(5L);
        w.setAttNumber("100");
        w.setEnabled(1);
        when(whitelistMapper.selectList(any())).thenReturn(java.util.List.of(w));
        when(personMapper.update(org.mockito.ArgumentMatchers.isNull(), any())).thenReturn(1);

        Map<String, Object> r = service.setExempt(9L, true,
            java.time.LocalDate.of(2026, 12, 22), null, " 领导批准 ");
        assertEquals(true, r.get("exempt"));
        assertEquals("2026-12-22", r.get("start"));
        assertNull(r.get("end"));
        assertEquals(1, r.get("whitelistDisabled"));
        verify(whitelistMapper).updateById(any(com.att.entity.AttWhitelist.class));
        verify(personMapper).update(org.mockito.ArgumentMatchers.isNull(), any());
    }

    @Test
    void 免考勤校验_仅在职可设且结束不早于开始() {
        AttPerson off = new AttPerson();
        off.setId(10L);
        off.setStatus(0);
        when(personMapper.selectById(10L)).thenReturn(off);
        IllegalArgumentException ex1 = assertThrows(IllegalArgumentException.class,
            () -> service.setExempt(10L, true, java.time.LocalDate.of(2026, 12, 22), null, null));
        assertTrue(ex1.getMessage().contains("仅在职"));

        AttPerson active = new AttPerson();
        active.setId(11L);
        active.setStatus(1);
        active.setDeleted(0);
        when(personMapper.selectById(11L)).thenReturn(active);
        IllegalArgumentException ex2 = assertThrows(IllegalArgumentException.class,
            () -> service.setExempt(11L, true, java.time.LocalDate.of(2026, 12, 22),
                java.time.LocalDate.of(2026, 12, 21), null));
        assertTrue(ex2.getMessage().contains("不能早于"));
        verify(personMapper, never()).update(org.mockito.ArgumentMatchers.isNull(), any());
    }

    @Test
    void 取消免考勤显式清空字段并返回未启用() {
        AttPerson p = new AttPerson();
        p.setId(12L);
        p.setStatus(1);
        p.setDeleted(0);
        when(personMapper.selectById(12L)).thenReturn(p);
        when(personMapper.update(org.mockito.ArgumentMatchers.isNull(), any())).thenReturn(1);
        Map<String, Object> r = service.setExempt(12L, false, null, null, null);
        assertEquals(false, r.get("exempt"));
        verify(whitelistMapper, never()).updateById(any(com.att.entity.AttWhitelist.class));
    }

    @Test
    void 回填最后一次真实打卡与未打卡天数() {
        AttPerson recent = new AttPerson(); recent.setAttNumber("1");
        AttPerson old = new AttPerson(); old.setAttNumber("2");
        AttPerson never = new AttPerson(); never.setAttNumber("3");
        List<AttPerson> persons = List.of(recent, old, never);
        // 用「今天」而不是固定日期，避免跨日后 idleDays 断言失效（跨日陷阱）
        java.time.LocalDate today = java.time.LocalDate.now();
        when(recordMapper.selectLastRealPunchByAttNumbers(any())).thenReturn(List.of(
            Map.of("att_number", "1", "punch_time", today + " 08:00:00"),
            Map.of("att_number", "2", "punch_time", "2026-11-01 17:00:00")));

        service.fillLastPunchTime(persons);

        assertEquals(java.time.LocalDateTime.of(today, java.time.LocalTime.of(8, 0)), recent.getLastPunchTime());
        assertEquals(0, recent.getLastPunchIdleDays());
        assertEquals(java.time.LocalDateTime.of(2026, 11, 1, 17, 0), old.getLastPunchTime());
        assertEquals((int) java.time.temporal.ChronoUnit.DAYS.between(
            java.time.LocalDate.of(2026, 11, 1), today), old.getLastPunchIdleDays());
        assertNull(never.getLastPunchTime());
        assertNull(never.getLastPunchIdleDays());
        verify(recordMapper, times(1)).selectLastRealPunchByAttNumbers(any());
    }

    @Test
    void 白名单人员最后一次打卡取自动生成时间() {
        AttPerson wl = new AttPerson(); wl.setAttNumber("W1");
        AttPerson normal = new AttPerson(); normal.setAttNumber("N1");
        java.time.LocalDate today = java.time.LocalDate.now();
        com.att.entity.AttWhitelist w = new com.att.entity.AttWhitelist();
        w.setAttNumber("W1");
        w.setEnabled(1);
        when(whitelistMapper.selectList(any())).thenReturn(java.util.List.of(w));
        // 白名单人员：含 EXEMPT 自动生成卡（当天 17:01）；非白名单：只看真实打卡
        when(recordMapper.selectLastPunchByAttNumbers(java.util.List.of("W1"))).thenReturn(java.util.List.of(
            java.util.Map.of("att_number", "W1", "punch_time", today + " 17:01:00")));
        when(recordMapper.selectLastRealPunchByAttNumbers(java.util.List.of("N1"))).thenReturn(java.util.List.of(
            java.util.Map.of("att_number", "N1", "punch_time", "2026-11-01 17:00:00")));

        service.fillLastPunchTime(java.util.List.of(wl, normal));

        assertEquals(java.time.LocalDateTime.of(today, java.time.LocalTime.of(17, 1)), wl.getLastPunchTime());
        assertEquals(0, wl.getLastPunchIdleDays());
        assertEquals(java.time.LocalDateTime.of(2026, 11, 1, 17, 0), normal.getLastPunchTime());
        verify(recordMapper).selectLastPunchByAttNumbers(java.util.List.of("W1"));
        verify(recordMapper).selectLastRealPunchByAttNumbers(java.util.List.of("N1"));
    }

    @Test
    void 停用白名单后最后一次打卡恢复真实打卡() {
        AttPerson wl = new AttPerson(); wl.setAttNumber("W1");
        com.att.entity.AttWhitelist w = new com.att.entity.AttWhitelist();
        w.setAttNumber("W1");
        w.setEnabled(0);
        when(whitelistMapper.selectList(any())).thenReturn(java.util.List.of(w));
        when(recordMapper.selectLastRealPunchByAttNumbers(java.util.List.of("W1"))).thenReturn(java.util.List.of(
            java.util.Map.of("att_number", "W1", "punch_time", "2026-12-01 08:30:00")));

        service.fillLastPunchTime(java.util.List.of(wl));

        assertEquals(java.time.LocalDateTime.of(2026, 12, 1, 8, 30), wl.getLastPunchTime());
        verify(recordMapper, never()).selectLastPunchByAttNumbers(any());
        verify(recordMapper).selectLastRealPunchByAttNumbers(java.util.List.of("W1"));
    }

    // ===== 调部门联动回写历史记录（2026-12-24 方案 A） =====

    private AttPerson person(long id, String name, String attNumber, String dept) {
        AttPerson p = new AttPerson();
        p.setId(id);
        p.setName(name);
        p.setAttNumber(attNumber);
        p.setDepartment(dept);
        p.setStatus(1);
        p.setDeleted(0);
        return p;
    }

    @Test
    void 调部门后回写历史打卡与日汇总并回报条数() {
        AttPerson old = person(5L, "张三", "100", "办公室");
        when(personMapper.selectById(5L)).thenReturn(old);
        when(personMapper.syncRecordDepartment("100", "项目代办股")).thenReturn(37);
        when(personMapper.syncDailyDepartment("100", "项目代办股")).thenReturn(2);

        AttPerson upd = person(5L, "张三", "100", "项目代办股");
        Map<String, Object> r = service.updateWithAttNumberMigration(upd);

        assertEquals(Boolean.TRUE, r.get("deptChanged"));
        assertEquals("办公室", r.get("oldDepartment"));
        assertEquals("项目代办股", r.get("newDepartment"));
        assertEquals(37, r.get("deptRecords"));
        assertEquals(2, r.get("deptDaily"));
        assertNull(r.get("deptSyncSkipped"));
        verify(personMapper).syncRecordDepartment("100", "项目代办股");
        verify(personMapper).syncDailyDepartment("100", "项目代办股");
    }

    @Test
    void 转入数据保留人员不回写历史记录() {
        AttPerson old = person(6L, "李四", "200", "办公室");
        when(personMapper.selectById(6L)).thenReturn(old);

        AttPerson upd = person(6L, "李四", "200", AttStatusService.ARCHIVE_DEPT);
        Map<String, Object> r = service.updateWithAttNumberMigration(upd);

        assertEquals(Boolean.TRUE, r.get("deptChanged"));
        assertEquals("ARCHIVE", r.get("deptSyncSkipped"));
        assertEquals(0, r.get("deptRecords"));
        assertEquals(0, r.get("deptDaily"));
        verify(personMapper, never()).syncRecordDepartment(any(), any());
        verify(personMapper, never()).syncDailyDepartment(any(), any());
    }

    @Test
    void 从归档部门移出时回写为新部门() {
        AttPerson old = person(7L, "王五", "300", AttStatusService.ARCHIVE_DEPT);
        when(personMapper.selectById(7L)).thenReturn(old);
        when(personMapper.syncRecordDepartment("300", "总公司")).thenReturn(274);

        AttPerson upd = person(7L, "王五", "300", "总公司");
        Map<String, Object> r = service.updateWithAttNumberMigration(upd);

        assertEquals(Boolean.TRUE, r.get("deptChanged"));
        assertEquals(274, r.get("deptRecords"));
        assertEquals(0, r.get("deptDaily"));
        verify(personMapper).syncRecordDepartment("300", "总公司");
    }

    @Test
    void 部门未变化不回写记录() {
        AttPerson old = person(8L, "赵六", "400", "办公室");
        when(personMapper.selectById(8L)).thenReturn(old);

        AttPerson upd = person(8L, "赵六", "400", "办公室");
        Map<String, Object> r = service.updateWithAttNumberMigration(upd);

        assertNull(r.get("deptChanged"));
        verify(personMapper, never()).syncRecordDepartment(any(), any());
        verify(personMapper, never()).syncDailyDepartment(any(), any());
    }
}
