package com.att.service;

import com.att.dto.RuleSandboxDTO;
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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * I6 规则沙盘试算单测。
 * <p>
 * 锁定两条契约：
 * 1. 沙盘与日报/异常页同源（改宽限、改签到窗会立刻反映到状态点与迟到分钟数）；
 * 2. 沙盘只读——无论试算多少次，都不允许任何 mapper 发生写操作。
 */
class RuleSandboxServiceTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 7); // 周一
    private static final String ATT = "1001";

    private AttRecordMapper recordMapper;
    private AttPersonMapper personMapper;
    private AttRuleMapper ruleMapper;
    private AttRulePeriodMapper periodMapper;
    private AttHolidayMapper holidayMapper;

    private RuleSandboxService service;
    private AttRule rule;
    private AttPerson person;

    @BeforeAll
    static void initTableInfo() {
        com.baomidou.mybatisplus.core.MybatisConfiguration configuration =
            new com.baomidou.mybatisplus.core.MybatisConfiguration();
        for (Class<?> entity : List.of(AttRecord.class, AttRule.class, AttRulePeriod.class,
            AttPerson.class, AttDaily.class, AttStatusFix.class, AttHoliday.class, AttUser.class)) {
            com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(configuration, ""), entity);
        }
    }

    @BeforeEach
    void setUp() {
        recordMapper = mock(AttRecordMapper.class);
        personMapper = mock(AttPersonMapper.class);
        ruleMapper = mock(AttRuleMapper.class);
        periodMapper = mock(AttRulePeriodMapper.class);
        holidayMapper = mock(AttHolidayMapper.class);
        AttStatusFixMapper fixMapper = mock(AttStatusFixMapper.class);
        AttDailyMapper dailyMapper = mock(AttDailyMapper.class);
        AttUserMapper userMapper = mock(AttUserMapper.class);

        AttRuleEngine engine = new AttRuleEngine(ruleMapper, periodMapper, personMapper);
        AttStatusService statusService = new AttStatusService(recordMapper, personMapper, engine, ruleMapper,
            holidayMapper, fixMapper, dailyMapper, userMapper);
        service = new RuleSandboxService(personMapper, recordMapper, holidayMapper, engine,
            new AttRuleService(ruleMapper, periodMapper), statusService);

        rule = new AttRule();
        rule.setId(1L);
        rule.setRuleName("现行规则");
        rule.setScopeType("GLOBAL");
        rule.setEnabled(1);
        rule.setDeleted(0);
        rule.setVersion(3);

        person = new AttPerson();
        person.setId(11L);
        person.setAttNumber(ATT);
        person.setName("张三");
        person.setDepartment("办公室");
        person.setStatus(1);

        when(personMapper.selectOne(any())).thenReturn(person);
        when(ruleMapper.selectList(any())).thenReturn(List.of(rule));
        when(periodMapper.selectList(any())).thenReturn(List.of(period(0)));
        when(holidayMapper.findByDate(any())).thenReturn(null);
        when(recordMapper.selectByPersonsAndRange(any(), any(), any())).thenReturn(List.of());
    }

    private AttRulePeriod period(int lateGrace) {
        AttRulePeriod p = new AttRulePeriod();
        p.setPeriodNo(1);
        p.setPeriodName("上午");
        p.setInStart(LocalTime.of(8, 0));
        p.setInEnd(LocalTime.of(9, 0));
        p.setOutStart(LocalTime.of(17, 0));
        p.setOutEnd(LocalTime.of(21, 0));
        p.setNoJudge(0);
        p.setLateGraceMin(lateGrace);
        p.setLateMatchMaxMin(120);
        return p;
    }

    private RuleSandboxDTO dto(String punch, int candidateGrace) {
        RuleSandboxDTO dto = new RuleSandboxDTO();
        dto.setAttNumber(ATT);
        dto.setDate(DAY.toString());
        dto.setPunches(List.of(punch));
        dto.setCandidateRule(rule);
        dto.setCandidatePeriods(List.of(period(candidateGrace)));
        return dto;
    }

    private Map<String, Object> point(Map<String, Object> row, String key) {
        for (Object o : (List<?>) row.get("points")) {
            Map<String, Object> p = (Map<String, Object>) o;
            if ((p.get("periodNo") + "_" + p.get("kind")).equals(key)) return p;
        }
        throw new AssertionError("找不到统计点 " + key);
    }

    @Test
    @DisplayName("载入上下文：按日期解析生效规则并回显当天真实打卡")
    void contextLoadsRuleAndActualPunches() {
        AttRecord actual = new AttRecord();
        actual.setAttNumber(ATT);
        actual.setPunchTime(LocalDateTime.of(DAY, LocalTime.of(8, 30)));
        when(recordMapper.selectByPersonsAndRange(any(), any(), any())).thenReturn(List.of(actual));

        Map<String, Object> ctx = service.context(ATT, DAY.toString());
        assertEquals("张三", ctx.get("personName"));
        assertEquals("现行规则", ((AttRule) ctx.get("rule")).getRuleName());
        assertEquals(1, ((List<?>) ctx.get("periods")).size());
        assertEquals(1, ctx.get("actualCount"));
        assertEquals(1, ((List<?>) ctx.get("actualPunches")).size());
    }

    @Test
    @DisplayName("迟到宽限 0→10 分钟：09:08 从迟到 8 分钟变成正常")
    void graceChangeTurnsLateIntoNormal() {
        Map<String, Object> out = service.simulate(dto("09:08", 10));
        Map<String, Object> before = (Map<String, Object>) out.get("before");
        Map<String, Object> after = (Map<String, Object>) out.get("after");

        assertEquals("LATE", point(before, "1_IN").get("status"));
        assertEquals(8, point(before, "1_IN").get("lateMinutes"));
        assertEquals("NORMAL", point(after, "1_IN").get("status"));
        assertEquals(0, point(after, "1_IN").get("lateMinutes"));
        assertTrue(String.valueOf(point(after, "1_IN").get("reason")).contains("09:08"));

        List<?> changes = (List<?>) out.get("changes");
        assertEquals(1, changes.size());
        Map<String, Object> change = (Map<String, Object>) changes.get(0);
        assertEquals("LATE", change.get("from"));
        assertEquals("NORMAL", change.get("to"));
    }

    @Test
    @DisplayName("宽限 5 分钟仍判迟到，但迟到分钟数按新基线重算")
    void graceChangeRecalculatesLateMinutes() {
        Map<String, Object> out = service.simulate(dto("09:08", 5));
        assertEquals(8, point((Map<String, Object>) out.get("before"), "1_IN").get("lateMinutes"));
        Map<String, Object> after = point((Map<String, Object>) out.get("after"), "1_IN");
        assertEquals("LATE", after.get("status"));
        assertEquals(3, after.get("lateMinutes"));
    }

    @Test
    @DisplayName("调整签到截止到 09:30：同一打卡不再进入迟到补匹配")
    void windowChangeMovesJudgement() {
        AttRulePeriod candidate = period(0);
        candidate.setInEnd(LocalTime.of(9, 30));
        RuleSandboxDTO d = dto("09:08", 0);
        d.setCandidatePeriods(List.of(candidate));

        Map<String, Object> out = service.simulate(d);
        assertEquals("LATE", point((Map<String, Object>) out.get("before"), "1_IN").get("status"));
        assertEquals("NORMAL", point((Map<String, Object>) out.get("after"), "1_IN").get("status"));
    }

    @Test
    @DisplayName("叠加真实打卡：真实卡与假设卡都列入试算明细")
    void actualPunchesCanBeAppended() {
        AttRecord actual = new AttRecord();
        actual.setAttNumber(ATT);
        actual.setPunchTime(LocalDateTime.of(DAY, LocalTime.of(8, 30)));
        when(recordMapper.selectByPersonsAndRange(any(), any(), any())).thenReturn(List.of(actual));

        RuleSandboxDTO d = dto("09:08", 10);
        d.setUseActual(true);
        Map<String, Object> out = service.simulate(d);

        assertEquals(2, ((List<?>) out.get("punches")).size());
        assertTrue(String.valueOf(out.get("punchSource")).contains("真实"));
        assertEquals("NORMAL", point((Map<String, Object>) out.get("before"), "1_IN").get("status"));
    }

    @Test
    @DisplayName("休息日试算：候选规则再宽松也保持 REST，不产生变化")
    void holidayKeepsRestStatus() {
        AttHoliday h = new AttHoliday();
        h.setDate(DAY);
        h.setType("HOLIDAY");
        when(holidayMapper.findByDate(DAY)).thenReturn(h);

        Map<String, Object> out = service.simulate(dto("09:08", 10));
        assertEquals(Boolean.TRUE, out.get("holiday"));
        assertEquals("REST", point((Map<String, Object>) out.get("before"), "1_IN").get("status"));
        assertEquals("REST", point((Map<String, Object>) out.get("after"), "1_IN").get("status"));
        assertTrue(((List<?>) out.get("changes")).isEmpty());
    }

    @Test
    @DisplayName("试算过程只读：规则/时段/打卡三类 Mapper 均无写操作")
    void simulateNeverWrites() {
        service.simulate(dto("09:08", 10));
        verify(ruleMapper, never()).insert(any(AttRule.class));
        verify(ruleMapper, never()).update(any(), any());
        verify(periodMapper, never()).insert(any(AttRulePeriod.class));
        verify(periodMapper, never()).delete(any());
        verify(recordMapper, never()).insert(any(AttRecord.class));
        verify(recordMapper, never()).delete(any());
        assertEquals("现行规则", rule.getRuleName()); // 请求里的规则对象没有被试算改写
    }
}
