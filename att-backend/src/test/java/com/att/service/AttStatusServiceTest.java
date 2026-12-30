package com.att.service;

import com.att.entity.AttDaily;
import com.att.entity.AttHoliday;
import com.att.entity.AttPerson;
import com.att.entity.AttRecord;
import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.entity.AttStatusFix;
import com.att.entity.AttUser;
import com.att.mapper.AttDailyMapper;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttRuleMapper;
import com.att.mapper.AttRulePeriodMapper;
import com.att.mapper.AttStatusFixMapper;
import com.att.mapper.AttUserMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 实时考勤状态计算单元测试（Mapper 全 mock，规则引擎用真实实现）。
 * <p>
 * 这些断言锁定的是「判定口径」，不是实现细节：迟到分钟数、窗口外打卡不采集、
 * 修正优先级、按天在职判断、在岗时长只认同段配对。改动 {@link AttStatusService}
 * 或 {@link AttRuleEngine} 的判定语义时必须同步本文件。
 */
class AttStatusServiceTest {

    /** 周一，避免默认周末休息日干扰 */
    private static final LocalDate DAY = LocalDate.of(2026, 12, 7);
    private static final String ATT = "1001";

    private AttRecordMapper recordMapper;
    private AttPersonMapper personMapper;
    private AttRulePeriodMapper periodMapper;
    private AttRuleMapper ruleMapper;
    private AttHolidayMapper holidayMapper;
    private AttStatusFixMapper fixMapper;
    private AttDailyMapper dailyMapper;
    private AttUserMapper userMapper;

    private AttRuleEngine engine;
    private AttStatusService service;

    private AttRule rule;
    private List<AttRulePeriod> periods;
    private AttPerson person;

