package com.att.service;

import com.att.dto.ImportReconcileDTO;
import com.att.dto.ImportResultDTO;
import com.att.dto.ImportRowDTO;
import com.att.entity.AttPerson;
import com.att.entity.AttRecord;
import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttRuleMapper;
import com.att.mapper.AttRulePeriodMapper;
import com.att.mapper.AttStatusFixMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 考勤记录服务单元测试（Mapper mock + 真实规则引擎）。
 * <p>
 * 重点锁定三类容易反复踩的缺陷：
 * <ol>
 *   <li>补卡/改时间必须在规则窗口内，窗口外写入等于脏数据；</li>
 *   <li>punch_type 重算与改时间必须能写 null（MyBatis-Plus 默认跳过 null 会留下旧值）；</li>
 *   <li>导入的时间格式、未来/出厂时间戳、重复与缺考勤号的边界必须拒入而不是静默入库。</li>
 * </ol>
 */
class AttRecordServiceTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 7); // 周一
    private static final String ATT = "1001";

    private AttRecordMapper recordMapper;
    private AttPersonService personService;
    private AttRuleMapper ruleMapper;
    private AttRulePeriodMapper periodMapper;
    private AttHolidayMapper holidayMapper;
    private AttStatusFixMapper statusFixMapper;
    private AttStatusService statusService;

    private AttRecordService service;
    private AttPerson person;

    /**
     * LambdaUpdateWrapper.set / LambdaQueryWrapper 需要 TableInfo（列名缓存）才能解析方法引用，
     * 纯 Mockito 单测没有 MyBatis 启动流程，必须手工初始化一次。
     */
    @BeforeAll
    static void initTableInfo() {
        com.baomidou.mybatisplus.core.MybatisConfiguration configuration =
            new com.baomidou.mybatisplus.core.MybatisConfiguration();
        for (Class<?> entity : List.of(
            AttRecord.class,
            com.att.entity.AttRule.class,
            com.att.entity.AttRulePeriod.class,
            AttPerson.class,
            com.att.entity.AttDaily.class,
            com.att.entity.AttStatusFix.class,
            com.att.entity.AttHoliday.class,
            com.att.entity.AttUser.class)) {
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(configuration, ""), entity);
        }
    }

    @BeforeEach
    void setUp() {
        recordMapper = mock(AttRecordMapper.class);
        personService = mock(AttPersonService.class);
        ruleMapper = mock(AttRuleMapper.class);
        periodMapper = mock(AttRulePeriodMapper.class);
        com.att.service.AttDeviceService deviceService = mock(com.att.service.AttDeviceService.class);
        holidayMapper = mock(AttHolidayMapper.class);
        statusFixMapper = mock(AttStatusFixMapper.class);
        statusService = mock(AttStatusService.class);

        AttRuleEngine engine = new AttRuleEngine(ruleMapper, periodMapper, null);
        service = new AttRecordService(recordMapper, personService, engine, ruleMapper, periodMapper,
            deviceService, holidayMapper, statusFixMapper, statusService, mock(com.att.mapper.AttZkAttendanceMapper.class));

        person = new AttPerson();
        person.setId(1L);
        person.setAttNumber(ATT);
        person.setName("张三");
        person.setDepartment("办公室");
        person.setStatus(1);
        person.setDeleted(0);

        AttRule rule = new AttRule();
        rule.setId(10L);
        rule.setRuleName("标准");
        rule.setScopeType("GLOBAL");
        rule.setEnabled(1);
        rule.setDeleted(0);

        AttRulePeriod p = new AttRulePeriod();
        p.setPeriodNo(1);
        p.setInStart(LocalTime.of(8, 0));
        p.setInEnd(LocalTime.of(9, 0));
        p.setOutStart(LocalTime.of(17, 0));
        p.setOutEnd(LocalTime.of(21, 0));

        when(ruleMapper.selectList(any())).thenReturn(List.of(rule));
        when(periodMapper.selectList(any())).thenReturn(List.of(p));
        when(holidayMapper.findByDate(any())).thenReturn(null);
        when(personService.getByAttNumber(anyString())).thenReturn(person);
        when(personService.getByAttNumberAny(anyString())).thenReturn(person);
        when(personService.autoCreateOrUpdate(any(), any(), any(), anyBoolean())).thenReturn(person);
        when(personService.listActiveByName(any())).thenReturn(Collections.emptyList());
        when(recordMapper.findByPersonTime(any(), any())).thenReturn(null);
        when(recordMapper.insert(any(AttRecord.class))).thenReturn(1);
        when(recordMapper.update(isNull(), any())).thenReturn(1);
        when(recordMapper.deleteByIds(any())).thenReturn(1);
    }

    private static LocalDateTime at(int h, int m) {
        return DAY.atTime(h, m);
    }

    private static AttRecord existing(Long id, LocalDateTime time, String type) {
        AttRecord r = new AttRecord();
        r.setId(id);
        r.setAttNumber(ATT);
        r.setPersonName("张三");
        r.setDepartment("办公室");
        r.setPunchTime(time);
        r.setPunchType(type);
        return r;
    }

    // ===================== 补卡 =====================

    @Test
    @DisplayName("补卡成功：来源标记为 SUPPLEMENT，按规则判定类型并带序列号")
    void supplementSuccess() {
        service.supplement(ATT, at(8, 30), "外出未刷卡", "admin");

        ArgumentCaptor<AttRecord> captor = ArgumentCaptor.forClass(AttRecord.class);
        verify(recordMapper).insert(captor.capture());
        AttRecord saved = captor.getValue();
        assertEquals("SUPPLEMENT", saved.getSource());
        assertEquals("MORNING_IN", saved.getPunchType());
        assertEquals("办公室", saved.getDepartment());
        assertEquals(0, saved.getHasMask().intValue());
        assertEquals(0, saved.getTemperature().intValue());
        assertTrue(saved.getSerialNo().startsWith("SUPP-" + ATT + "-"));
    }

    @Test
    @DisplayName("补卡时间不在任何打卡窗口时拒绝，并提示可选时刻")
    void supplementRejectsTimeOutsideWindows() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> service.supplement(ATT, at(12, 0), "误操作", "admin"));
        assertTrue(e.getMessage().contains("不在任何打卡窗口"));
        verify(recordMapper, never()).insert(any(AttRecord.class));
    }

    @Test
    @DisplayName("补卡与已有打卡同一时刻时拒绝，避免撞唯一索引")
    void supplementRejectsDuplicate() {
        when(recordMapper.findByPersonTime(ATT, at(8, 30))).thenReturn(existing(5L, at(8, 30), "MORNING_IN"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> service.supplement(ATT, at(8, 30), "重复", "admin"));
        assertTrue(e.getMessage().contains("已有打卡记录"));
    }

    @Test
    @DisplayName("补卡考勤号不存在时拒绝")
    void supplementRejectsUnknownPerson() {
        when(personService.getByAttNumber("9999")).thenReturn(null);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> service.supplement("9999", at(8, 30), "无此人", "admin"));
        assertTrue(e.getMessage().contains("考勤号不存在"));
    }

    @Test
    @DisplayName("补卡不允许未来时间与 2000 年前的设备脏时间")
    void supplementRejectsFutureAndFactoryDefault() {
        assertThrows(IllegalArgumentException.class,
            () -> service.supplement(ATT, LocalDateTime.now().plusMinutes(10), "未来", "admin"));
        assertThrows(IllegalArgumentException.class,
            () -> service.supplement(ATT, LocalDateTime.of(2000, 1, 1, 8, 30), "出厂时间", "admin"));
    }

    // ===================== 改时间 =====================

    @Test
    @DisplayName("改时间为原值时直接返回未变更，不写库")
    void updatePunchTimeNoopWhenUnchanged() {
        when(recordMapper.selectById(9L)).thenReturn(existing(9L, at(8, 30), "MORNING_IN"));

        java.util.Map<String, Object> r = service.updatePunchTime(9L, at(8, 30), "无变化", "admin");

        assertEquals(Boolean.FALSE, r.get("changed"));
        verify(recordMapper, never()).update(isNull(), any());
    }

    @Test
    @DisplayName("改时间撞到同人另一条记录时拒绝")
    void updatePunchTimeRejectsConflict() {
        when(recordMapper.selectById(9L)).thenReturn(existing(9L, at(8, 30), "MORNING_IN"));
        when(recordMapper.findByPersonTime(ATT, at(8, 40))).thenReturn(existing(10L, at(8, 40), "MORNING_IN"));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> service.updatePunchTime(9L, at(8, 40), "冲突", "admin"));
        assertTrue(e.getMessage().contains("已有另一条打卡记录"));
    }

    @Test
    @DisplayName("改到窗口外时 punch_type 清空，且走显式 set 而非 updateById")
    void updatePunchTimeClearsTypeWithExplicitSet() {
        when(recordMapper.selectById(9L)).thenReturn(existing(9L, at(8, 30), "MORNING_IN"));

        java.util.Map<String, Object> r = service.updatePunchTime(9L, at(12, 0), "改到午休", "admin");

        assertEquals(Boolean.TRUE, r.get("changed"));
        assertNull(r.get("punchType"));
        // 必须 update(null, wrapper)：updateById 会跳过 null，库里残留旧固化类型
        verify(recordMapper).update(isNull(), any());
        verify(recordMapper, never()).updateById(any(AttRecord.class));
    }

    @Test
    @DisplayName("改时间不允许未来与 2000 年前的时间；记录不存在时报错")
    void updatePunchTimeValidation() {
        assertThrows(IllegalArgumentException.class,
            () -> service.updatePunchTime(9L, LocalDateTime.now().plusHours(2), "未来", "admin"));
        assertThrows(IllegalArgumentException.class,
            () -> service.updatePunchTime(9L, LocalDateTime.of(1999, 12, 31, 8, 0), "出厂", "admin"));

        when(recordMapper.selectById(404L)).thenReturn(null);
        assertThrows(IllegalArgumentException.class,
            () -> service.updatePunchTime(404L, at(8, 30), "不存在", "admin"));
    }

    // ===================== 按规则重算 punch_type =====================

    @Test
    @DisplayName("重算范围校验：开始晚于结束、跨度超 366 天都拒绝")
    void recalcPunchTypeRangeValidation() {
        assertThrows(IllegalArgumentException.class,
            () -> service.recalcPunchType(DAY, DAY.minusDays(1), "admin"));
        assertThrows(IllegalArgumentException.class,
            () -> service.recalcPunchType(DAY, DAY.plusDays(367), "admin"));
    }

    @Test
    @DisplayName("重算只改判定结果不一致的记录，窗口外的清为 null")
    void recalcPunchTypeClearsUnclassifiableRows() {
        AttRecord stale = existing(2L, at(12, 0), "MORNING_IN");   // 窗口外 → null
        AttRecord ok = existing(3L, at(8, 30), "MORNING_IN");      // 一致 → 不动
        when(recordMapper.selectList(any())).thenReturn(List.of(stale, ok));

        java.util.Map<String, Object> r = service.recalcPunchType(DAY, DAY, "admin");

        assertEquals(2, r.get("scanned"));
        assertEquals(1, r.get("changed"));
        assertEquals(1, r.get("cleared"));
        assertEquals(1, ((List<?>) r.get("samples")).size());
        // 两次调用：selectList 取记录；update 只对变更那条
        verify(recordMapper, times(1)).update(isNull(), any());
    }

    @Test
    @DisplayName("重算变更明细最多保留 20 条，计数仍按实际变更数")
    void recalcPunchTypeSamplesCappedAt20() {
        List<AttRecord> rows = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            rows.add(existing((long) i + 1, at(12, i % 60), "MORNING_IN"));
        }
        when(recordMapper.selectList(any())).thenReturn(rows);

        java.util.Map<String, Object> r = service.recalcPunchType(DAY, DAY, "admin");

        assertEquals(25, r.get("changed"));
        assertEquals(20, ((List<?>) r.get("samples")).size());
    }

    // ===================== 导入 =====================

    private static ImportRowDTO row(String attNumber, String name, String punchTime) {
        ImportRowDTO dto = new ImportRowDTO();
        dto.setAttNumber(attNumber);
        dto.setName(name);
        dto.setDepartment("办公室");
        dto.setPunchTime(punchTime);
        dto.setMachineNo("1");
        dto.setCompareMethod("1");
        dto.setHasMask("0");
        dto.setTemperature("36.5");
        return dto;
    }

    @Test
    @DisplayName("导入兼容常见时间格式（含 Excel 日期序列号与纯日期）")
    void manualImportParsesCommonTimeFormats() {
        List<ImportRowDTO> rows = List.of(
            row(ATT, "张三", "2026-12-07 08:30:00"),
            row(ATT, "张三", "2026-12-07 08:31"),
            row(ATT, "张三", "2026/12/07 08:32:00"),
            row(ATT, "张三", "2026-12-7 8:33"),
            row(ATT, "张三", "2026-12-07T08:34:00"),
            row(ATT, "张三", "2026-12-07"),
            row(ATT, "张三", "45678.5"));

        ImportResultDTO r = service.manualImport(rows);

        assertEquals(7, r.getTotalRows());
        assertEquals(7, r.getImportedRows());
        assertEquals(0, r.getInvalidRows());

        ArgumentCaptor<AttRecord> captor = ArgumentCaptor.forClass(AttRecord.class);
        verify(recordMapper, times(7)).insert(captor.capture());
        List<AttRecord> saved = captor.getAllValues();
        assertEquals(at(8, 30), saved.get(0).getPunchTime());
        assertEquals(at(8, 31), saved.get(1).getPunchTime());
        assertEquals(at(8, 32), saved.get(2).getPunchTime());
        assertEquals(at(8, 33), saved.get(3).getPunchTime());
        assertEquals(at(8, 34), saved.get(4).getPunchTime());
        assertEquals(DAY.atStartOfDay(), saved.get(5).getPunchTime());
        assertEquals(2025, saved.get(6).getPunchTime().getYear());
        assertEquals(LocalTime.NOON, saved.get(6).getPunchTime().toLocalTime());
        // 窗口内的四条按规则判为上午签到，窗口外/纯日期不归类
        assertEquals("MORNING_IN", saved.get(0).getPunchType());
        assertNull(saved.get(5).getPunchType());
    }

    @Test
    @DisplayName("导入拒绝未来时间、设备出厂时间与无法识别的时间格式")
    void manualImportRejectsInvalidTimes() {
        String future = LocalDateTime.now().plusMinutes(10).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        List<ImportRowDTO> rows = List.of(
            row(ATT, "张三", future),
            row(ATT, "张三", "1999-05-05 08:30:00"),
            row(ATT, "张三", "不是时间"));

        ImportResultDTO r = service.manualImport(rows);

        assertEquals(0, r.getImportedRows());
        assertEquals(3, r.getSkippedRows());
        assertEquals(1, r.getInvalidRows());
        assertEquals(1, r.getErrors().size());
        assertTrue(r.getQualityIssues().stream().anyMatch(s -> s.contains("未来")));
        assertTrue(r.getQualityIssues().stream().anyMatch(s -> s.contains("出厂默认")));
        verify(recordMapper, never()).insert(any(AttRecord.class));
    }

    @Test
    @DisplayName("导入缺少考勤号与重复记录分别计数，不静默丢弃")
    void manualImportCountsMissingNumberAndDuplicate() {
        when(recordMapper.findByPersonTime(ATT, at(8, 31))).thenReturn(existing(1L, at(8, 31), "MORNING_IN"));

        ImportResultDTO r = service.manualImport(List.of(
            row("", "张三", "2026-12-07 08:30:00"),
            row(ATT, "张三", "2026-12-07 08:31:00")));

        assertEquals(1, r.getInvalidRows());
        assertEquals(1, r.getDuplicateRows());
        assertEquals(0, r.getImportedRows());
        assertEquals(2, r.getSkippedRows());
        assertTrue(r.getQualityIssues().stream().anyMatch(s -> s.contains("缺少考勤号码")));
    }

    @Test
    @DisplayName("考勤号未建档但姓名唯一时按姓名归属，并提示归属结果")
    void manualImportFallsBackToUniqueName() {
        when(personService.getByAttNumberAny("7777")).thenReturn(null);
        when(personService.listActiveByName("张三")).thenReturn(List.of(person));

        ImportResultDTO r = service.manualImport(List.of(row("7777", "张三", "2026-12-07 08:30:00")));

        assertEquals(1, r.getImportedRows());
        assertEquals(1, r.getNameMatchedRows());
        ArgumentCaptor<AttRecord> captor = ArgumentCaptor.forClass(AttRecord.class);
        verify(recordMapper).insert(captor.capture());
        assertEquals(ATT, captor.getValue().getAttNumber());
        assertTrue(r.getQualityIssues().stream().anyMatch(s -> s.contains("已按姓名")));
    }

    @Test
    @DisplayName("全部落在休息日时给出说明，避免被当成导入失败")
    void manualImportWarnsWhenAllRowsOnRestDay() {
        when(holidayMapper.findByDate(any())).thenReturn(null);
        // 2026-12-05 是周六
        ImportResultDTO r = service.manualImport(List.of(row(ATT, "张三", "2026-12-05 08:30:00")));

        assertEquals(1, r.getImportedRows());
        assertTrue(r.getQualityIssues().stream().anyMatch(s -> s.contains("休息日")));
    }

    // ===================== 导入后自动对账 =====================

    private static AttRecord deviceAt(String att, String name, LocalDateTime time, String machine) {
        AttRecord r = new AttRecord();
        r.setAttNumber(att);
        r.setPersonName(name);
        r.setPunchTime(time);
        r.setMachineNo(machine);
        r.setDepartment("办公室");
        r.setSource("DEVICE");
        return r;
    }

    @Test
    @DisplayName("导入后自动对账：60秒容差、重复跳过的行计入文件侧、无设备数据日期不判文件差异")
    void manualImportReconcilesWithDeviceRecords() {
        when(recordMapper.selectDeviceRecords(anyString(), anyString())).thenReturn(List.of(
            deviceAt(ATT, "张三", at(8, 5), "1"),                       // 与重复行精确匹配
            deviceAt(ATT, "张三", at(17, 30), "1"),                     // 设备有、文件没有
            deviceAt(ATT, "张三", LocalDateTime.of(2026, 12, 8, 8, 1, 0), "1"), // 与 08:01:40 容差匹配
            deviceAt("2002", "李四", at(7, 55), "2")));                 // 设备有、文件没有
        when(recordMapper.findByPersonTime(ATT, at(8, 5))).thenReturn(existing(99L, at(8, 5), "MORNING_IN"));

        ImportResultDTO r = service.manualImport(List.of(
            row(ATT, "张三", "2026-12-07 08:05:00"),   // 重复跳过，但文件里确实有这笔
            row(ATT, "张三", "2026-12-07 13:05:00"),   // 文件有、设备没有
            row(ATT, "张三", "2026-12-08 08:01:40"),   // 与设备 08:01:00 相差 40 秒 → 匹配
            row(ATT, "张三", "2026-12-09 08:10:00"),   // 12-09 无设备记录 → 不判差异
            row("", "张三", "2026-12-07 08:30:00")));  // 缺考勤号：不进入文件侧

        assertEquals(3, r.getImportedRows());
        assertEquals(1, r.getDuplicateRows());
        ImportReconcileDTO rc = r.getReconcile();
        assertNotNull(rc);
        assertEquals("COMPARED", rc.getStatus());
        assertEquals("2026-12-07", rc.getStartDate());
        assertEquals("2026-12-09", rc.getEndDate());
        assertEquals(4, rc.getFileRows());
        assertEquals(4, rc.getDeviceRows());
        assertEquals(2, rc.getMatchedRows());
        assertEquals(2, rc.getDeviceOnlyCount());
        assertEquals(1, rc.getFileOnlyCount());
        assertEquals(2, rc.getDeviceActiveDays());
        assertEquals(1, rc.getFileUncoveredDays());
        assertEquals(2, rc.getDeviceOnly().size());
        assertEquals("2002", rc.getDeviceOnly().get(0).get("attNumber"));
        assertEquals("2026-12-07 07:55:00", rc.getDeviceOnly().get(0).get("punchTime"));
        assertEquals("2026-12-07 17:30:00", rc.getDeviceOnly().get(1).get("punchTime"));
        assertEquals("2026-12-07 13:05:00", rc.getFileOnly().get(0).get("punchTime"));
        assertEquals("1", rc.getFileOnly().get(0).get("machineNo"));
    }

    @Test
    @DisplayName("导入后自动对账：范围内无设备原始记录时标记 NO_DEVICE_DATA，不影响导入结果")
    void manualImportReconcileNoDeviceData() {
        when(recordMapper.selectDeviceRecords(anyString(), anyString())).thenReturn(Collections.emptyList());
        ImportResultDTO r = service.manualImport(List.of(row(ATT, "张三", "2026-12-07 08:30:00")));
        assertEquals(1, r.getImportedRows());
        ImportReconcileDTO rc = r.getReconcile();
        assertNotNull(rc);
        assertEquals("NO_DEVICE_DATA", rc.getStatus());
        assertEquals(1, rc.getFileRows());
        assertEquals(0, rc.getDeviceRows());
        assertEquals(0, rc.getDeviceOnlyCount());
        assertEquals(0, rc.getFileOnlyCount());
        assertEquals(1, rc.getFileUncoveredDays());
    }

    @Test
    @DisplayName("导入后自动对账：全部行无效时状态 NO_FILE_ROWS，不查询设备表")
    void manualImportReconcileNoValidRows() {
        ImportResultDTO r = service.manualImport(List.of(row("", "张三", "2026-12-07 08:30:00")));
        assertEquals(0, r.getImportedRows());
        assertEquals("NO_FILE_ROWS", r.getReconcile().getStatus());
        assertEquals(0, r.getReconcile().getFileRows());
        verify(recordMapper, never()).selectDeviceRecords(anyString(), anyString());
    }

    // ===================== I5 姓名候选与归属纠正 =====================

    @Test
    @DisplayName("未自动归属的行：按姓名相近给出 Top3 候选，记录上传人 import_user，同行计数准确")
    void manualImportCollectsUnmatchedGroupCandidates() {
        AttPerson created = new AttPerson();
        created.setId(7L);
        created.setAttNumber("9000");
        created.setName("张三");
        created.setDepartment("办公室");
        created.setStatus(1);
        created.setDeleted(0);
        when(personService.getByAttNumberAny("9000")).thenReturn(null);
        // 在池里同时放入刚创建的占位人员（同名），验证被排除、只留下真实档案候选
        when(personService.listMatchable()).thenReturn(List.of(created, person)); // 档案里的「张三」（1001）
        when(personService.autoCreateOrUpdate(anyString(), anyString(), any(), anyBoolean())).thenReturn(created);

        ImportResultDTO r = service.manualImport(List.of(
            row("9000", "张 三", "2026-12-07 08:30:00")),  // 归一化后与档案「张三」同名
            "manager");

        assertEquals(1, r.getImportedRows());
        assertEquals(0, r.getDuplicateRows());
        ArgumentCaptor<AttRecord> cap = ArgumentCaptor.forClass(AttRecord.class);
        verify(recordMapper).insert(cap.capture());
        assertEquals("manager", cap.getValue().getImportUser());
        assertEquals("9000", cap.getValue().getAttNumber());

        List<com.att.dto.ImportUnmatchedGroupDTO> groups = r.getUnmatchedGroups();
        assertNotNull(groups);
        assertEquals(1, groups.size());
        com.att.dto.ImportUnmatchedGroupDTO g = groups.get(0);
        assertEquals("9000", g.getAttNumber());
        assertEquals("张三", g.getPersonName());
        assertEquals(1, g.getRowCount());
        assertEquals(1, g.getImportedRows());
        assertEquals(1, g.getCandidates().size());
        com.att.dto.NameCandidateDTO cand = g.getCandidates().get(0);
        assertEquals(ATT, cand.getAttNumber());
        assertEquals("张三", cand.getPersonName());
        assertEquals("同名", cand.getReason());
    }

    @Test
    @DisplayName("未归属行没有相近候选（全新人员）时不出现在待确认分组中")
    void manualImportNoCandidateNoGroup() {
        AttPerson created = new AttPerson();
        created.setId(8L);
        created.setAttNumber("9001");
        created.setName("完全新");
        created.setDepartment("办公室");
        created.setStatus(1);
        created.setDeleted(0);
        when(personService.getByAttNumberAny("9001")).thenReturn(null);
        when(personService.listMatchable()).thenReturn(List.of(person)); // 张三，与"完全新"不像
        when(personService.autoCreateOrUpdate(anyString(), anyString(), any(), anyBoolean())).thenReturn(created);
        ImportResultDTO r = service.manualImport(List.of(row("9001", "完全新", "2026-12-07 08:30:00")), "admin");
        assertEquals(1, r.getImportedRows());
        assertNotNull(r.getUnmatchedGroups());
        assertTrue(r.getUnmatchedGroups().isEmpty());
    }

    @Test
    @DisplayName("归属纠正：本批占位记录改到目标人员并重算 punch_type，占位人员无引用则清理")
    void reassignMovesRecordsAndDeletesPlaceholder() {
        AttRecord src = new AttRecord();
        src.setId(555L);
        src.setAttNumber("9000");
        src.setPersonName("张三");
        src.setDepartment("办公室");
        src.setPunchTime(at(8, 30));
        src.setImportBatch("B1");
        when(recordMapper.countByImportBatch("B1")).thenReturn(1);
        when(recordMapper.selectImportBatchOwner("B1")).thenReturn("manager");
        when(recordMapper.selectList(any())).thenReturn(List.of(src));
        when(recordMapper.selectCount(any())).thenReturn(0L);
        when(recordMapper.findByPersonTime(ATT, at(8, 30))).thenReturn(null);
        when(personService.getByAttNumberAny(ATT)).thenReturn(person);
        when(personService.deleteIfUnreferenced("9000")).thenReturn(true);

        java.util.Map<String, Object> out = service.reassignImportedRecords("B1", "9000", ATT, "manager", false);
        assertEquals("B1", out.get("batchNo"));
        assertEquals(ATT, out.get("toAttNumber"));
        assertEquals("张三", out.get("toPersonName"));
        assertEquals(1, out.get("movedRecords"));
        assertEquals(0, out.get("mergedDuplicates"));
        assertEquals(true, out.get("personDeleted"));

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<AttRecord>> w =
            ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class);
        verify(recordMapper).update(isNull(), w.capture());
        String set = w.getValue().getSqlSet();
        assertTrue(set.contains("att_number"), set);
        assertTrue(set.contains("punch_type"), set);
        assertTrue(set.contains("department"), set);
        verify(recordMapper, never()).deleteById(any(Long.class));
        verify(personService).deleteIfUnreferenced("9000");
    }

    @Test
    @DisplayName("归属纠正：目标已有同人同时间打卡 → 按重复合并（删占位记录），不重复插入")
    void reassignMergesDuplicatePunch() {
        AttRecord src = new AttRecord();
        src.setId(556L);
        src.setAttNumber("9000");
        src.setPunchTime(at(8, 30));
        src.setImportBatch("B1");
        when(recordMapper.countByImportBatch("B1")).thenReturn(1);
        when(recordMapper.selectImportBatchOwner("B1")).thenReturn("admin");
        when(recordMapper.selectList(any())).thenReturn(List.of(src));
        when(recordMapper.findByPersonTime(ATT, at(8, 30))).thenReturn(existing(1L, at(8, 30), "MORNING_IN"));
        when(recordMapper.selectCount(any())).thenReturn(0L);
        when(personService.getByAttNumberAny(ATT)).thenReturn(person);
        when(personService.deleteIfUnreferenced("9000")).thenReturn(true);

        java.util.Map<String, Object> out = service.reassignImportedRecords("B1", "9000", ATT, "admin", true);
        assertEquals(0, out.get("movedRecords"));
        assertEquals(1, out.get("mergedDuplicates"));
        verify(recordMapper).deleteById(556L);
        verify(recordMapper, never()).update(isNull(), any());
    }

    @Test
    @DisplayName("归属纠正：非超管不能处理他人批次；重复处理/参数非法被拒")
    void reassignGuards() {
        when(recordMapper.countByImportBatch("B1")).thenReturn(1);
        when(recordMapper.selectImportBatchOwner("B1")).thenReturn("admin");
        assertThrows(SecurityException.class,
            () -> service.reassignImportedRecords("B1", "9000", ATT, "manager", false));
        // 超管可处理任何人上传的批次（继续走到"该批没有此考勤号记录"）
        when(recordMapper.selectList(any())).thenReturn(Collections.emptyList());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> service.reassignImportedRecords("B1", "9000", ATT, "admin", true));
        assertTrue(e.getMessage().contains("没有考勤号 9000"), e.getMessage());
        assertThrows(IllegalArgumentException.class,
            () -> service.reassignImportedRecords("B1", "9000", "9000", "admin", true));
        assertThrows(IllegalArgumentException.class,
            () -> service.reassignImportedRecords("B0", "9000", ATT, "admin", true));
    }

    @Test
    @DisplayName("批次撤销：非超管只能撤销自己上传的批次，历史无上传人批次仅超管可撤")
    void rollbackOwnershipRestricted() {
        when(recordMapper.countByImportBatch("B1")).thenReturn(2);
        when(recordMapper.selectImportBatchOwner("B1")).thenReturn("admin");
        assertThrows(SecurityException.class,
            () -> service.rollbackImportBatch("B1", "revert", "manager"));
        // 超管（restrictUser=null）不受限
        when(recordMapper.countPersonsByImportBatch("B1")).thenReturn(1);
        when(recordMapper.countFixesForBatch("B1")).thenReturn(0);
        when(recordMapper.deleteOrphanDailyByBatch("B1")).thenReturn(0);
        when(recordMapper.deleteByImportBatch("B1")).thenReturn(2);
        java.util.Map<String, Object> out = service.rollbackImportBatch("B1", "revert", null);
        assertEquals(2, out.get("deletedRecords"));
    }

    // ===================== 其他边界 =====================

    @Test
    @DisplayName("批量删除按 1000 条分批，规避 SQLite 参数上限")
    void deleteByIdsBatches() {
        List<Long> ids = new ArrayList<>();
        for (long i = 1; i <= 2500; i++) ids.add(i);

        service.deleteByIds(ids);

        verify(recordMapper, times(3)).deleteByIds(any());
        assertEquals(0, service.deleteByIds(Collections.emptyList()));
    }

    @Test
    @DisplayName("记录页查询校验区间：开始晚于结束、跨度超 1 年都拒绝")
    void pageWithStatusRangeValidation() {
        assertThrows(IllegalArgumentException.class,
            () -> service.pageWithStatus(1, 20, null, null, null, null,
                DAY.toString(), DAY.minusDays(1).toString(), "ADMIN"));
        assertThrows(IllegalArgumentException.class,
            () -> service.pageWithStatus(1, 20, null, null, null, null,
                "2025-01-01", "2026-12-31", "ADMIN"));
    }

    @Test
    @DisplayName("非超管视角不返回来源特征字段（白名单身份隐藏）")
    void buildRowHidesAdminOnlyFields() {
        AttRecord r = existing(1L, at(8, 30), "MORNING_IN");
        r.setRawStatus("0");
        r.setImportBatch("IMP-1");
        r.setSource("DEVICE");
        r.setMachineNo("M-01");
        r.setCompareMethod("FACE");

        when(recordMapper.selectByPersonsAndRange(any(), any(), any())).thenReturn(List.of(r));
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<AttRecord> page =
            new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 20);
        page.setRecords(List.of(r));
        org.mockito.Mockito.doReturn(page).when(recordMapper).selectPage(any(), any());
        when(personService.mapByAttNumbers(any())).thenReturn(java.util.Map.of(ATT, person));
        when(statusService.computePersonDay(any(), any(), any(), any(), any()))
            .thenReturn(java.util.Map.of("points", Collections.emptyList()));

        var adminPage = service.pageWithStatus(1, 20, null, null, null, null,
            DAY.toString(), DAY.toString(), "ADMIN");
        assertEquals("0", adminPage.getRecords().get(0).get("rawStatus"));
        assertEquals("IMP-1", adminPage.getRecords().get(0).get("importBatch"));
        assertEquals("DEVICE", adminPage.getRecords().get(0).get("source"));
        assertEquals("M-01", adminPage.getRecords().get(0).get("machineNo"));
        assertEquals("FACE", adminPage.getRecords().get(0).get("compareMethod"));
        assertNotNull(adminPage.getRecords().get(0).get("punchTime"), "超管可见精确打卡时刻");

        // 白名单身份隐藏（2026-12-21）：非超管拿不到任何来源特征字段，
        // 即使 F12 看接口响应也无法从 source=EXEMPT / 空机器号反推谁在白名单。
        // 打卡明细隐藏（2026-12-22）：非超管同时拿不到精确打卡时刻 punchTime，但保留 day 供修正/删除定位日期。
        var managerPage = service.pageWithStatus(1, 20, null, null, null, null,
            DAY.toString(), DAY.toString(), "MANAGER");
        assertNull(managerPage.getRecords().get(0).get("rawStatus"));
        assertNull(managerPage.getRecords().get(0).get("importBatch"));
        assertNull(managerPage.getRecords().get(0).get("source"));
        assertNull(managerPage.getRecords().get(0).get("machineNo"));
        assertNull(managerPage.getRecords().get(0).get("compareMethod"));
        assertNull(managerPage.getRecords().get(0).get("punchTime"), "非超管 F12 也拿不到精确打卡时刻");
        assertEquals(DAY.toString(), managerPage.getRecords().get(0).get("day"), "非超管仍保留日期供操作定位");
        // 在职人员不标注状态，只有无档案/已删除/离职才带标记
        assertNull(managerPage.getRecords().get(0).get("personState"));
        assertFalse(Boolean.TRUE.equals(managerPage.getRecords().get(0).get("abnormal")));
    }

    @Test
    @DisplayName("按天视图打卡明细同样对非超管裁剪来源特征字段")
    void dayViewPunchesHideSourceForManager() {
        AttRecord r = existing(1L, at(8, 30), "MORNING_IN");
        r.setSource("EXEMPT");
        r.setMachineNo("M-01");
        r.setRawStatus("视同出勤（白名单免打卡）");

        java.util.Map<String, Object> grp = new java.util.LinkedHashMap<>();
        grp.put("attNumber", ATT);
        grp.put("personName", person.getName());
        grp.put("department", person.getDepartment());
        grp.put("day", DAY.toString());
        when(recordMapper.countPersonDayGroups(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean()))
            .thenReturn(1L);
        when(recordMapper.selectPersonDayGroups(any(), any(), any(), any(), any(), any(), any(),
            any(int.class), any(int.class), any(), any(), anyBoolean(), anyBoolean()))
            .thenReturn(List.of(grp));
        when(recordMapper.selectByPersonsAndRange(any(), any(), any())).thenReturn(List.of(r));
        when(personService.mapByAttNumbers(any())).thenReturn(java.util.Map.of(ATT, person));
        when(statusService.computePersonDay(any(), any(), any(), any(), any()))
            .thenReturn(java.util.Map.of("points", Collections.emptyList()));

        var managerPage = service.pageWithStatusByDay(1, 20, null, null, null, null,
            DAY.toString(), DAY.toString(), "MANAGER");
        @SuppressWarnings("unchecked")
        List<java.util.Map<String, Object>> punches =
            (List<java.util.Map<String, Object>>) managerPage.getRecords().get(0).get("punches");
        assertEquals(1, punches.size());
        assertNull(punches.get(0).get("source"));
        assertNull(punches.get(0).get("machineNo"));
        assertNull(punches.get(0).get("rawStatus"));
        assertNull(punches.get(0).get("time"), "非超管按天视图 F12 也拿不到每条打卡的精确时刻");

        var adminPage = service.pageWithStatusByDay(1, 20, null, null, null, null,
            DAY.toString(), DAY.toString(), "ADMIN");
        @SuppressWarnings("unchecked")
        List<java.util.Map<String, Object>> adminPunches =
            (List<java.util.Map<String, Object>>) adminPage.getRecords().get(0).get("punches");
        assertEquals("EXEMPT", adminPunches.get(0).get("source"));
        assertNotNull(adminPunches.get(0).get("time"), "超管按天视图可见每条打卡精确时刻");
    }

    @Test
    @DisplayName("显示免考勤开关：透传 SQL 补行条件，并下发标签区间与说明")
    void dayViewShowExemptPassesFlagAndCarriesTooltipFields() {
        java.util.Map<String, Object> grp = new java.util.LinkedHashMap<>();
        grp.put("attNumber", ATT);
        grp.put("personName", person.getName());
        grp.put("department", person.getDepartment());
        grp.put("day", DAY.toString());
        grp.put("absent", 1);
        when(recordMapper.countPersonDayGroups(any(), any(), any(), any(), any(), any(), any(), any(), any(),
            anyBoolean(), anyBoolean())).thenReturn(1L);
        when(recordMapper.selectPersonDayGroups(any(), any(), any(), any(), any(), any(), any(),
            any(int.class), any(int.class), any(), any(), anyBoolean(), anyBoolean()))
            .thenReturn(List.of(grp));
        when(recordMapper.selectByPersonsAndRange(any(), any(), any())).thenReturn(Collections.emptyList());
        when(personService.mapByAttNumbers(any())).thenReturn(java.util.Map.of(ATT, person));
        when(statusService.computePersonDay(any(), any(), any(), any(), any()))
            .thenReturn(java.util.Map.of("points", Collections.emptyList(),
                "exemptOnDay", true, "exemptRange", "2024-12-01 起（长期）", "exemptReason", "驻村"));

        var page = service.pageWithStatusByDay(1, 20, null, null, null, null,
            DAY.toString(), DAY.toString(), "MANAGER", false, true);
        assertEquals(1, page.getRecords().size());
        assertEquals(Boolean.TRUE, page.getRecords().get(0).get("exemptOnDay"));
        assertEquals("2024-12-01 起（长期）", page.getRecords().get(0).get("exemptRange"));
        assertEquals("驻村", page.getRecords().get(0).get("exemptReason"));
        assertEquals(Boolean.TRUE, page.getRecords().get(0).get("absent"));
        verify(recordMapper).countPersonDayGroups(any(), any(), any(), any(), any(), any(), any(), any(), any(),
            anyBoolean(), org.mockito.ArgumentMatchers.eq(true));
        verify(recordMapper).selectPersonDayGroups(any(), any(), any(), any(), any(), any(), any(),
            any(int.class), any(int.class), any(), any(), anyBoolean(), org.mockito.ArgumentMatchers.eq(true));

        // 默认口径（showExempt=false）不向 SQL 请求免考勤补行
        service.pageWithStatusByDay(1, 20, null, null, null, null,
            DAY.toString(), DAY.toString(), "MANAGER");
        verify(recordMapper).countPersonDayGroups(any(), any(), any(), any(), any(), any(), any(), any(), any(),
            anyBoolean(), org.mockito.ArgumentMatchers.eq(false));
    }

    // ===================== 导入批次撤销 =====================

    @Test
    @DisplayName("撤销导入：空批次与不存在批次直接拒绝，一条不删")
    void rollbackRejectsUnknownBatch() {
        assertThrows(IllegalArgumentException.class, () -> service.rollbackImportBatch("  ", null));

        when(recordMapper.countByImportBatch("IMP-404")).thenReturn(0);
        assertThrows(IllegalArgumentException.class, () -> service.rollbackImportBatch("IMP-404", "x"));

        verify(recordMapper, never()).deleteByImportBatch(anyString());
        verify(recordMapper, never()).deleteOrphanDailyByBatch(anyString());
    }

    @Test
    @DisplayName("撤销导入：先清失效标记再删本批记录，人工修正只回报不删除")
    void rollbackDeletesBatchAfterClearingOrphanMarkers() {
        when(recordMapper.countByImportBatch("IMP-9")).thenReturn(5);
        when(recordMapper.countPersonsByImportBatch("IMP-9")).thenReturn(2);
        when(recordMapper.countFixesForBatch("IMP-9")).thenReturn(3);
        when(recordMapper.deleteOrphanDailyByBatch("IMP-9")).thenReturn(4);
        when(recordMapper.deleteByImportBatch("IMP-9")).thenReturn(5);

        java.util.Map<String, Object> r = service.rollbackImportBatch(" IMP-9 ", "导错文件");

        assertEquals("IMP-9", r.get("batchNo"));   // 去空格：否则 UI 粘贴带空格会静默删 0 条
        assertEquals(Integer.valueOf(5), r.get("deletedRecords"));
        assertEquals(Integer.valueOf(2), r.get("persons"));
        assertEquals(Integer.valueOf(4), r.get("clearedDailyMarkers"));
        assertEquals(Integer.valueOf(3), r.get("remainingFixes"));
        assertEquals("导错文件", r.get("remark"));

        // 顺序是数据正确性的前提：批次记录还在，才能圈定「本批人天」
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(recordMapper);
        order.verify(recordMapper).deleteOrphanDailyByBatch("IMP-9");
        order.verify(recordMapper).deleteByImportBatch("IMP-9");
        // 绝不按 id/人天整片删：设备实时打卡、其他批次与人工修正会一起消失
        verify(recordMapper, never()).deleteByIds(any());
    }

    // ===================== 打卡时刻隐私口径（按天补行掩码） =====================

    @Test
    @DisplayName("按天视图全天无卡补行：统计点精确时刻对非超管同样裁剪（此前漏裁剪会从 F12 漏出）")
    void absentRowPointsMaskedForNonAdmin() {
        java.util.Map<String, Object> grp = new java.util.LinkedHashMap<>();
        grp.put("attNumber", ATT);
        grp.put("personName", person.getName());
        grp.put("department", person.getDepartment());
        grp.put("day", DAY.toString());
        grp.put("absent", 1);
        when(recordMapper.countPersonDayGroups(any(), any(), any(), any(), any(), any(), any(), any(), any(),
            anyBoolean(), anyBoolean())).thenReturn(1L);
        when(recordMapper.selectPersonDayGroups(any(), any(), any(), any(), any(), any(), any(),
            any(int.class), any(int.class), any(), any(), anyBoolean(), anyBoolean()))
            .thenReturn(List.of(grp));
        when(recordMapper.selectByPersonsAndRange(any(), any(), any())).thenReturn(Collections.emptyList());
        when(personService.mapByAttNumbers(any())).thenReturn(java.util.Map.of(ATT, person));

        java.util.Map<String, Object> pt = new java.util.LinkedHashMap<>();
        pt.put("periodNo", 1);
        pt.put("kind", "IN");
        pt.put("status", "MISSING");
        pt.put("punchTime", DAY + " 08:30:00");
        java.util.Map<String, Object> day = new java.util.LinkedHashMap<>();
        day.put("points", new java.util.ArrayList<>(List.of(pt)));
        when(statusService.computePersonDay(any(), any(), any(), any(), any())).thenReturn(day);

        // 非超管：补行的每条统计点都不得含精确打卡时刻（与 buildRow 掩码口径一致）
        var managerPage = service.pageWithStatusByDay(1, 20, null, null, null, null,
            DAY.toString(), DAY.toString(), "MANAGER");
        @SuppressWarnings("unchecked")
        List<java.util.Map<String, Object>> masked =
            (List<java.util.Map<String, Object>>) managerPage.getRecords().get(0).get("points");
        assertEquals(1, masked.size());
        assertNull(masked.get(0).get("punchTime"), "非超管补行统计点不得含精确打卡时刻");
        assertEquals("MISSING", masked.get(0).get("status"), "只裁剪时刻，判定结论保持原样");

        // 超管：照旧可见精确时刻（掩码是拷贝，不得改动原始统计点）
        var adminPage = service.pageWithStatusByDay(1, 20, null, null, null, null,
            DAY.toString(), DAY.toString(), "ADMIN");
        @SuppressWarnings("unchecked")
        List<java.util.Map<String, Object>> raw =
            (List<java.util.Map<String, Object>>) adminPage.getRecords().get(0).get("points");
        assertEquals(DAY + " 08:30:00", raw.get(0).get("punchTime"));
    }

    @Test
    @DisplayName("批量视图对非超管恒定裁剪时刻（与服务端开关无关：开关只管单点按需查看）")
    void batchViewsAlwaysMaskForNonAdmin() {
        AttRecord r = existing(1L, at(8, 30), "MORNING_IN");
        java.util.Map<String, Object> pt = new java.util.LinkedHashMap<>();
        pt.put("periodNo", 1);
        pt.put("kind", "IN");
        pt.put("status", "NORMAL");
        pt.put("punchTime", at(8, 30));
        java.util.Map<String, Object> day = new java.util.LinkedHashMap<>();
        day.put("points", new java.util.ArrayList<>(List.of(pt)));

        com.baomidou.mybatisplus.extension.plugins.pagination.Page<AttRecord> page =
            new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 20);
        page.setRecords(List.of(r));
        org.mockito.Mockito.doReturn(page).when(recordMapper).selectPage(any(), any());
        when(recordMapper.selectByPersonsAndRange(any(), any(), any())).thenReturn(List.of(r));
        when(personService.mapByAttNumbers(any())).thenReturn(java.util.Map.of(ATT, person));
        when(statusService.computePersonDay(any(), any(), any(), any(), any())).thenReturn(day);

        // 逐条视图 + 按天视图：MANAGER / VIEWER / EMPLOYEE 一律拿不到 punchTime
        for (String role : new String[]{"MANAGER", "VIEWER", "EMPLOYEE"}) {
            var rows = service.pageWithStatus(1, 20, null, null, null, null,
                DAY.toString(), DAY.toString(), role);
            assertNull(rows.getRecords().get(0).get("punchTime"), role + " 逐条视图不得含精确时刻");
            @SuppressWarnings("unchecked")
            List<java.util.Map<String, Object>> pts =
                (List<java.util.Map<String, Object>>) rows.getRecords().get(0).get("points");
            assertNull(pts.get(0).get("punchTime"), role + " 统计点不得含精确时刻");

            java.util.Map<String, Object> grp = new java.util.LinkedHashMap<>();
            grp.put("attNumber", ATT);
            grp.put("personName", person.getName());
            grp.put("department", person.getDepartment());
            grp.put("day", DAY.toString());
            when(recordMapper.countPersonDayGroups(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), anyBoolean(), anyBoolean())).thenReturn(1L);
            when(recordMapper.selectPersonDayGroups(any(), any(), any(), any(), any(), any(), any(),
                any(int.class), any(int.class), any(), any(), anyBoolean(), anyBoolean()))
                .thenReturn(List.of(grp));
            var dayRows = service.pageWithStatusByDay(1, 20, null, null, null, null,
                DAY.toString(), DAY.toString(), role);
            @SuppressWarnings("unchecked")
            List<java.util.Map<String, Object>> punches =
                (List<java.util.Map<String, Object>>) dayRows.getRecords().get(0).get("punches");
            assertNull(punches.get(0).get("time"), role + " 按天视图每条打卡不得含精确时刻");
        }

        // 超管照旧全量
        var admin = service.pageWithStatus(1, 20, null, null, null, null,
            DAY.toString(), DAY.toString(), "ADMIN");
        assertNotNull(admin.getRecords().get(0).get("punchTime"), "超管逐条视图可见精确时刻");
    }
}
