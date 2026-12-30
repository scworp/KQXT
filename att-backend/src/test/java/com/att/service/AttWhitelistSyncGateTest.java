package com.att.service;

import com.att.entity.AttPerson;
import com.att.entity.AttRecord;
import com.att.entity.AttRule;
import com.att.entity.AttRulePeriod;
import com.att.entity.AttWhitelist;
import com.att.mapper.AttHolidayMapper;
import com.att.mapper.AttPersonMapper;
import com.att.mapper.AttRecordMapper;
import com.att.mapper.AttStatusFixMapper;
import com.att.mapper.AttWhitelistMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 白名单「与同步批次同批出现」时间闸门与日终兜底守卫测试（2026-12-22）。
 */
class AttWhitelistSyncGateTest {

    private AttWhitelistMapper whitelistMapper;
    private AttRecordMapper recordMapper;
    private AttPersonMapper personMapper;
    private AttRuleEngine ruleEngine;
    private AttHolidayMapper holidayMapper;
    private OpLogService opLogService;
    private AttStatusFixMapper statusFixMapper;
    private AttWhitelistService svc;

    @BeforeEach
    void setUp() {
        whitelistMapper = mock(AttWhitelistMapper.class);
        recordMapper = mock(AttRecordMapper.class);
        personMapper = mock(AttPersonMapper.class);
        ruleEngine = mock(AttRuleEngine.class);
        holidayMapper = mock(AttHolidayMapper.class);
        opLogService = mock(OpLogService.class);
        statusFixMapper = mock(AttStatusFixMapper.class);
        svc = new AttWhitelistService(whitelistMapper, recordMapper, personMapper,
            ruleEngine, holidayMapper, opLogService, statusFixMapper);
    }

    private static AttRulePeriod period(int no, String inS, String inE, String outS, String outE) {
        AttRulePeriod p = new AttRulePeriod();
        p.setId((long) no);
        p.setPeriodNo(no);
        p.setInStart(inS == null ? null : LocalTime.parse(inS));
        p.setInEnd(inE == null ? null : LocalTime.parse(inE));
        p.setOutStart(outS == null ? null : LocalTime.parse(outS));
        p.setOutEnd(outE == null ? null : LocalTime.parse(outE));
        return p;
    }

    private void mockOneWhitelistPerson() {
        AttWhitelist w = new AttWhitelist();
        w.setId(1L);
        w.setAttNumber("1");
        w.setPersonName("测试人");
        w.setCoverPeriod("ALL");
        w.setEnabled(1);
        when(whitelistMapper.selectList(any())).thenReturn(List.of(w));

        AttPerson person = new AttPerson();
        person.setId(1L);
        person.setAttNumber("1");
        person.setName("测试人");
        person.setDepartment("测试部");
        person.setStatus(1);
        person.setDeleted(0);
        when(personMapper.selectOne(any())).thenReturn(person);

        when(ruleEngine.isHoliday(any(), any())).thenReturn(false);
        when(statusFixMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(recordMapper.selectByDateRange(any(), any())).thenReturn(Collections.emptyList());
        AttRule rule = new AttRule();
        rule.setId(1L);
        when(ruleEngine.resolveRule(any(), any(), any())).thenReturn(rule);
        when(ruleEngine.getRulePeriods(1L)).thenReturn(List.of(
            period(1, "08:00", "09:00", "12:00", "13:00"),
            period(2, "13:00", "13:30", "17:00", "18:00")));
    }

    @Test
    @DisplayName("同步批次完成于下午窗关闭前：不生成该窗的白名单卡，即使防抖执行时已过窗口")
    void batchEndBlocksUnreachedWindow() {
        mockOneWhitelistPerson();
        LocalDate today = LocalDate.now();
        LocalDateTime batchEnd = today.atTime(13, 29);

        Map<String, Object> r = svc.autoPunchForDate(today, null, true, batchEnd);

        ArgumentCaptor<AttRecord> cap = ArgumentCaptor.forClass(AttRecord.class);
        verify(recordMapper, atMost(4)).insert(cap.capture());
        assertTrue(cap.getAllValues().stream().noneMatch(x -> "AFTERNOON_IN".equals(x.getPunchType())),
            "下午签到窗 13:30 才结束，13:29 完成的同步批次不得生成下午白名单卡");
        assertTrue(((Number) r.get("pending")).intValue() >= 1, "未到窗口应计入 pending");
    }

    @Test
    @DisplayName("日终兜底：当天无真实同步打卡时跳过，避免白名单单独冒头")
    void dailyFallbackSkipsWhenNoRealData() {
        when(recordMapper.countRealByDate(any())).thenReturn(0L);

        Map<String, Object> r = svc.autoPunchDailyFallback(LocalDate.now());

        assertEquals(Boolean.TRUE, r.get("noRealData"));
        assertEquals(0, ((Number) r.get("created")).intValue());
        verify(recordMapper, never()).selectByDateRange(any(), any());
    }

    @Test
    @DisplayName("日终兜底：当天已有真实同步打卡时正常补生成")
    void dailyFallbackRunsWhenRealDataExists() {
        when(recordMapper.countRealByDate(any())).thenReturn(10L);
        mockOneWhitelistPerson();

        Map<String, Object> r = svc.autoPunchDailyFallback(LocalDate.now());

        assertNotEquals(Boolean.TRUE, r.get("noRealData"));
        verify(recordMapper).selectByDateRange(any(), any());
    }
}