    @BeforeEach
    void setUp() {
        recordMapper = mock(AttRecordMapper.class);
        personMapper = mock(AttPersonMapper.class);
        periodMapper = mock(AttRulePeriodMapper.class);
        ruleMapper = mock(AttRuleMapper.class);
        holidayMapper = mock(AttHolidayMapper.class);
        fixMapper = mock(AttStatusFixMapper.class);
        dailyMapper = mock(AttDailyMapper.class);
        userMapper = mock(AttUserMapper.class);

        engine = new AttRuleEngine(ruleMapper, periodMapper, personMapper);
        service = new AttStatusService(recordMapper, personMapper, engine, ruleMapper,
            holidayMapper, fixMapper, dailyMapper, userMapper);

        rule = rule(1L, "GLOBAL", null);
        // 默认单时段：08:00~09:00 签到窗、17:00~21:00 签退窗
        periods = List.of(period(1, "08:00", "09:00", "17:00", "21:00", 0));
        person = person(ATT, "张三", "办公室", 1, null);

        when(ruleMapper.selectList(any())).thenReturn(List.of(rule));
        when(periodMapper.selectList(any())).thenReturn(periods);
        when(holidayMapper.findByDate(any())).thenReturn(null);
        when(fixMapper.selectByDates(anyList())).thenReturn(Collections.emptyList());
        when(dailyMapper.selectOne(any())).thenReturn(null);
        when(dailyMapper.selectByDateRange(any(), any())).thenReturn(Collections.emptyList());
        when(recordMapper.selectByDateRange(any(), any())).thenReturn(Collections.emptyList());
        when(personMapper.selectOne(any())).thenReturn(person);
        when(personMapper.selectList(any())).thenReturn(List.of(person));
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    // ===================== 构造工具 =====================

    private static AttRule rule(Long id, String scopeType, String scopeValue) {
        AttRule r = new AttRule();
        r.setId(id);
        r.setRuleName("规则-" + id);
        r.setScopeType(scopeType);
        r.setScopeValue(scopeValue);
        r.setEnabled(1);
        r.setDeleted(0);
        return r;
    }

    private static AttRulePeriod period(int no, String inS, String inE, String outS, String outE, int noJudge) {
        AttRulePeriod p = new AttRulePeriod();
        p.setPeriodNo(no);
        p.setPeriodName("时段" + no);
        p.setNoJudge(noJudge);
        p.setInStart(inS == null ? null : LocalTime.parse(inS));
        p.setInEnd(inE == null ? null : LocalTime.parse(inE));
        p.setOutStart(outS == null ? null : LocalTime.parse(outS));
        p.setOutEnd(outE == null ? null : LocalTime.parse(outE));
        return p;
    }

    private static AttPerson person(String attNumber, String name, String dept, int status, LocalDate leaveDate) {
        AttPerson p = new AttPerson();
        p.setId(Long.valueOf(attNumber));
        p.setAttNumber(attNumber);
        p.setName(name);
        p.setDepartment(dept);
        p.setStatus(status);
        p.setDeleted(0);
        p.setLeaveDate(leaveDate);
        return p;
    }

    private static AttRecord rec(String attNumber, LocalDateTime time, String punchType) {
        AttRecord r = new AttRecord();
        r.setAttNumber(attNumber);
        r.setPersonName("张三");
        r.setPunchTime(time);
        r.setPunchType(punchType);
        return r;
    }

    private static LocalDateTime at(int h, int m) {
        return DAY.atTime(h, m);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> point(Map<String, Object> row, int periodNo, String kind) {
        List<?> pts = (List<?>) row.get("points");
        for (Object o : pts) {
            Map<String, Object> m = (Map<String, Object>) o;
            if (((Number) m.get("periodNo")).intValue() == periodNo && kind.equals(m.get("kind"))) {
                return m;
            }
        }
        return null;
    }

    private Map<String, Object> computeDay(List<AttRecord> recs) {
        return service.computePersonDay(ATT, "张三", "办公室", DAY, recs);
    }

    private static int intOf(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).intValue();
    }

    // ===================== 按天在职判断 =====================

    @Test
    @DisplayName("在职人员任意日期都计入统计")
    void activeOnDayAlwaysForEnabledPerson() {
        assertTrue(AttStatusService.activeOnDay(person("1", "张三", "办公室", 1, null), DAY));
    }

    @Test
    @DisplayName("离职当天仍计入，次日起不再纳入")
    void activeOnDayIncludesLeaveDayButNotAfter() {
        AttPerson left = person("1", "张三", "办公室", 0, DAY);
        assertTrue(AttStatusService.activeOnDay(left, DAY));
        assertTrue(AttStatusService.activeOnDay(left, DAY.minusDays(30)));
        assertFalse(AttStatusService.activeOnDay(left, DAY.plusDays(1)));
    }

    @Test
    @DisplayName("停用且无离职日期的人员不计入任何日期")
    void activeOnDayFalseWhenDisabledWithoutLeaveDate() {
        AttPerson disabled = person("1", "张三", "办公室", 0, null);
        assertFalse(AttStatusService.activeOnDay(disabled, DAY));
        assertFalse(AttStatusService.activeOnDay(null, DAY));
    }

    // ===================== 出勤口径 =====================

    @Test
    @DisplayName("出勤只看是否有真实打卡时间：任一统计点有 punchTime 即为出勤")
    void hasAnyPunchUsesPunchTimeOnly() {
        Map<String, Object> row = computeDay(List.of());
        assertFalse(service.hasAnyPunch(row));

        Map<String, Object> attended = computeDay(List.of(rec(ATT, at(8, 30), "MORNING_IN")));
        assertTrue(service.hasAnyPunch(attended));

        assertFalse(service.hasAnyPunch(Map.of()));
        assertFalse(service.hasAnyPunch(Map.of("points", Collections.emptyList())));
    }

    // ===================== 状态点与在岗时长 =====================

    @Test
    @DisplayName("正常全天：签到签退各判正常，在岗时长按同段配对计算")
    void normalDayComputesPointsAndWorkMinutes() {
        Map<String, Object> row = computeDay(List.of(
            rec(ATT, at(8, 30), "MORNING_IN"),
            rec(ATT, at(17, 30), "MORNING_OUT")));

        assertEquals("NORMAL", point(row, 1, "IN").get("status"));
        assertEquals("NORMAL", point(row, 1, "OUT").get("status"));
        // 08:30 → 17:30 共 9 小时
        assertEquals(540, intOf(row, "workMinutes"));
        assertEquals(0, intOf(row, "lateCount"));
        assertEquals(0, intOf(row, "missingCount"));
        assertFalse((Boolean) row.get("abnormal"));
        assertEquals("NORMAL", row.get("morningStatus"));
    }

    @Test
    @DisplayName("迟到 30 分钟：判迟到且迟到分钟数=30")
    void lateThirtyMinutes() {
        Map<String, Object> row = computeDay(List.of(
            rec(ATT, at(9, 30), "MORNING_IN"),
            rec(ATT, at(17, 30), "MORNING_OUT")));

        Map<String, Object> in = point(row, 1, "IN");
        assertEquals("LATE", in.get("status"));
        assertEquals(30, ((Number) in.get("lateMinutes")).intValue());
        assertEquals(1, intOf(row, "lateCount"));
        assertEquals(30, intOf(row, "lateMinutes"));
        assertTrue((Boolean) row.get("abnormal"));
    }

    @Test
    @DisplayName("截止后 30 秒判迟到时分钟数至少记 1，不出现「迟到但 0 分钟」")
    void lateBySecondsRecordsAtLeastOneMinute() {
        Map<String, Object> row = computeDay(List.of(
            rec(ATT, DAY.atTime(9, 0, 30), "MORNING_IN")));

        Map<String, Object> in = point(row, 1, "IN");
        assertEquals("LATE", in.get("status"));
        assertEquals(1, ((Number) in.get("lateMinutes")).intValue());
    }

    @Test
    @DisplayName("迟到宽限内的打卡判正常，超出才判迟到")
    void lateGraceWithinLimitIsNormal() {
        periods = List.of(period(1, "08:00", "09:00", "17:00", "21:00", 0));
        periods.get(0).setLateGraceMin(10);
        when(periodMapper.selectList(any())).thenReturn(periods);

        Map<String, Object> within = computeDay(List.of(rec(ATT, at(9, 5), "MORNING_IN")));
        assertEquals("NORMAL", point(within, 1, "IN").get("status"));

        Map<String, Object> beyond = computeDay(List.of(rec(ATT, at(9, 11), "MORNING_IN")));
        assertEquals("LATE", point(beyond, 1, "IN").get("status"));
        assertEquals(1, ((Number) point(beyond, 1, "IN").get("lateMinutes")).intValue());
    }

    @Test
    @DisplayName("入库固化的 punch_type 不被信任：窗口外打卡按实时判定排除，记缺卡")
    void stalePunchTypeOutsideWindowIsIgnored() {
        // 旧判定逻辑把 12:00 的打卡写成了 MORNING_IN；实时判定此时为 null（超出补匹配上限）
        Map<String, Object> row = computeDay(List.of(rec(ATT, at(12, 0), "MORNING_IN")));

        assertEquals("MISSING", point(row, 1, "IN").get("status"));
        assertEquals("MISSING", point(row, 1, "OUT").get("status"));
        assertNull(point(row, 1, "IN").get("punchTime"));
        assertEquals(2, intOf(row, "missingCount"));
    }

    @Test
    @DisplayName("窗口外的下班卡不参与判定，也不推断早退（早退判定已取消）")
    void punchOutsideOutWindowIsMissing() {
        Map<String, Object> row = computeDay(List.of(
            rec(ATT, at(8, 30), "MORNING_IN"),
            rec(ATT, at(16, 0), "MORNING_OUT")));

        assertEquals("MISSING", point(row, 1, "OUT").get("status"));
        assertEquals(0, intOf(row, "earlyCount"));
    }

    @Test
    @DisplayName("在岗时长只统计同一时段内签到与签退都齐全的部分")
    void workMinutesOnlyCountsSamePeriodPair() {
        periods = List.of(
            period(1, "08:00", "09:00", null, null, 0),
            period(2, "13:00", "14:00", "17:00", "21:00", 0));
        when(periodMapper.selectList(any())).thenReturn(periods);

        Map<String, Object> row = computeDay(List.of(
            rec(ATT, at(8, 30), "MORNING_IN"),
            rec(ATT, at(17, 30), "AFTERNOON_OUT")));

        assertEquals(0, intOf(row, "workMinutes"));
    }

    @Test
    @DisplayName("节假日所有统计点判休息，不计异常")
    void holidayAllPointsAreRest() {
        AttHoliday holiday = new AttHoliday();
        holiday.setDate(DAY);
        holiday.setType("HOLIDAY");
        when(holidayMapper.findByDate(any())).thenReturn(holiday);

        Map<String, Object> row = computeDay(List.of(rec(ATT, at(8, 30), "MORNING_IN")));

        assertEquals("REST", point(row, 1, "IN").get("status"));
        assertEquals("REST", point(row, 1, "OUT").get("status"));
        assertEquals(0, intOf(row, "lateCount"));
        assertEquals(0, intOf(row, "missingCount"));
        assertFalse((Boolean) row.get("abnormal"));
        assertTrue((Boolean) row.get("holiday"));
    }

    // ===================== 人工修正 =====================

    @Test
    @DisplayName("时段+方向修正把缺卡改为正常，并携带修正类型与原因")
    void fixOverridesStatusAndCarriesDetail() {
        AttStatusFix fix = fix("1_IN", "外出", "外出拜访客户", "panchao");
        when(fixMapper.selectByDates(anyList())).thenReturn(List.of(fix));

        Map<String, Object> row = computeDay(List.of(rec(ATT, at(8, 30), "MORNING_IN")));

        Map<String, Object> in = point(row, 1, "IN");
        assertEquals("NORMAL", in.get("status"));
        assertEquals(Boolean.TRUE, in.get("fixed"));
        assertEquals("外出", in.get("fixType"));
        assertEquals("外出拜访客户", in.get("fixRemark"));
        // 未修正的签退仍缺卡
        assertEquals("MISSING", point(row, 1, "OUT").get("status"));
    }

    @Test
    @DisplayName("旧数据 morning 语义的修正对该时段签到签退同时生效")
    void legacyMorningFixCoversWholePeriod() {
        AttStatusFix legacy = new AttStatusFix();
        legacy.setAttNumber(ATT);
        legacy.setDate(DAY.toString());
        legacy.setPeriod("morning");
        legacy.setFixType("请假");
        legacy.setRemark("上午请假");
        legacy.setFixUser("panchao");
        when(fixMapper.selectByDates(anyList())).thenReturn(List.of(legacy));

        Map<String, Object> row = computeDay(List.of());

        assertEquals("NORMAL", point(row, 1, "IN").get("status"));
        assertEquals("NORMAL", point(row, 1, "OUT").get("status"));
        assertEquals(Boolean.TRUE, point(row, 1, "OUT").get("fixed"));
        assertEquals(0, intOf(row, "missingCount"));
    }

    @Test
    @DisplayName("超管修正痕迹仅超管可见：非超管看到的状态与正常打卡一致")
    void adminFixTraceHiddenFromNonAdmin() {
        when(fixMapper.selectByDates(anyList()))
            .thenReturn(List.of(fix("1_IN", "外出", "超管代改", "admin")));
        AttUser admin = new AttUser();
        admin.setUsername("admin");
        admin.setRole("ADMIN");
        when(userMapper.selectOne(any())).thenReturn(admin);

        Map<String, Object> row = computeDay(List.of());
        Map<String, Object> in = point(row, 1, "IN");
        assertEquals("NORMAL", in.get("status"));
        assertEquals(Boolean.FALSE, in.get("fixed"));
        assertFalse(in.containsKey("fixType"));
        assertFalse(in.containsKey("fixUser"));

        // 超管视角：痕迹可见
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("role", "ADMIN");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        Map<String, Object> adminRow = computeDay(List.of());
        Map<String, Object> adminIn = point(adminRow, 1, "IN");
        assertEquals(Boolean.TRUE, adminIn.get("fixed"));
        assertEquals("外出", adminIn.get("fixType"));
        assertEquals("admin", adminIn.get("fixUser"));
    }

    // ===================== 当天未到的时段 =====================

    @Test
    @DisplayName("当天尚未到达截止时间的时段记「待打卡」，往日一律记缺卡")
    void todayNotYetReachedIsPendingButPastDayIsMissing() {
        periods = List.of(period(1, "00:00", "23:59:59", null, null, 0));
        when(periodMapper.selectList(any())).thenReturn(periods);

        Map<String, Object> today = service.computePersonDay(ATT, "张三", "办公室", LocalDate.now(),
            Collections.emptyList());
        // 周末/节假日整天为 REST，无待打卡点；仅工作日断言 PENDING
        if (Boolean.TRUE.equals(today.get("holiday"))) {
            assertEquals("REST", point(today, 1, "IN").get("status"));
        } else {
            assertEquals("PENDING", point(today, 1, "IN").get("status"));
            assertEquals(0, intOf(today, "missingCount"));
            assertFalse((Boolean) today.get("abnormal"));
        }

        Map<String, Object> past = computeDay(Collections.emptyList());
        assertEquals("MISSING", point(past, 1, "IN").get("status"));
    }

    // ===================== 区间计算 =====================

    @Test
    @DisplayName("区间统计跳过休息日，离职人员只计入离职日（含）之前")
    void computeRangeSkipsHolidayAndDepartedAfterLeaveDate() {
        AttPerson active = person("1001", "张三", "办公室", 1, null);
        AttPerson departed = person("1002", "李四", "办公室", 0, DAY);
        when(personMapper.selectList(any())).thenReturn(List.of(active, departed));

        List<Map<String, Object>> rows = service.computeRange(DAY, DAY.plusDays(1), null, null);

        // 12-07：2 人；12-08：离职人员已出局 → 共 3 行
        assertEquals(3, rows.size());
        long day1 = rows.stream().filter(r -> DAY.equals(r.get("date"))).count();
        long day2 = rows.stream().filter(r -> DAY.plusDays(1).equals(r.get("date"))).count();
        assertEquals(2, day1);
        assertEquals(1, day2);
        assertEquals("规则-1", rows.get(0).get("ruleName"));
    }

    @Test
    @DisplayName("区间统计的「未分配部门」虚拟选项对应无部门人员")
    void computeRangeFiltersUnassignedDepartment() {
        when(personMapper.selectList(any())).thenReturn(List.of(
            person("1001", "张三", null, 1, null),
            person("1002", "李四", "  ", 1, null),
            person("1003", "王五", "办公室", 1, null)));

        List<Map<String, Object>> unassigned =
            service.computeRange(DAY, DAY, AttStatusService.UNASSIGNED_DEPT, null);
        assertEquals(2, unassigned.size());

        List<Map<String, Object>> office = service.computeRange(DAY, DAY, "办公室", null);
        assertEquals(1, office.size());
        assertEquals("1003", office.get(0).get("attNumber"));
    }

    @Test
    @DisplayName("状态列模型按 时段+方向 去重，免打时段不产生列")
    void pointColumnsDedupesAndSkipsNoJudge() {
        periods = List.of(
            period(1, "08:00", "09:00", "17:00", "21:00", 0),
            period(2, "13:00", "14:00", "17:00", "21:00", 1),
            period(3, "20:00", "21:00", null, null, 0));
        when(periodMapper.selectList(any())).thenReturn(periods);

        List<Map<String, Object>> cols = service.pointColumns();

        assertEquals(3, cols.size());
        assertEquals("1_IN", cols.get(0).get("periodNo") + "_" + cols.get(0).get("kind"));
        assertEquals("1_OUT", cols.get(1).get("periodNo") + "_" + cols.get(1).get("kind"));
        assertEquals("3_IN", cols.get(2).get("periodNo") + "_" + cols.get(2).get("kind"));
        assertEquals("时段1签到", cols.get(0).get("name"));
        assertNotNull(cols.get(0).get("start"));
    }

    private AttStatusFix fix(String kindWithPeriod, String type, String remark, String user) {
        AttStatusFix f = new AttStatusFix();
        f.setAttNumber(ATT);
        f.setDate(DAY.toString());
        int underscore = kindWithPeriod.indexOf('_');
        f.setPeriodNo(Integer.valueOf(kindWithPeriod.substring(0, underscore)));
        f.setKind(kindWithPeriod.substring(underscore + 1));
        f.setFixType(type);
        f.setRemark(remark);
        f.setFixUser(user);
        f.setFixTime("2026-12-07 10:00:00");
        return f;
    }

    @Test
    @DisplayName("空人员列表时区间计算返回空集合而不是抛异常")
    void computeRangeEmptyPersons() {
        when(personMapper.selectList(any())).thenReturn(new ArrayList<>());
        assertTrue(service.computeRange(DAY, DAY, null, null).isEmpty());
    }

    @Test
    @DisplayName("已处置标记随日汇总行下发，供异常页区分待处置")
    void handledFlagComesFromDaily() {
        AttDaily daily = new AttDaily();
        daily.setId(7L);
        daily.setAttNumber(ATT);
        daily.setDate(DAY);
        daily.setHandled(1);
        daily.setHandleType("EXEMPT");
        when(dailyMapper.selectOne(any())).thenReturn(daily);

        Map<String, Object> row = computeDay(List.of());
        assertEquals(1, intOf(row, "handled"));
        assertEquals("EXEMPT", row.get("handleType"));
        assertEquals(Long.valueOf(7L), row.get("id"));
        assertEquals(DAY, row.get("date"));
    }

    // ===================== 免考勤（EXEMPT）状态 =====================

    @Test
    @DisplayName("免考勤生效日：无打卡不出缺卡，状态点统一 EXEMPT 并下发区间与说明")
    void exemptDayHasNoMissingAndCarriesRangeAndReason() {
        person.setAttendanceExempt(1);
        person.setExemptStart(LocalDate.of(2024, 12, 1));
        person.setExemptEnd(null);
        person.setExemptReason("驻村");

        Map<String, Object> row = computeDay(List.of());
        assertEquals(Boolean.TRUE, row.get("exemptOnDay"));
        assertEquals("2024-12-01 起（长期）", row.get("exemptRange"));
        assertEquals("驻村", row.get("exemptReason"));
        assertEquals(0, intOf(row, "missingCount"));
        assertEquals(0, intOf(row, "lateCount"));
        assertEquals(0, intOf(row, "earlyCount"));
        assertEquals(false, row.get("abnormal"));
        assertEquals("EXEMPT", point(row, 1, "IN").get("status"));
        assertEquals("EXEMPT", point(row, 1, "OUT").get("status"));
        assertEquals("EXEMPT", row.get("morningStatus"));
    }

    @Test
    @DisplayName("免考勤生效日偶有真实打卡：保留时刻供查验，但不判迟到/缺卡")
    void exemptDayWithRealPunchNeverLate() {
        person.setAttendanceExempt(1);
        person.setExemptStart(LocalDate.of(2024, 12, 1));
        person.setExemptReason("驻村");

        Map<String, Object> row = computeDay(List.of(rec(ATT, at(10, 0), "MORNING_IN")));
        Map<String, Object> in = point(row, 1, "IN");
        assertEquals("EXEMPT", in.get("status"));
        assertEquals(Boolean.TRUE, in.get("punched"));
        assertEquals(at(10, 0), in.get("punchTime"));
        assertEquals(0, intOf(row, "lateCount"));
        assertEquals(0, intOf(row, "missingCount"));
        assertEquals(false, row.get("abnormal"));
    }

    @Test
    @DisplayName("免考勤区间外自动恢复考核，正常判缺卡")
    void exemptOutsideRangeRestoresNormalJudgement() {
        person.setAttendanceExempt(1);
        person.setExemptStart(LocalDate.of(2024, 12, 1));
        person.setExemptEnd(DAY.minusDays(1));
        person.setExemptReason("驻村");

        assertTrue(AttStatusService.isExemptOn(person, DAY.minusDays(1)));
        assertFalse(AttStatusService.isExemptOn(person, DAY));
        Map<String, Object> row = computeDay(List.of());
        assertEquals(Boolean.FALSE, row.get("exemptOnDay"));
        assertEquals("MISSING", point(row, 1, "IN").get("status"));
        assertEquals(2, intOf(row, "missingCount"));
        assertTrue((Boolean) row.get("abnormal"));
    }

    @Test
    @DisplayName("员工自助单人查询：免考勤日不显示缺卡，标记免考勤与说明")
    void singlePersonRangeShowsExemptInsteadOfMissing() {
        person.setAttendanceExempt(1);
        person.setExemptStart(LocalDate.of(2024, 12, 1));
        person.setExemptReason("驻村");

        List<Map<String, Object>> rows = service.computeRange(DAY, DAY, null, ATT);
        assertEquals(1, rows.size());
        assertEquals(Boolean.TRUE, rows.get(0).get("exemptOnDay"));
        assertEquals("驻村", rows.get(0).get("exemptReason"));
        assertEquals(0, intOf(rows.get(0), "missingCount"));
        assertEquals("EXEMPT", point(rows.get(0), 1, "IN").get("status"));
    }

    @Test
    @DisplayName("规则沙盘不套用人员免考勤状态，仍按规则试算")
    void simulatePersonDayIgnoresExemptIdentity() {
        person.setAttendanceExempt(1);
        person.setExemptStart(LocalDate.of(2024, 12, 1));
        person.setExemptReason("驻村");

        Map<String, Object> row = service.simulatePersonDay(person, DAY, rule, periods, List.of(), false);
        assertEquals("MISSING", point(row, 1, "IN").get("status"));
        assertEquals(2, intOf(row, "missingCount"));
    }
}
